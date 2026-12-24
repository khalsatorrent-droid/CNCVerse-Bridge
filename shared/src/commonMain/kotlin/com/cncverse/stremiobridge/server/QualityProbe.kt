package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.format.StreamVariables
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Gives streams their real resolution.
 *
 * Many extensions (AniPM's Settlar player, Anidap, most embed hosts) return one adaptive HLS master
 * playlist and report no quality, so the bridge could only call it "Auto" and sorted it last. The
 * master playlist itself lists every rendition (RESOLUTION=1920x1080, BANDWIDTH=...). This reads it,
 * sets the stream's quality to the best rendition, and can optionally split it into one entry per
 * rendition so the player (or the user) can pick 1080p / 720p / 480p directly.
 */
object QualityProbe {
    /** [videoOnly]: its CODECS name no sound codec (the sound comes from somewhere else in the master). */
    class Variant(val url: String, val height: Int, val bandwidth: Long, val videoOnly: Boolean = false, val ease: Int = 2, /** [bandwidth] is the stated average, not the peak */ val average: Boolean = false)

    /**
     * What a master playlist lists; [externalAudio] = the sound lives in separate playlists (the master must stay), [subtitles] = it
     * brings its own subtitle playlists, [guessed] = it names no resolutions: the heights are worked out from the bitrate.
     */
    class Probe(val variants: List<Variant>, val externalAudio: Boolean, val languages: List<String> = emptyList(), val subtitles: Boolean = false, val guessed: Boolean = false,
        /** Not a list of renditions but the pieces of the one there is. */ val media: Boolean = false,
        /** A DASH manifest: read for its resolution and bitrate only. */ val dash: Boolean = false)

    private class Cached(val at: Long, val probe: Probe, val ttl: Long = TTL_MS)

    private const val TTL_MS = 30 * 60_000L
    private val NAMED_RES = Regex("(?<![A-Za-z0-9])(?:\\d{3,4}p|4k|uhd|fhd)(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    private const val KNOWN_BUDGET_MS = 1_000L
    private val cache = ConcurrentHashMap<String, Cached>()
    // Playlist reads are tiny: with 8 at a time 40+ HLS links needed several waves and the request waited for the last one
    private val limit = Semaphore(16)
    /** A playlist that could not be read is tried again after this long (it used to be remembered as "no renditions" for 30 minutes). */
    private const val FAIL_TTL_MS = 2 * 60_000L
    // Reads run here, not inside the request: a blocking read cannot be cut short, so the request used to wait for it well past
    // its budget, and the reads still queued were dropped instead of being finished for the next request.
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Unit>>()

    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns).fastFallback(true)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .addInterceptor(com.cncverse.stremiobridge.network.CfCookieInterceptor)
            .build()
    }

    /**
     * The common height tier of a picture of [width] x [height]. Wide films are letterboxed
     * (1920x800 is "1080p"), so the width counts as much as the height.
     */
    fun tierOf(width: Int, height: Int): Int {
        // a film held upright (short dramas: 1080x1920) is as sharp as the same one lying down, not "4K"
        val w = maxOf(width, height)
        val h = if (width > 0) minOf(width, height) else height
        return when {
            w >= 3000 || h >= 1800 -> 2160
            w >= 2300 || h >= 1300 -> 1440
            w >= 1700 || h >= 960 -> 1080
            w >= 1100 || h >= 640 -> 720
            w >= 900 || h >= 520 -> 576
            w >= 700 || h >= 400 -> 480
            w >= 500 || h >= 300 -> 360
            else -> 240
        }
    }

    /**
     * How sure it is that a device can show this picture format: of two renditions of the same size the surer one is played.
     * Dolby Vision alone comes out green and purple where it is not supported, AV1 and VP9 need a newer chip.
     */
    internal fun easeOf(codecs: String?): Int {
        val c = codecs?.lowercase() ?: return 2
        return when {
            listOf("avc", "hvc1", "hev1").any { it in c } -> 2
            listOf("dvh", "dva", "dav1").any { it in c } -> 0
            listOf("av01", "vp09", "vp9").any { it in c } -> 1
            else -> 2
        }
    }

    /** Rough tier from the bitrate, for playlists that give no RESOLUTION at all. */
    fun tierFromBandwidth(bps: Long): Int = when {
        bps >= 14_000_000 -> 2160
        bps >= 4_800_000 -> 1080
        bps >= 2_300_000 -> 720
        bps >= 1_100_000 -> 480
        bps > 0 -> 360
        else -> 0
    }

    private val AUDIO_CODECS = listOf("mp4a", "ac-3", "ec-3", "opus", "mp3", "flac", "dts", "ac-4", "alac", "vorbis")

    private val ATTR = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

    /** Renditions listed by a master playlist (empty for a media playlist or anything else). */
    fun parseMaster(text: String, baseUrl: String): List<Variant> {
        if (!MediaServer.isM3u(text)) return emptyList()
        val lines = text.lines().map { it.trim() }
        val raw = ArrayList<Triple<String, Int, Long>>() // url, height tier (0 = unknown), bandwidth
        val ease = HashMap<String, Int>()
        val videoOnly = HashSet<String>()
        val averages = HashSet<String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = ATTR.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }
                val bw = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                val res = attrs["RESOLUTION"]?.lowercase()?.split('x')
                val tier = if (res != null && res.size == 2) tierOf(res[0].toIntOrNull() ?: 0, res[1].toIntOrNull() ?: 0) else 0
                var j = i + 1
                while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                if (j < lines.size && lines[j].isNotEmpty()) {
                    // (java.net.URI refuses signed addresses with | { } ^ in them: the rendition then stayed a bare relative
                    // name, and that name replaced the link's address - a link that could not play)
                    val abs = MediaServer.resolve(baseUrl, lines[j])
                    raw += Triple(abs, tier, bw)
                    val codecs = attrs["CODECS"]?.lowercase()
                    ease[abs] = easeOf(codecs)
                    if (attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()?.let { !PlaylistRate.madeUp(it) || it.toString() != attrs["BANDWIDTH"] } == true) averages += abs
                    if (codecs != null && AUDIO_CODECS.none { it in codecs }) videoOnly += abs
                }
                i = j
            }
            i++
        }
        if (raw.isEmpty()) return emptyList()
        val noRes = raw.all { it.second == 0 }
        // a rendition whose address could not be made absolute is useless (and must never become a link's address)
        return raw.filter { it.first.startsWith("http", true) }.map { (u, t, bw) -> Variant(u, if (noRes) tierFromBandwidth(bw) else t, bw, u in videoOnly, ease[u] ?: 2, u in averages) }
    }

    private fun isHlsCandidate(s: StremioStream): Boolean {
        val url = s.url ?: return false
        if (s.externalUrl != null || s.infoHash != null || s.ytId != null) return false
        if (!url.startsWith("http", true)) return false
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return false
        if (ServerState.isOwnUrl(url) || host == "127.0.0.1" || host == "localhost") return false
        return s.info?.linkType.equals("M3U8", true) || url.substringBefore('?').endsWith(".m3u8", true) || isDash(s)
    }

    private fun isDash(s: StremioStream) = s.info?.linkType.equals("DASH", true) || s.url?.substringBefore('?')?.endsWith(".mpd", true) == true

    private val DASH_SET = Regex("<AdaptationSet\\b.*?</AdaptationSet>", RegexOption.DOT_MATCHES_ALL)
    private val DASH_REP = Regex("<Representation\\b[^>]*>")
    private val XML_ATTR = Regex("([A-Za-z:]+)\\s*=\\s*[\"']([^\"']*)[\"']")

    /** The renditions of a DASH manifest: every picture size with the bitrate of picture and best sound together. */
    internal fun parseDash(text: String, url: String): List<Variant> {
        class R(val w: Int, val h: Int, val bw: Long)
        val video = ArrayList<R>(); var sound = 0L
        for (set in DASH_SET.findAll(text)) {
            val setAttrs = XML_ATTR.findAll(set.value.substringBefore('>')).associate { it.groupValues[1] to it.groupValues[2] }
            for (rep in DASH_REP.findAll(set.value)) {
                val a = setAttrs + XML_ATTR.findAll(rep.value).associate { it.groupValues[1] to it.groupValues[2] }
                val bw = a["bandwidth"]?.toLongOrNull() ?: continue
                val kind = (a["contentType"] ?: a["mimeType"]).orEmpty()
                val h = a["height"]?.toIntOrNull() ?: 0
                if (kind.startsWith("audio")) sound = maxOf(sound, bw) else if (h > 0 || kind.startsWith("video")) video += R(a["width"]?.toIntOrNull() ?: 0, h, bw)
            }
        }
        return video.filter { it.h > 0 }.map { Variant(url, tierOf(it.w, it.h), it.bw + sound) }
    }

    /** At most [max] bytes of [input] as text (a master playlist is a few KB). */
    private fun readLimited(input: java.io.InputStream?, max: Int): String {
        if (input == null) return ""
        input.use { ins ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < max) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    private val MEDIA_ATTR = Regex("(?<![A-Z-])(TYPE|NAME|LANGUAGE)=(\"([^\"]*)\"|[^,]*)", RegexOption.IGNORE_CASE)

    /** The languages of a master's audio tracks (#EXT-X-MEDIA TYPE=AUDIO NAME / LANGUAGE), in playlist order (upstream). */
    internal fun audioLanguagesOf(text: String): List<String> =
        text.lineSequence().map { it.trim() }.filter { it.startsWith("#EXT-X-MEDIA", ignoreCase = true) }.mapNotNull { line ->
            val a = MEDIA_ATTR.findAll(line).associate { m -> m.groupValues[1].uppercase() to m.groupValues[3].ifEmpty { m.groupValues[2] }.trim() }
            if (!a["TYPE"].equals("AUDIO", ignoreCase = true)) null else AudioLangs.languageOf(a["NAME"], a["LANGUAGE"])
        }.distinct().toList()

    /** The sound lives in separate playlists (#EXT-X-MEDIA TYPE=AUDIO with a URI, the attributes in any order). */
    internal fun hasAudioGroup(text: String): Boolean = text.lineSequence().map { it.trim() }.any { l ->
        l.startsWith("#EXT-X-MEDIA:", true) && TYPE_AUDIO.containsMatchIn(l) && l.contains("URI=", true)
    }
    private val TYPE_AUDIO = Regex("(?<![A-Z-])TYPE=\"?AUDIO\"?(,|$)", RegexOption.IGNORE_CASE)

    /** The master brings its own subtitles (#EXT-X-MEDIA TYPE=SUBTITLES with a URI): a bare rendition would lose them. */
    internal fun hasSubtitleGroup(text: String): Boolean = text.lineSequence().map { it.trim() }.any { l ->
        l.startsWith("#EXT-X-MEDIA:", true) && TYPE_SUBS.containsMatchIn(l) && l.contains("URI=", true)
    }
    private val TYPE_SUBS = Regex("(?<![A-Z-])TYPE=\"?SUBTITLES\"?(,|$)", RegexOption.IGNORE_CASE)

    /** The highest rendition: tallest picture, then the one more devices can show, then highest bitrate. */
    fun topVariant(variants: List<Variant>): Variant? =
        variants.filter { it.url.isNotBlank() }.maxWithOrNull(compareBy<Variant>({ it.height }, { it.ease }, { it.bandwidth }))

    private fun fetchVariants(s: StremioStream): Probe {
        val url = s.url ?: return Probe(emptyList(), false)
        cache[url]?.let { if (System.currentTimeMillis() - it.at < it.ttl) return it.probe }
        var failed = false
        val probe = try {
            val b = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36")
            val sent = s.behaviorHints?.proxyHeaders?.request.orEmpty()
            sent.forEach { (k, v) -> runCatching { b.header(k, v) } }
            // AniPM's player host wants what its embed page sends (see MediaServer.requestFor)
            if (LinkUrl.host(url)?.let { it == "settlar.io" || it.endsWith(".settlar.io") } == true) {
                if (sent.keys.none { it.equals("origin", true) }) b.header("Origin", "https://embed.settlar.io")
                if (sent.keys.none { it.equals("referer", true) }) b.header("Referer", "https://embed.settlar.io/")
            }
            client.newCall(b.build()).execute().use { r ->
                if (!r.isSuccessful) { failed = true; Probe(emptyList(), false) } else {
                    val text = readLimited(r.body?.byteStream(), 512 * 1024)
                    // kept for the player's first request of this playlist (see MediaServer.rememberPlaylist)
                    val finalUrl = r.request.url.toString()
                    if (MediaServer.isM3u(text)) MediaServer.rememberPlaylist(url, finalUrl, text)
                    if (isDash(s) && "<MPD" in text) Probe(parseDash(text, url), false, dash = true) else {
                        val variants = parseMaster(text, finalUrl)
                        val media = variants.isEmpty() && MediaServer.isM3u(text) && "#EXTINF" in text
                        // the bitrate, where the playlist does not (really) say it: worked out next to the rest of the request
                        val headers = sent.filterKeys { !it.equals("range", true) }
                        if (media) { if (text.length < 512 * 1024) PlaylistRate.start(url, headers, text, finalUrl) else PlaylistRate.start(url, headers) }
                        else topVariant(variants)?.let { v -> if (!v.average && PlaylistRate.madeUp(v.bandwidth)) PlaylistRate.start(v.url, headers) }
                        Probe(variants, hasAudioGroup(text), audioLanguagesOf(text), hasSubtitleGroup(text), guessed = !text.contains("RESOLUTION=", true), media = media)
                    }
                }
            }
        } catch (e: Exception) {
            failed = true
            Probe(emptyList(), false)
        }
        if (cache.size > 3_000) cache.clear()
        cache[url] = Cached(System.currentTimeMillis(), probe, if (failed) FAIL_TTL_MS else TTL_MS)
        return probe
    }

    private fun readNow(s: StremioStream): kotlinx.coroutines.Deferred<Unit> = inFlight.computeIfAbsent(s.url!!) { u ->
        scope.async { try { limit.withPermit { fetchVariants(s) }; Unit } finally { inFlight.remove(u) } }
    }

    private fun known(url: String): Probe? = cache[url]?.takeIf { System.currentTimeMillis() - it.at < it.ttl }?.probe

    /** Starts reading the playlists of links that have just been found, so they are read by the time the list goes out. */
    fun early(streams: List<StremioStream>) {
        for (s in streams) if (isHlsCandidate(s) && known(s.url!!) == null) readNow(s)
    }

    /**
     * Fills in the resolution of HLS streams that have none, and puts the ones right whose name promises another one than their
     * playlist holds. Anything not answered within [budgetMs] stays as it was (and the playlist read is kept for the next request).
     */
    suspend fun enrich(streams: List<StremioStream>, split: Boolean, budgetMs: Long = 3_500L, bestOnly: Boolean = true): List<StremioStream> {
        val todo = streams.filter { isHlsCandidate(it) }
        if (todo.isEmpty()) return streams
        val found = ConcurrentHashMap<StremioStream, Probe>()
        val jobs = todo.filter { known(it.url!!) == null }.map { readNow(it) to (StreamVariables.resolutionOf(it) == null) }
        withTimeoutOrNull(budgetMs) {
            jobs.filter { it.second }.map { it.first }.awaitAll()
            // the ones that do say a resolution are not worth waiting as long for
            withTimeoutOrNull(KNOWN_BUDGET_MS) { jobs.map { it.first }.awaitAll() }
        }
        for (s in todo) known(s.url!!)?.let { found[s] = it }
        // Playlists that were still loading when the budget ran out are used from the cache next time
        if (found.isEmpty()) return streams
        val out = ArrayList<StremioStream>(streams.size + 4)
        val seen = HashSet<String>()
        for (s in streams) {
            if (found[s]?.media == true) { out += s.copy(info = (s.info ?: com.cncverse.stremiobridge.model.StreamInfo()).copy(playlist = s.url)); continue }
            val probe = found[s]?.takeIf { it.variants.isNotEmpty() }
            if (probe == null) { out += s; continue }
            val variants = probe.variants
            // no resolutions in the playlist: what the link says about itself is worth more than a guess from the bitrate
            val said = if (probe.guessed) StreamVariables.resolutionOf(s)?.removeSuffix("p")?.toIntOrNull() else null
            val best = variants.maxOf { it.height }
            if (best <= 0) { out += s; continue }
            if (probe.dash) {
                val top = topVariant(variants)!!
                val i = s.info ?: com.cncverse.stremiobridge.model.StreamInfo()
                out += s.copy(info = i.copy(quality = i.quality?.takeIf { it > 0 } ?: best.takeIf { StreamVariables.resolutionOf(s) == null }, bandwidth = top.bandwidth, bandwidthRough = true))
                continue
            }
            /** What is known of the bitrate of [v], for the link that plays it. */
            fun com.cncverse.stremiobridge.model.StreamInfo.rated(v: Variant?) =
                if (v == null) this else copy(bandwidth = v.bandwidth.takeIf { it > 0 }, bandwidthRough = !v.average, playlist = v.url)
            val info = (s.info ?: com.cncverse.stremiobridge.model.StreamInfo())
                .let { i -> if (probe.languages.isNotEmpty() && i.audioLanguages == null) i.copy(audioLanguages = probe.languages) else i }
            val heights = variants.map { it.height }.distinct()
            if (!split || heights.size < 2) {
                // Play the highest rendition every time, and label it with that resolution. When the sound or the subtitles are
                // playlists of their own the master has to stay: it is handed out with that one resolution only
                val top = if (bestOnly) topVariant(variants) else null
                val quality = said ?: best
                val rated = info.copy(quality = quality).rated(topVariant(variants))
                out += when {
                    top == null || top.url == s.url -> s.copy(info = rated)
                    probe.externalAudio || probe.subtitles || top.videoOnly ->
                        if (heights.size < 2) s.copy(info = rated)
                        else s.copy(url = MediaServer.withPin(s.url!!, best), info = rated.copy(linkType = "M3U8"))
                    else -> s.copy(url = top.url, info = rated.copy(linkType = s.info?.linkType ?: "M3U8"))
                }
                continue
            }
            // One entry per rendition (best bandwidth for each height), best first, and the adaptive original last
            val perHeight = variants.filter { it.height > 0 }.groupBy { it.height }.map { (_, v) -> topVariant(v)!! }
                .sortedByDescending { it.height }
            for (v in perHeight) {
                if (!seen.add(v.url)) continue
                val label = "${v.height}p"
                val base = info.linkName ?: s.title.orEmpty()
                // the master with only this resolution (served by the relay): a bare rendition loses the master's separate
                // audio / subtitle groups and played without sound
                out += s.copy(
                    url = MediaServer.withPin(s.url!!, v.height),
                    name = (s.name ?: "") + " " + label,
                    info = info.copy(quality = v.height, linkType = "M3U8", linkName = (base + " " + label).trim()).rated(v),
                )
            }
            out += s.copy(
                title = "(adaptive) " + s.title.orEmpty(),
                // (a resolution in its name would be taken for the one it plays)
                info = info.copy(quality = null, linkName = ((info.linkName ?: s.title.orEmpty()).replace(NAMED_RES, " ").replace(Regex("\\s+"), " ").trim() + " Auto").trim()),
            )
        }
        return out
    }
}
