package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioIds
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.state.ServerState
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The music add-on: a separate link (/music/manifest.json) that speaks the Eclipse add-on protocol (search, stream, album, artist)
 * for the music extensions (Monochrome, MusicBox - extensions of the "Music" type). Those extensions are never part of the main
 * add-on or the profiles (see [MainApiWrapper.isMusic]); this link is the only place they are listed.
 *
 * Ids are the bridge's usual "cnc:" ids; the address behind them starts with what the id is for:
 *  - "t:" a track found by a search (its page is loaded first to get the link address); after the address come the track's title,
 *    artist and the search it came from, separated by [SEP], so playing it can look for the same track in the other extensions,
 *  - "d:" a track that is already the extension's link address (the tracks of an album),
 *  - "a:" an album, "r:" an artist (their pages are loaded for the track list).
 *
 * With several music extensions, a search asks all of them at once (8 s at most), the same track found by several of them is listed
 * once (the most accurate matches first), and playing a track asks every extension that has it for links - again 8 s at most -
 * and answers with the best one: hi-res FLAC > FLAC / lossless > 999 kbps > 320 kbps > ... > previews.
 */
object MusicAddon {
    private const val ADDON_ID = "com.cncverse.stremiobridge.music"
    private const val SEARCH_LIMIT_MS = 8_000L
    private const val LOAD_LIMIT_MS = 15_000L
    /**
     * How long an extension may look for a song's links. It goes on after the answer too: a Telegram bot takes ten seconds or more
     * to send a new song, and stopping it at 20 s meant the song never played, however often it was tapped.
     */
    private const val LINKS_LIMIT_MS = 100_000L
    /** Looking in the other music extensions for a better link of the same track: all at once, this long at most. */
    private val BEST_LINK_LIMIT_MS: Long get() = MusicPrefs.linkSeconds * 1_000L
    /** Separates the parts of a "t:" id ([trackData]). */
    private const val SEP = '\u001F'

    /** The enabled music extensions. */
    fun apis(): List<MainApiWrapper> =
        StremioServer.loadedApis.filter { it.isMusic && !StremioServer.isSwitchedOff(it) }

    /**
     * Music gets its own small pool of threads: a search that is typed letter by letter, or a slow extension, must never use up the
     * threads the main add-on, the manifest and the tunnel check need (the shared plugin pool has 32).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val musicDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(16)

    private val musicScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + musicDispatcher)

    /**
     * [block] on the music threads, not as a child of the asking request: a network read cannot be interrupted, and a time limit
     * waits for its own children all the same. A song whose link was found at once still waited for the slowest of the others.
     */
    private suspend fun <T> detached(context: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext, block: suspend () -> T): T {
        val d = musicScope.async(context) { block() }
        try { return d.await() } finally { if (!d.isCompleted) d.cancel() }
    }

    private class Cached(val at: Long, val value: List<SearchResult>)
    private val searchCache = java.util.concurrent.ConcurrentHashMap<String, Cached>()
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<SearchResult>>>()
    private const val SEARCH_CACHE_MS = 90_000L

    /** Like runCatching, but a cancellation (timeout, the answer already sent) is passed on instead of being taken for a failure. */
    private inline fun <T> attempt(block: () -> T): T? =
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { null }

    /**
     * Extensions are unloaded and loaded again after an install or update (and by the watchdog): for those seconds there are
     * no music extensions, a search came back empty and a track "was unknown". Music requests wait for the reload to end.
     */
    private suspend fun awaitPlugins() {
        if (com.cncverse.stremiobridge.plugin.GlobalPluginManager.isPluginsLoaded.value) return
        val ok = withTimeoutOrNull(RELOAD_WAIT_MS) {
            com.cncverse.stremiobridge.plugin.GlobalPluginManager.isPluginsLoaded.first { it }
        }
        if (ok == null) ServerState.warn("[Music] extensions were still loading after ${RELOAD_WAIT_MS / 1000} s")
    }
    private const val RELOAD_WAIT_MS = 15_000L

    private fun api(internalName: String): MainApiWrapper? =
        apis().firstOrNull { it.internalName == internalName || it.pluginInternalName == internalName }

    private fun id(api: MainApiWrapper, kind: Char, url: String): String = StremioIds.encode(api.internalName, "$kind:$url")

    /** The address of a "t:" id with what playing it needs to find the same track elsewhere. */
    internal fun trackData(url: String, title: String, artist: String, query: String): String =
        listOf(url, title, artist, query).joinToString(SEP.toString()) { it.replace(SEP, ' ') }

    /** (address, title, artist, query) of [trackData]; ids made before it carry the address only. */
    internal fun splitTrack(data: String): List<String> = data.split(SEP).let { p -> List(4) { p.getOrElse(it) { "" } } }

    // ── Matching ────────────────────────────────────────────────────────────

    private val BRACKETS = Regex("""[(\[][^)\]]*[)\]]""")
    private val FEAT = Regex("""\s(feat\.?|ft\.?|featuring)\s.*$""", RegexOption.IGNORE_CASE)
    private val DASH_TAIL = Regex("""\s[-–—]\s(.*)$""")

    /**
     * Words that make a different recording of the same song: "Song (Instrumental)" is not "Song". Two titles only match when they
     * carry the same set of these. Remastered, "From <film>", "feat." and the like do not change the recording and are ignored.
     */
    private val VARIANTS = linkedMapOf(
        "instrumental" to Regex("""instrumental|karaoke|backing.?track|minus.?one|no.?vocals?|without.?vocals?|beat\s*only""", RegexOption.IGNORE_CASE),
        "acapella" to Regex("""a.?cap+el+a|vocals?\s*only""", RegexOption.IGNORE_CASE),
        "remix" to Regex("""remix|\brmx\b|\bvip\b|bootleg|mashup|\bflip\b""", RegexOption.IGNORE_CASE),
        "live" to Regex("""\blive\b|concert|in session""", RegexOption.IGNORE_CASE),
        "acoustic" to Regex("""acoustic|unplugged|piano version|stripped""", RegexOption.IGNORE_CASE),
        "cover" to Regex("""\bcover\b|tribute|made famous|in the style of""", RegexOption.IGNORE_CASE),
        "speed" to Regex("""sped.?up|slowed|reverb|nightcore|\b8d\b|lo.?fi|daycore|super.?slowed""", RegexOption.IGNORE_CASE),
        "extended" to Regex("""extended|club mix|radio edit|\bedit\b|short version|tv size""", RegexOption.IGNORE_CASE),
        "demo" to Regex("""\bdemo\b""", RegexOption.IGNORE_CASE),
        "reprise" to Regex("""reprise|\bsad version|female version|male version|duet version""", RegexOption.IGNORE_CASE),
    )

    /** Which [VARIANTS] a title is (from its brackets, its " - ..." tail or anywhere in it). */
    internal fun variantsOf(title: String): Set<String> = VARIANTS.filterValues { it.containsMatchIn(title) }.keys

    private fun plain(s: String): String {
        // apostrophes join (D'tour -> dtour): split, the "d" alone would match any other artist with a lone letter
        var x = s.replace(Regex("['’`´]"), "")
        x = java.text.Normalizer.normalize(x, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return x.lowercase().replace("&", " and ").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    }

    /** A title or artist reduced to lower-case words: no brackets, "feat. ...", " - Remastered 2011", accents or punctuation. */
    internal fun norm(s: String): String = plain(s.replace(BRACKETS, " ").replace(FEAT, "").replace(DASH_TAIL, ""))

    private fun words(s: String): Set<String> = norm(s).split(' ').filter { it.isNotEmpty() }.toSet()

    /** How well "title artist" answers the search: the share of the searched words found, plus a bonus for an exact title. */
    internal fun accuracy(query: String, title: String, artist: String): Double {
        val q = words(query)
        if (q.isEmpty()) return 0.0
        val have = words("$title $artist")
        val share = q.count { it in have }.toDouble() / q.size
        val exactTitle = norm(title).isNotEmpty() && (norm(query) == norm(title) || norm(query).startsWith(norm(title) + " ") || norm(query).endsWith(" " + norm(title)))
        // a variant nobody searched for (Instrumental, Sped up, Cover...) goes below the original
        val unasked = (variantsOf(title) - variantsOf(query)).size
        return share + (if (exactTitle) 0.5 else 0.0) - 0.6 * unasked
    }

    private val ARTIST_SPLIT = Regex("""\s*(,|&|/|;|\+|\bx\b|\band\b|\bwith\b|\bfeat\.?|\bft\.?|\bfeaturing\b|\bvs\.?)\s*""", RegexOption.IGNORE_CASE)

    /** The full names of the artists ("Matthew Ifield, Ted Fresco" -> [matthew ifield, ted fresco]); a leading "the" is dropped. */
    internal fun artistNames(s: String): Set<String> =
        s.split(ARTIST_SPLIT).map { plain(it).removePrefix("the ").trim() }.filter { it.length >= 2 }.toSet()

    /**
     * The same recording, strictly: the same title once cleaned, the same version (an Instrumental, Remix, Live, Sped up... only
     * matches the same kind), and at least one artist with exactly the same full name. Both artists must be known.
     */
    internal fun sameTrack(title1: String, artist1: String, title2: String, artist2: String): Boolean {
        if (norm(title1).isEmpty() || norm(title1) != norm(title2)) return false
        if (variantsOf(title1) != variantsOf(title2)) return false
        val a1 = artistNames(artist1); val a2 = artistNames(artist2)
        return a1.isNotEmpty() && a2.isNotEmpty() && a1.any { it in a2 }
    }

    private fun rawWords(s: String): Set<String> = plain(s).split(' ').filter { it.isNotEmpty() }.toSet()

    /**
     * How far a candidate is from the wanted track: the words of its title and the artists it has extra or lacks (an artist counts
     * double). 0 = the very same name and artists; the lowest is the most similar, with the least extras.
     */
    internal fun distance(title: String, artist: String, t: String, a: String): Int =
        (rawWords(title) xor rawWords(t)).size + 2 * (artistNames(artist) xor artistNames(a)).size

    private infix fun <T> Set<T>.xor(o: Set<T>): Set<T> = (this - o) + (o - this)

    /**
     * How sure a link is to be the right recording - this comes before its quality. Links from download services that find a song
     * by searching its name (YouTube converters, Spotify downloaders) can be another song or an instrumental; MusicBox gathers its
     * links that way, so its links come after the catalogue extensions (Monochrome, Octave...) that play the exact track they list.
     */
    internal fun trust(api: String, st: StremioStream): Int {
        val label = "${st.name.orEmpty()} ${st.title.orEmpty()} ${st.description.orEmpty()}"
        return when {
            BY_NAME.containsMatchIn(label) -> 0
            api.equals("MusicBox", true) -> 1
            else -> 2
        }
    }
    /**
     * Which extension's link is played when several have the track: Octave, then Arcod, then Monochrome, then MusicBox (any other
     * music extension after Monochrome). It comes after [trust] (a link found by searching a song's name stays last) and before the
     * quality: the first extension in this list that has the track wins, whatever the others' quality.
     */
    internal fun priority(api: String, equal: Boolean = MusicPrefs.equalTrust, order: List<String> = MusicPrefs.order): Int {
        if (equal) return 0
        val i = order.indexOfFirst { it.equals(api, true) }
        if (i >= 0) return 1000 - i
        return when {
            api.contains("octave", true) -> 4
            api.contains("arcod", true) -> 3
            api.contains("monochrome", true) -> 2
            api.contains("musicbox", true) -> 0
            else -> 1
        }
    }

    /**
     * How well a sound fits the wanted range: 2 inside it, 1 below the minimum (worse than wanted, still within the cap), 0 above the
     * maximum. 0 means "no limit" for either end. A link that fits nothing is still played when nothing fits better.
     */
    internal fun fit(rank: Int, min: Int = MusicPrefs.minRank, max: Int = MusicPrefs.maxRank): Int = when {
        max > 0 && rank > max -> 0
        min > 0 && rank < min -> 1
        else -> 2
    }

    /** Within one fit: the higher sound is better, except above the maximum where the nearest to it is. */
    internal fun soundKey(rank: Int, fit: Int): Int = if (fit == 0) -rank else rank

    /** Sort key of a link: the right recording, then the wanted sound, then the extension order, then the sound. */
    internal fun rankKey(api: String, st: StremioStream): List<Int> {
        val r = qualityRank(st)
        val f = fit(r)
        return listOf(trust(api, st), f, priority(api), soundKey(r, f), st.info?.quality ?: 0)
    }

    private val BY_NAME = Regex("""y2mate|ytmp3|youtube|\byt\b|cnvmp3|spotsaver|spotidown|spotifydownloads|spotify ?down|musicfab|rapidapi|savefrom|ssyoutube""", RegexOption.IGNORE_CASE)

    /** (extension, kind, address) of an id made by [id]; null when it is not one of ours. */
    private fun decode(id: String): Triple<MainApiWrapper, Char, String>? {
        val (ext, data) = StremioIds.decode(id) ?: return null
        if (data.length < 3 || data[1] != ':') return null
        val api = api(ext) ?: return null
        return Triple(api, data[0], data.substring(2))
    }

    // ── Responses ───────────────────────────────────────────────────────────

    private suspend fun ApplicationCall.reply(body: JsonObject, status: HttpStatusCode = HttpStatusCode.OK) {
        cors()
        respondText(body.toString(), ContentType.Application.Json, status)
    }

    private fun ApplicationCall.cors() {
        // (Allow-Origin is already set for every answer by the server: a second one made the header "*, *", which browsers refuse)
        response.header("Access-Control-Expose-Headers", "Retry-After")
    }

    suspend fun preflight(call: ApplicationCall) {
        call.cors()
        call.response.header("Access-Control-Allow-Methods", "GET, OPTIONS")
        call.response.header("Access-Control-Allow-Headers", "*")
        call.respondText("", status = HttpStatusCode.NoContent)
    }

    suspend fun manifest(call: ApplicationCall) {
        ServerState.info("[Request] music manifest")
        call.reply(buildJsonObject {
            put("id", ADDON_ID)
            put("name", "CNCVerse Music")
            put("version", "1.0.0")
            put("description", "Music from the CNCVerse Bridge music extensions (Monochrome, MusicBox...)")
            put("icon", "https://raw.githubusercontent.com/NivinCNC/CNCVerse-Bridge/refs/heads/main/logo.png")
            put("resources", buildJsonArray { listOf("search", "stream", "catalog").forEach { add(JsonPrimitive(it)) } })
            put("types", buildJsonArray { listOf("track", "album", "artist").forEach { add(JsonPrimitive(it)) } })
            put("contentType", "music")
        })
    }

    // ── Search ──────────────────────────────────────────────────────────────

    private enum class Kind { TRACK, ALBUM, ARTIST }

    private fun kindOf(r: SearchResult): Kind {
        val u = r.url.lowercase()
        return when {
            "/artist" in u -> Kind.ARTIST
            "/album" in u || "/releases" in u || r.type.lowercase() in setOf("series", "tvseries", "anime", "ova") -> Kind.ALBUM
            else -> Kind.TRACK
        }
    }

    /** "Title - Artist" names are split; without that shape the extension's own name stands in for the artist (the field is required). */
    private fun titleAndArtist(name: String, fallbackArtist: String): Pair<String, String> {
        // the last separator: titles carry " - " themselves ("Ghalat Fehmi - From \"Superstar\" - Asim Azhar"), artists rarely do
        for (sep in listOf(" - ", " – ", " — ", " • ", " | ")) {
            val i = name.lastIndexOf(sep)
            if (i > 0 && i < name.length - sep.length) return name.substring(0, i).trim() to name.substring(i + sep.length).trim()
        }
        return name.trim() to fallbackArtist
    }

    /**
     * The artist of a result whose extension gave a title only (Jhoomo): the app searches "Artist Title", so when the title is found
     * inside the searched words, the words around it are the artist. Null when the title is not in the search (or is all of it).
     * Without an artist the app finds no match for the song in the answer and plays nothing.
     */
    internal fun artistFromQuery(query: String, title: String): String? {
        val wanted = norm(title).split(' ').filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return null
        // each searched word with its cleaned form ("Don't" -> dont, "AC/DC" -> ac, dc), the original kept for the answer
        val entries = ArrayList<Pair<String, String>>()
        for (m in Regex("""\S+""").findAll(query)) for (w in plain(m.value).split(' ').filter { it.isNotEmpty() }) entries += m.value to w
        val at = (0..entries.size - wanted.size).firstOrNull { i -> wanted.indices.all { entries[i + it].second == wanted[it] } } ?: return null
        val rest = ArrayList<String>()
        for ((i, e) in entries.withIndex()) if (i < at || i >= at + wanted.size) if (rest.lastOrNull() != e.first) rest += e.first
        return rest.joinToString(" ").trim { it in " ,-–—&/;+" }.ifEmpty { null }
    }

    suspend fun search(call: ApplicationCall) {
        val q = call.request.queryParameters["q"].orEmpty().trim()
        ServerState.info("[Request] music search \"$q\"")
        awaitPlugins()
        val list = apis()
        if (q.isEmpty() || list.isEmpty()) return call.reply(buildJsonObject {
            put("tracks", JsonArray(emptyList())); put("albums", JsonArray(emptyList())); put("artists", JsonArray(emptyList()))
        })
        val searchStart = System.currentTimeMillis()
        val found = gather(list, q)
        class Track(val api: MainApiWrapper, val r: SearchResult, val title: String, val artist: String, val score: Double, val order: Int)
        val trackList = ArrayList<Track>()
        val albums = ArrayList<JsonObject>()
        val artists = ArrayList<JsonObject>()
        val seen = HashSet<String>()
        for ((api, results) in found) for ((i, r) in results.withIndex()) {
            if (!seen.add(api.internalName + "|" + r.url)) continue
            when (kindOf(r)) {
                Kind.TRACK -> {
                    val (title, named) = titleAndArtist(r.name, api.name)
                    // no artist in the name (only the extension's own name stands in): take it from what was searched
                    val artist = if (named == api.name) artistFromQuery(q, title) ?: named else named
                    trackList += Track(api, r, title, artist, accuracy(q, title, artist), i)
                }
                Kind.ALBUM -> {
                    val (title, artist) = titleAndArtist(r.name, api.name)
                    albums += buildJsonObject {
                        put("id", id(api, 'a', r.url)); put("title", title); put("artist", artist)
                        r.posterUrl?.takeIf { it.isNotBlank() }?.let { put("artworkURL", it) }
                        r.year?.let { put("year", it.toString()) }
                    }
                }
                Kind.ARTIST -> artists += buildJsonObject {
                    put("id", id(api, 'r', r.url)); put("name", r.name.trim())
                    r.posterUrl?.takeIf { it.isNotBlank() }?.let { put("artworkURL", it) }
                }
            }
        }
        // the most accurate answers first (an extension's own order breaks ties); a track several extensions found is listed once -
        // playing it looks in all of them for the best link anyway
        // (compared with the kept tracks of the same title only: every track against every other took seconds with several extensions)
        val kept = ArrayList<Track>()
        val byTitle = HashMap<String, MutableList<Track>>()
        for (tr in trackList.sortedWith(compareByDescending<Track> { it.score }.thenBy { it.order })) {
            val same = byTitle.getOrPut(norm(tr.title)) { ArrayList() }
            if (same.none { sameTrack(it.title, it.artist, tr.title, tr.artist) }) { kept += tr; same += tr }
        }
        val tracks = kept.map { tr ->
            buildJsonObject {
                put("id", id(tr.api, 't', trackData(tr.r.url, tr.title, tr.artist, q))); put("title", tr.title); put("artist", tr.artist)
                tr.r.posterUrl?.takeIf { it.isNotBlank() }?.let { put("artworkURL", it) }
            }
        }
        // what each extension answered and the first tracks sent back: the app picks a track from these by title and artist,
        // and plays nothing when none of them is the song (no "music stream" line follows then)
        ServerState.info("[Music] \"$q\": ${trackList.size} tracks (" + found.joinToString(", ") { (a, r) -> "${a.name} ${r.count { kindOf(it) == Kind.TRACK }}" } +
            "), ${tracks.size} after merging, ${System.currentTimeMillis() - searchStart} ms; first: " + kept.take(5).joinToString(" | ") { "${it.title} - ${it.artist} [${it.api.name}]" }.ifEmpty { "none" })
        kept.firstOrNull()?.takeIf { it.score >= 1.5 }?.let { readyAfterSearch(q, it.api, it.r.url) } ?: lastSearch.set(q)
        call.reply(buildJsonObject {
            put("tracks", JsonArray(tracks)); put("albums", JsonArray(albums)); put("artists", JsonArray(artists))
        })
    }

    /**
     * The search again with "-", "/", "_", "." and "+" as spaces: several music services read "CHEN-K Berang" as "CHEN but not K",
     * so the artist's own songs never came back. Null when it would be the same text.
     */
    internal fun altQuery(q: String): String? =
        q.replace(Regex("""(?<=\p{L})[-/_.+](?=\p{L})"""), " ").replace(Regex("\\s+"), " ").trim().takeIf { it != q.trim() }

    /** How long a search may take before it is answered with what has arrived (the app gives up after about 10 s). */
    private val ANSWER_LIMIT_MS: Long get() = MusicPrefs.searchSeconds * 1_000L
    /** Once an exact answer (every searched word, the title itself) is in, the others get this much longer. */
    private const val AFTER_EXACT_MS = 1_200L

    /**
     * Every music extension at the same time (also with [altQuery] when it differs), answered after [ANSWER_LIMIT_MS] at most, or
     * [AFTER_EXACT_MS] after an exact match arrived. A slow extension keeps searching in the background and its results are kept
     * in the search cache, so playing a track can still find it there. Before, the answer waited for the slowest extension and
     * the app sometimes gave up first ("Incoming request ended abruptly" in the log, no results shown).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun gather(list: List<MainApiWrapper>, q: String): List<Pair<MainApiWrapper, List<SearchResult>>> = coroutineScope {
        val alt = altQuery(q)
        val jobs = list.map { api ->
            api to async {
                val a = async { searchOne(api, q) }
                val b = alt?.let { async { searchOne(api, it) } }
                (a.await() + b?.await().orEmpty()).distinctBy { it.url }
            }
        }
        fun exact(rs: List<SearchResult>) = rs.any { r ->
            kindOf(r) == Kind.TRACK && titleAndArtist(r.name, "").let { (ti, ar) -> ar.isNotEmpty() && accuracy(q, ti, ar) >= 1.5 }
        }
        val start = System.currentTimeMillis()
        var exactAt = 0L
        val bell = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        jobs.forEach { it.second.invokeOnCompletion { bell.trySend(Unit) } }
        while (true) {
            val now = System.currentTimeMillis()
            val open = jobs.filter { !it.second.isCompleted }
            if (open.isEmpty()) break
            if (now - start >= ANSWER_LIMIT_MS) break
            if (exactAt == 0L && jobs.any { (_, d) -> d.isCompleted && runCatching { exact(d.getCompleted()) }.getOrDefault(false) }) exactAt = now
            var until = start + ANSWER_LIMIT_MS
            if (exactAt != 0L) {
                // the song is here: the others get a moment longer, unless they are known to take longer than that anyway
                until = minOf(until, exactAt + AFTER_EXACT_MS)
                if (now >= until || open.all { (a, _) -> (usualSearchMs[a.internalName] ?: 0L) > until - start + 500 }) break
            }
            withTimeoutOrNull(until - now) { bell.receive() }
        }
        val late = jobs.filter { !it.second.isCompleted }.map { it.first.name }
        if (late.isNotEmpty()) ServerState.info("[Music] \"$q\": answered without ${late.joinToString()} (still searching, kept for playing)")
        jobs.map { (api, d) ->
            val rs = if (d.isCompleted) runCatching { d.getCompleted() }.getOrDefault(emptyList()) else { d.cancel(); emptyList() }
            api to rs
        }
    }

    /** How long each extension's searches take, on average (the newest counts most). */
    private val usualSearchMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** One extension's results for a query: kept for a minute and a half, and a second ask for the same query waits for the first. */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private suspend fun searchOne(api: MainApiWrapper, q: String): List<SearchResult> {
        val key = api.internalName + "|" + q.lowercase()
        val now = System.currentTimeMillis()
        searchCache[key]?.let { if (now - it.at < SEARCH_CACHE_MS) return it.value }
        if (searchCache.size > 200) searchCache.entries.removeIf { now - it.value.at >= SEARCH_CACHE_MS }
        val job = inFlight.computeIfAbsent(key) {
            kotlinx.coroutines.GlobalScope.async(musicDispatcher) {
                try {
                    val t0 = System.currentTimeMillis()
                    val res = withTimeoutOrNull(SEARCH_LIMIT_MS) { attempt { api.search(q) } }.orEmpty()
                    val took = System.currentTimeMillis() - t0
                    usualSearchMs[api.internalName] = usualSearchMs[api.internalName]?.let { (it * 2 + took) / 3 } ?: took
                    if (res.isNotEmpty()) searchCache[key] = Cached(System.currentTimeMillis(), res)
                    res
                } finally { inFlight.remove(key) }
            }
        }
        return job.await()
    }

    // ── Album / artist ──────────────────────────────────────────────────────

    private class Page(val at: Long, val info: MediaInfo)
    private val pages = java.util.concurrent.ConcurrentHashMap<String, Page>()
    private const val PAGE_MS = 10 * 60_000L

    private suspend fun loadInfo(api: MainApiWrapper, url: String): MediaInfo? {
        val key = api.internalName + "|" + url
        val now = System.currentTimeMillis()
        pages[key]?.let { if (now - it.at < PAGE_MS) return it.info }
        val info = withTimeoutOrNull(LOAD_LIMIT_MS) { detached { attempt { api.load(url) } } } ?: return null
        if (pages.size >= 60) pages.entries.sortedBy { it.value.at }.take(20).forEach { pages.remove(it.key) }
        pages[key] = Page(now, info)
        return info
    }

    private fun trackObjects(api: MainApiWrapper, info: MediaInfo, artist: String): List<JsonObject> {
        val eps = info.episodes.orEmpty()
        if (eps.isEmpty() && info.dataUrl.isNotBlank()) {
            return listOf(buildJsonObject {
                put("id", id(api, 'd', info.dataUrl)); put("title", info.name); put("artist", artist)
                info.posterUrl?.takeIf { it.isNotBlank() }?.let { put("artworkURL", it) }
            })
        }
        eps.zipWithNext { a, b -> if (a.dataUrl != b.dataUrl) follows(api, a.dataUrl, b.dataUrl) }
        return eps.mapIndexed { i, e ->
            buildJsonObject {
                put("id", id(api, 'd', e.dataUrl))
                put("title", e.name?.takeIf { it.isNotBlank() } ?: "Track ${i + 1}")
                put("artist", artist)
                (e.posterUrl?.takeIf { it.isNotBlank() } ?: info.posterUrl?.takeIf { it.isNotBlank() })?.let { put("artworkURL", it) }
            }
        }
    }

    suspend fun album(call: ApplicationCall) {
        val d = decode(call.parameters["id"].orEmpty()) ?: return call.reply(error("Unknown album"), HttpStatusCode.NotFound)
        val (api, _, url) = d
        val info = loadInfo(api, url) ?: return call.reply(error("Album not found"), HttpStatusCode.NotFound)
        val artist = info.cast?.firstOrNull()?.takeIf { it.isNotBlank() } ?: titleAndArtist(info.name, api.name).second
        val tracks = trackObjects(api, info, artist)
        call.reply(buildJsonObject {
            put("id", call.parameters["id"].orEmpty()); put("title", info.name); put("artist", artist)
            info.posterUrl?.takeIf { it.isNotBlank() }?.let { put("artworkURL", it) }
            info.year?.let { put("year", it.toString()) }
            info.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
            put("trackCount", tracks.size)
            put("tracks", JsonArray(tracks))
        })
    }

    suspend fun artist(call: ApplicationCall) {
        val d = decode(call.parameters["id"].orEmpty()) ?: return call.reply(error("Unknown artist"), HttpStatusCode.NotFound)
        val (api, _, url) = d
        val info = loadInfo(api, url) ?: return call.reply(error("Artist not found"), HttpStatusCode.NotFound)
        val tracks = trackObjects(api, info, info.name)
        call.reply(buildJsonObject {
            put("id", call.parameters["id"].orEmpty()); put("name", info.name)
            info.posterUrl?.takeIf { it.isNotBlank() }?.let { put("artworkURL", it) }
            info.description?.takeIf { it.isNotBlank() }?.let { put("bio", it) }
            info.genres?.takeIf { it.isNotEmpty() }?.let { g -> put("genres", buildJsonArray { g.forEach { add(JsonPrimitive(it)) } }) }
            put("topTracks", JsonArray(tracks))
            put("albums", JsonArray(emptyList()))
        })
    }

    // ── Stream ──────────────────────────────────────────────────────────────

    private fun error(message: String): JsonObject = buildJsonObject { put("error", message) }

    private val LOSSLESS = Regex("flac|lossless|hi-?res|alac|24.?bit", RegexOption.IGNORE_CASE)
    private val HI_RES = Regex("""hi-?res|24.?bit|(88|96|176|192)(\.\d)?\s*khz""", RegexOption.IGNORE_CASE)
    /** "MP3 320", "AAC_256", "OGG-320": the sound's kbps right behind its format. */
    private val FORMAT_KBPS = Regex("""(?<![a-z0-9])(?:mp3|aac|m4a|ogg|vorbis|opus|cbr|vbr)[\s_\-:.(\[]*(\d{2,3})(?!\d|\s*k?hz)""", RegexOption.IGNORE_CASE)
    /** "..._320.mp4", "/128.mp3", "song-160.m4a" */
    private val URL_KBPS = Regex("""[_/\-.](320|256|192|160|128|96|64|48)(?:kbps|k)?\.(?:mp3|m4a|mp4|aac|ogg|opus)$""", RegexOption.IGNORE_CASE)
    /** The usual steps; a measured 316 or 324 is a 320 file with its cover picture and its uneven frames. */
    private val STEPS = intArrayOf(48, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)

    /** What the file itself says about its sound (link -> kbps; 2000 = lossless, 3000 = hi-res), read while the link is checked. */
    private val heard = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Links whose file is a 30-second sample although nothing in their name says so. */
    private val samples = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The rank of a sound file from its first bytes; null when they do not tell. */
    internal fun rankOf(f: FileFacts.Facts, total: Long?): Int? {
        if (f.lossless) return if (f.hiRes) 3000 else 2000
        val k = f.kbps ?: run {
            val s = f.seconds ?: return null
            if (total == null || s < 20) return null
            (total * 8 / s / 1000).toInt()
        }
        if (k !in 24..1_500) return null
        return STEPS.minByOrNull { Math.abs(it - k) }!!.takeIf { Math.abs(it - k) <= it * 0.08 } ?: k
    }

    private val KBPS = Regex("""(\d{2,4})\s*k(?:bps|b/s|bit/s|bits)?\b""", RegexOption.IGNORE_CASE)
    private val PREVIEW = Regex("""preview|30.?s(ec)?\b|snippet""", RegexOption.IGNORE_CASE)

    private fun playable(it: StremioStream) =
        it.url?.startsWith("http", true) == true && it.externalUrl == null && it.infoHash == null && it.ytId == null

    /**
     * How good a link sounds: hi-res FLAC 3000, FLAC / lossless 2000, otherwise the kbps the extension names (999, 320, 256...),
     * an .mp3 / .m4a without one 128, unknown 100; a preview (30-second sample) always comes last.
     * The quality the extension set on the link counts as kbps (MusicBox "1411p" = CD FLAC: 1000-1999 is lossless, 2000+ hi-res).
     * What the file itself says ([heard]) wins over all of it: many sites call a 128 kbps file "320kbps" or an MP3 "FLAC".
     */
    internal fun qualityRank(st: StremioStream): Int {
        val rank = heard[st.url.orEmpty()] ?: statedRank(st)
            ?: if (st.url.orEmpty().substringBefore('?').substringAfterLast('.', "").lowercase() in setOf("mp3", "m4a", "aac", "mp4", "ogg", "opus")) 128 else 100
        return if (PREVIEW.containsMatchIn(labelOf(st)) || st.url in samples) rank - 10_000 else rank
    }

    private fun labelOf(st: StremioStream) = "${st.name.orEmpty()} ${st.title.orEmpty()} ${st.description.orEmpty()}"

    /** What the link's name, address and extension say about its sound; null when they say nothing. */
    private fun statedRank(st: StremioStream): Int? {
        val label = labelOf(st)
        val path = st.url.orEmpty().substringBefore('?')
        val ext = path.substringAfterLast('.', "").lowercase()
        val q = st.info?.quality ?: 0
        return when {
            (LOSSLESS.containsMatchIn(label) || ext == "flac") && HI_RES.containsMatchIn(label) -> 3000
            q >= 2000 -> 3000
            LOSSLESS.containsMatchIn(label) || ext == "flac" || ext == "alac" || q >= 1000 -> 2000
            else -> ((KBPS.findAll(label) + FORMAT_KBPS.findAll(label)).mapNotNull { it.groupValues[1].toIntOrNull() } + q).filter { it in 32..1999 }.maxOrNull()
                ?: URL_KBPS.find(path)?.groupValues?.get(1)?.toIntOrNull()
        }
    }

    /** The link to play: the best [qualityRank]; links that are not audio files are skipped. */
    internal fun pickBest(streams: List<StremioStream>): StremioStream? =
        streams.filter(::playable).maxWithOrNull(compareBy<StremioStream>({ qualityRank(it) }, { it.info?.quality ?: 0 }))

    internal fun formatOf(url: String, label: String): String? {
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return when {
            ext in setOf("mp3", "flac", "aac", "m4a") -> ext
            ext == "mp4" || ext == "m4b" -> "m4a"
            LOSSLESS.containsMatchIn(label) && !label.contains("alac", true) -> "flac"
            else -> null
        }
    }

    /** One extension's links for one track: being collected, or ready. Several requests for the same track share it. */
    private class LinkJob {
        val at = System.currentTimeMillis()
        val links = java.util.concurrent.CopyOnWriteArrayList<StremioStream>()
        @Volatile var doneAt = 0L
        /** Stopped before the extension was through: not what it has for this track. */
        @Volatile var cut = false
        @Volatile var job: kotlinx.coroutines.Job? = null
        /** Requests waiting for it; the ones that only get a song ready do not count. */
        val waiting = java.util.concurrent.atomic.AtomicInteger()
        val bells = java.util.concurrent.CopyOnWriteArraySet<kotlinx.coroutines.channels.Channel<Unit>>()
        fun ring() = bells.forEach { it.trySend(Unit) }
    }
    private val linkJobs = java.util.concurrent.ConcurrentHashMap<String, LinkJob>()
    /** Links are given out again for this long (a song played twice, the next song got ready early); they are asked before that. */
    private const val LINKS_KEPT_MS = 12 * 60_000L

    /**
     * Every link an extension gives for one track (its page is loaded first for a "t:" id), collected on the music threads and not
     * for one request: when the app gives up on a slow song, the search goes on, and the next tap finds the link ready.
     */
    private fun linksOf(api: MainApiWrapper, kind: Char, url: String): LinkJob {
        val key = api.internalName + "|" + kind + "|" + url
        synchronized(linkJobs) {
            val now = System.currentTimeMillis()
            linkJobs[key]?.let { j -> if (j.doneAt == 0L || now - j.doneAt < (if (j.links.isEmpty() || j.cut) 2_000L else LINKS_KEPT_MS)) return j }
            if (linkJobs.size > 100) linkJobs.entries.removeIf { it.value.doneAt != 0L && now - it.value.doneAt > 60_000L }
            val made = LinkJob()
            linkJobs[key] = made
            made.job = musicScope.launch {
                try {
                    withTimeoutOrNull(LINKS_LIMIT_MS) {
                        val data = if (kind == 't') {
                            val info = loadInfo(api, url)
                            info?.episodes?.firstOrNull()?.dataUrl ?: info?.dataUrl?.takeIf { it.isNotBlank() } ?: url
                        } else url
                        // each link counts from the moment the extension hands it over, not only when it is through with all of them
                        val sink = LinkSink { l -> if (made.links.none { it.url == l.url }) { made.links.add(l); if (playable(l)) checkLater(l); made.ring() } }
                        detached(sink) { attempt { api.loadLinks(data) } }.orEmpty()
                            .forEach { l -> if (made.links.none { it.url == l.url }) { made.links.add(l); if (playable(l)) checkLater(l) } }
                    }
                } finally {
                    made.doneAt = System.currentTimeMillis()
                    made.ring()
                }
            }
            return made
        }
    }

    /** Music extensions whose songs come from a bot with a daily limit: never asked for a song nobody has tapped yet. */
    private fun limited(api: MainApiWrapper): Boolean = api.internalName.contains("tgmusic", true) || api.name.contains("telegram", true)

    // ── Getting songs ready ─────────────────────────────────────────────────

    private val lastSearch = java.util.concurrent.atomic.AtomicReference("")
    private val lastPlayed = java.util.concurrent.atomic.AtomicReference("")
    /** Album and artist lists: which track comes after which. */
    private val nextOf = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 2_000
    })
    private fun follows(api: MainApiWrapper, url: String, next: String) { nextOf[api.internalName + "|" + url] = next }

    /** The song that was searched for by name is nearly always the one that is played: its link is looked up while the list is read. */
    private fun readyAfterSearch(q: String, api: MainApiWrapper, url: String) {
        lastSearch.set(q)
        if (!MusicPrefs.readyAhead || limited(api)) return
        musicScope.launch {
            kotlinx.coroutines.delay(300) // still typing: the next search is on its way
            if (lastSearch.get() == q) linksOf(api, 't', url)
        }
    }

    /**
     * An album is playing: the next track's link is looked up before this one is over. A bot that has to send the file first gets
     * its message only once this track has really been listened to for a while.
     */
    private fun readyNext(api: MainApiWrapper, url: String) {
        val key = api.internalName + "|" + url
        lastPlayed.set(key)
        if (!MusicPrefs.readyAhead) return
        val next = nextOf[key] ?: return
        musicScope.launch {
            kotlinx.coroutines.delay(if (limited(api)) 25_000L else 3_000L)
            if (lastPlayed.get() == key) linksOf(api, 'd', next)
        }
    }

    /** The same track in another music extension: its results for the original search (usually still cached), else for "title artist". */
    private suspend fun findIn(api: MainApiWrapper, title: String, artist: String, query: String): SearchResult? {
        // of the tracks that are the same recording, the most similar one: the fewest extra words and extra artists
        fun match(results: List<SearchResult>) = results.filter { r ->
            kindOf(r) == Kind.TRACK && titleAndArtist(r.name, "").let { (t, a) -> sameTrack(title, artist, t, a) }
        }.minByOrNull { r -> titleAndArtist(r.name, "").let { (t, a) -> distance(title, artist, t, a) } }
        val first = if (query.isNotBlank()) searchOne(api, query) else emptyList()
        var r = match(first)
        val second = if (r == null) searchOne(api, "$title $artist".trim()) +
            (altQuery(query)?.let { searchOne(api, it) }.orEmpty()) else emptyList()
        if (r == null) r = match(second)
        if (r != null) ServerState.info("[Music] ${api.name}: same track \"${r.name.take(80)}\"")
        else {
            // what it did have, so a wrong rejection can be seen: the same title first, then its first results
            val tracks = (first + second).filter { kindOf(it) == Kind.TRACK }.distinctBy { it.url }
            val near = tracks.sortedByDescending { norm(titleAndArtist(it.name, "").first) == norm(title) }.take(3)
            ServerState.info("[Music] ${api.name}: no \"$title\" by $artist" +
                if (near.isEmpty()) " (no tracks found)" else " - closest: " + near.joinToString(" | ") { "\"${it.name.take(70)}\"" })
        }
        return r
    }

    /** Once a link from an exact-track extension is in, the others get this much longer to beat it. */
    private const val AFTER_TRUSTED_MS = 1_500L

    /**
     * The links of the track from its own extension and from the others, answered as soon as waiting cannot help: at once when a
     * link from an exact-track extension is in and no extension that [priority] puts before it is still looking, [AFTER_TRUSTED_MS]
     * after the first link from an exact-track extension, at [BEST_LINK_LIMIT_MS] when any link is in.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun collectLinks(
        api: MainApiWrapper, kind: Char, url: String, others: List<MainApiWrapper>, title: String, artist: String, query: String,
    ): List<Pair<MainApiWrapper, List<StremioStream>>> = coroutineScope {
        val bell = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val found = java.util.concurrent.ConcurrentHashMap<MainApiWrapper, LinkJob>()
        fun follow(a: MainApiWrapper, j: LinkJob) { j.waiting.incrementAndGet(); j.bells.add(bell); found[a] = j; bell.trySend(Unit) }
        follow(api, linksOf(api, kind, url))
        // the others first have to find the track; the ones that do not have it are out of the race
        val looking = others.map { o ->
            o to launch {
                withTimeoutOrNull(BEST_LINK_LIMIT_MS) { findIn(o, title, artist, query) }?.let { r -> follow(o, linksOf(o, 't', r.url)) }
            }.also { l -> l.invokeOnCompletion { bell.trySend(Unit) } }
        }
        fun open(a: MainApiWrapper) = found[a]?.let { it.doneAt == 0L } ?: (looking.firstOrNull { it.first == a }?.second?.isActive == true)
        fun links() = found.flatMap { (a, j) -> j.links.map { a to it } }
        val everyone = listOf(api) + others
        val start = System.currentTimeMillis()
        var trustedAt = 0L
        try {
            while (true) {
                val open = everyone.filter { open(it) }
                val now = System.currentTimeMillis()
                val links = links().filter { playable(it.second) }
                if (open.isEmpty()) break
                val trusted = links.filter { (a, s) -> trust(a.name, s) == 2 && fit(qualityRank(s)) == 2 }
                // nothing can rank above this link: no extension that comes before it in [priority] is still looking. One that is
                // still handing over its own links may have a better one in a moment
                val top = trusted.maxOfOrNull { priority(it.first.name) }
                val settled = trusted.any { (a, s) -> found[a]?.doneAt != 0L || qualityRank(s) >= 2000 }
                if (settled && !MusicPrefs.equalTrust && top != null && open.none { priority(it.name) > top }) break
                // all equal: only the best sound beats waiting, and nothing is better than the wanted maximum
                val best = MusicPrefs.maxRank.takeIf { it > 0 } ?: 3000
                if (MusicPrefs.equalTrust && trusted.any { qualityRank(it.second) >= best }) break
                if (trusted.isNotEmpty() && trustedAt == 0L) trustedAt = now
                if (trustedAt != 0L && now - trustedAt >= AFTER_TRUSTED_MS) break
                if (links.isNotEmpty() && now - start >= BEST_LINK_LIMIT_MS) break
                val until = minOf(if (trustedAt != 0L) trustedAt + AFTER_TRUSTED_MS else Long.MAX_VALUE,
                    if (now - start < BEST_LINK_LIMIT_MS) start + BEST_LINK_LIMIT_MS else Long.MAX_VALUE)
                withTimeoutOrNull(minOf(until - now, 60_000L)) { bell.receive() }
            }
            // answered: whoever is still looking for this request alone can stop (a bot is not asked for a song that already plays)
            if (links().any { playable(it.second) }) found.forEach { (_, j) -> if (j.doneAt == 0L && j.waiting.get() == 1) { j.cut = true; j.job?.cancel() } }
            found.map { (a, j) -> a to j.links.toList() }
        } finally {
            looking.forEach { it.second.cancel() }
            found.values.forEach { it.bells.remove(bell); it.waiting.decrementAndGet() }
        }
    }

    private val probeClient by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS).readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true).build()
    }
    private const val PROBE_LIMIT_MS = 3_500L

    /** 0 = answers, 1 = answers only with the extension's headers, -1 = refused / dead; unknown (a failed check) counts as 0. */
    private fun probe(st: StremioStream): Int {
        val url = st.url.orEmpty()
        if (!url.startsWith("http", true) || com.cncverse.stremiobridge.cache.StreamLinkClassifier.isLoopbackUrl(url)) return 0
        fun ask(headers: Map<String, String>): Int? = try {
            val b = okhttp3.Request.Builder().url(url).header("Range", "bytes=0-${FileFacts.HEAD - 1}")
            headers.forEach { (k, v) -> if (!k.equals("range", true) && !k.equals("host", true)) runCatching { b.header(k, v) } }
            probeClient.newCall(b.build()).execute().use { r -> if (r.isSuccessful && heard[url] == null) listen(url, headers, r); r.code }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { null }
        val none = ask(emptyMap())
        if (none == null || none in 200..299) return 0
        val h = st.behaviorHints?.proxyHeaders?.request.orEmpty()
        if (h.isNotEmpty()) { val withH = ask(h); if (withH != null && withH in 200..299) return 1 }
        return if (none in 400..499 || none >= 500) -1 else 0
    }

    /** Notes how the file behind [url] is stored, from the first bytes the check gets anyway. */
    private fun listen(url: String, headers: Map<String, String>, r: okhttp3.Response) = runCatching {
        val type = r.header("Content-Type").orEmpty().lowercase()
        if (type.startsWith("text/") || "mpegurl" in type || "dash" in type) return@runCatching
        fun bytes(x: okhttp3.Response, n: Int): ByteArray? {
            val src = x.body?.source() ?: return null
            runCatching { src.request(n.toLong()) }
            return src.buffer.readByteArray(minOf(n.toLong(), src.buffer.size))
        }
        val total = if (r.code == 206) r.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() else r.header("Content-Length")?.toLongOrNull()
        val facts = FileFacts.read(bytes(r, FileFacts.HEAD) ?: return@runCatching, total) { from, n ->
            if (r.code != 206) null else runCatching {
                val b = okhttp3.Request.Builder().url(url).header("Range", "bytes=$from-${from + n - 1}")
                headers.forEach { (k, v) -> if (!k.equals("range", true) && !k.equals("host", true)) runCatching { b.header(k, v) } }
                probeClient.newCall(b.build()).execute().use { x -> if (x.code == 206) bytes(x, n) else null }
            }.getOrNull()
        } ?: return@runCatching
        // (a video file's bitrate says nothing about its sound)
        if (type.startsWith("video/") && !facts.lossless && facts.kbps == null && !url.substringBefore('?').endsWith(".m4a", true) && (total ?: 0) > 40_000_000L) return@runCatching
        if (facts.seconds != null && facts.seconds in 28.0..31.5) { if (samples.size > 3_000) samples.clear(); samples.add(url) }
        rankOf(facts, total)?.let { if (heard.size > 3_000) heard.clear(); heard[url] = it }
    }

    private class Checked(val at: Long, val answer: kotlinx.coroutines.Deferred<Int>)
    private val checks = java.util.concurrent.ConcurrentHashMap<String, Checked>()
    private const val CHECK_KEPT_MS = 60_000L

    /** Asks the link now, so the answer is there when the link is chosen; asked once a minute at most. */
    private fun checkLater(st: StremioStream): kotlinx.coroutines.Deferred<Int> {
        val key = st.url.orEmpty()
        val now = System.currentTimeMillis()
        checks[key]?.let { if (now - it.at < CHECK_KEPT_MS) return it.answer }
        if (checks.size > 300) checks.entries.removeIf { now - it.value.at > CHECK_KEPT_MS }
        val made = Checked(now, musicScope.async { probe(st) })
        checks[key] = made
        return made.answer
    }

    /**
     * The first of [ranked] (best first) that really answers; the best one when none does (nothing to lose) or the check is
     * too slow. Second: true when that link needs the bridge to fetch it with the extension's headers. Null when all are refused.
     */
    private suspend fun firstWorking(ranked: List<Pair<MainApiWrapper, StremioStream>>): Pair<Pair<MainApiWrapper, StremioStream>, Boolean>? {
        val cands = ranked.distinctBy { it.second.url }.take(4)
        val result = run {
            val ds = cands.map { c -> checkLater(c.second) }
            var found: Pair<Pair<MainApiWrapper, StremioStream>, Boolean>? = null
            for ((i, d) in ds.withIndex()) {
                val r = withTimeoutOrNull(PROBE_LIMIT_MS) { d.await() } ?: 0
                if (r >= 0) { found = cands[i] to (r == 1); break }
                ServerState.info("[Music] ${cands[i].first.name} link refused (${cands[i].second.url.orEmpty().substringBefore('?').takeLast(60)}) - trying the next one")
            }
            found
        }
        return result
    }

    /** Drops the collections made before [since] that hold one of [links]; false when there are none. */
    private fun forgetOld(since: Long, links: Set<String?>): Boolean =
        synchronized(linkJobs) { linkJobs.entries.removeIf { (_, j) -> j.at < since && j.links.any { it.url in links } } }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun stream(call: ApplicationCall) {
        val rawId = call.parameters["id"].orEmpty()
        awaitPlugins()
        val (api, kind, data) = decode(rawId) ?: return call.reply(error("Unknown track"), HttpStatusCode.NotFound)
        val (url, title, artist, query) = if (kind == 't') splitTrack(data) else listOf(data, "", "", "")
        val others = if (kind == 't' && title.isNotBlank()) apis().filter { it.internalName != api.internalName } else emptyList()
        ServerState.info("[Request] music stream ${api.name}" + if (others.isEmpty()) "" else " (+ ${others.size} more extension(s) for the best link)")
        val started = System.currentTimeMillis()
        fun ranked(all: List<Pair<MainApiWrapper, List<StremioStream>>>) = all.flatMap { (a, links) -> links.filter(::playable).map { a to it } }
            // the right recording first, the best quality among those
            // (each key once: what is known of a file can change while the list is being sorted)
            .map { rankKey(it.first.name, it.second) to it }
            .sortedWith { (kx, _), (ky, _) -> kx.indices.firstNotNullOfOrNull { i -> ky[i].compareTo(kx[i]).takeIf { it != 0 } } ?: 0 }
            .map { it.second }
        var all = collectLinks(api, kind, url, others, title, artist, query)
        var ranked = ranked(all)
        // the best link is asked for its first bytes before it is handed out: a dead or refused one (expired, a host that wants the
        // extension's headers) made the song not play at all although the next link was fine
        var checked = if (ranked.isEmpty()) null else firstWorking(ranked)
        if (checked == null && ranked.isNotEmpty() && forgetOld(started, ranked.map { it.second.url }.toSet())) {
            // links kept from before that have run out: looked up again
            all = collectLinks(api, kind, url, others, title, artist, query)
            ranked = ranked(all)
            checked = if (ranked.isEmpty()) null else firstWorking(ranked)
        }
        if (ranked.isEmpty()) return call.reply(error("No playable link for this track"), HttpStatusCode.NotFound)
        // the checks also told how the files really sound: a better one that was checked too goes first. When the chosen one turned
        // out worse than its name says, or its name says nothing, the checks of the others get a moment to finish
        val chosen = checked?.first?.second
        if (chosen != null && ranked.size > 1) {
            val said = statedRank(chosen)
            if (said == null || (heard[chosen.url.orEmpty()] ?: said) < said || chosen.url in samples)
                withTimeoutOrNull(700L) { ranked.distinctBy { it.second.url }.take(4).map { checkLater(it.second) }.forEach { it.await() } }
        }
        val again = ranked(all)
        if (again.first().second.url != checked?.first?.second?.url) again.take(4).firstNotNullOfOrNull { c ->
            checks[c.second.url.orEmpty()]?.answer?.takeIf { it.isCompleted && !it.isCancelled }?.getCompleted()?.takeIf { it >= 0 }?.let { c to (it == 1) }
        }?.let { checked = it }
        ranked = again
        val (bestApi, best) = checked?.first ?: ranked.first() // all refused: nothing to lose
        val needsHelp = checked?.second == true
        readyNext(api, url)
        ServerState.info("[Music] links: " + ranked.take(8).joinToString(", ") { (a, s) ->
            "${a.name} [trust ${trust(a.name, s)}, ${qualityRank(s)}" + (s.info?.quality?.let { ", q$it" } ?: "") + "] " + s.title.orEmpty().take(40)
        })
        ServerState.info("[Music] \"${title.ifBlank { url.take(60) }}\" by ${artist.ifBlank { "?" }}: ${ranked.size} links from ${all.count { it.second.isNotEmpty() }} extension(s); playing ${bestApi.name} \"${best.title.orEmpty().ifBlank { best.name.orEmpty() }.take(60)}\" (${System.currentTimeMillis() - started} ms)" +
            if (trust(bestApi.name, best) < 2) " - found by searching the song's name: it can be another song or version" else "")
        val label = "${best.name} ${best.title}"
        val rawUrl = best.url.orEmpty()
        val out = StremioServer.prepareMusicStream(best, StremioServer.musicBase(call), needsHelp)
        val outUrl = out.url ?: rawUrl
        val hls = best.info?.linkType.equals("M3U8", true) || rawUrl.substringBefore('?').endsWith(".m3u8", true)
        call.reply(buildJsonObject {
            put("url", outUrl)
            // what the file really is, where the check has read it: an MP3 announced as FLAC does not play in every app
            val real = heard[rawUrl]
            formatOf(rawUrl, if (real != null && real < 2000) "" else label)?.let { put("format", it) }
            if (if (real != null) real >= 2000 else LOSSLESS.containsMatchIn(label)) put("quality", "lossless")
            if (hls) put("manifest", "hls")
        })
    }
}
