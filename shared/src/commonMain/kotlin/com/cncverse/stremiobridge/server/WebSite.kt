package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.writeTextAtomic
import com.cncverse.stremiobridge.state.ServerState
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.origin
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The website version of the bridge: a small password-protected page at /home with the TMDB catalog,
 * search, details and a player, so a laptop browser needs neither Stremio nor Nuvio.
 * Streams come from the bridge's own /stream endpoint, the same list the add-on serves.
 */
object WebSite {
    @Serializable
    data class Prefs(val enabled: Boolean = false, val password: String = "")

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Volatile var prefs: Prefs = Prefs()
        private set
    private var file: File? = null

    fun load(cacheDir: String) {
        val f = File(cacheDir, "web_prefs.json")
        file = f
        prefs = runCatching { json.decodeFromString<Prefs>(f.readText()) }.getOrDefault(Prefs())
        runCatching { WebSimkl.load(cacheDir) }
    }

    /** Saves the switch and the password; turning it on needs a password of at least 4 characters. */
    fun update(p: Prefs): String? {
        val pw = p.password.take(100)
        if (p.enabled && pw.trim().length < 4) return "Set a password of at least 4 characters first"
        prefs = Prefs(p.enabled, pw)
        runCatching { file?.writeTextAtomic(json.encodeToString(prefs)) }
            .onFailure { ServerState.warn("Failed to save web_prefs.json: ${it.message}") }
        return null
    }

    private const val COOKIE = "cncweb"

    /** The login cookie's name, shared with the configure page. */
    const val AUTH_COOKIE: String = COOKIE

    /**
     * True when [value] is the cookie this website handed out after a correct password.
     * The configure page uses it too, so the add-on settings can be edited through the
     * tunnel by someone who already logged in here.
     */
    fun isAuthedCookie(value: String?): Boolean {
        val p = prefs
        if (!p.enabled || p.password.length < 4 || value == null) return false
        return MessageDigest.isEqual(value.toByteArray(), token().toByteArray())
    }

    private fun token(): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prefs.password.toByteArray(), "HmacSHA256"))
        return mac.doFinal("cncverse-web-v1".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun ApplicationCall.authed(): Boolean {
        val p = prefs
        if (!p.enabled || p.password.length < 4) return false
        val c = request.cookies[COOKIE] ?: return false
        return MessageDigest.isEqual(c.toByteArray(), token().toByteArray())
    }

    private fun ApplicationCall.isHttps(): Boolean =
        request.headers["X-Forwarded-Proto"]?.contains("https", true) == true || request.origin.scheme == "https"

    // ── Login attempts: 5 wrong passwords lock that address out for a minute ──
    private class Tries(var count: Int = 0, var until: Long = 0L)
    private val tries = ConcurrentHashMap<String, Tries>()

    /**
     * Who is asking, for the limit on wrong passwords. The forwarding headers were trusted from anybody, so a visitor could send
     * a different "X-Forwarded-For" with every guess and never be locked out. Only the address Cloudflare's own tunnel reports
     * (it arrives from this device) is believed now; everybody else is the address they really connect from.
     */
    private fun ApplicationCall.who(): String {
        val remote = request.local.remoteAddress
        val viaTunnel = remote == "127.0.0.1" || remote == "localhost" || remote == "::1" || remote == "0:0:0:0:0:0:0:1"
        return if (viaTunnel) request.headers["CF-Connecting-IP"] ?: remote else remote
    }

    // ── TMDB shaping ──
    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.arr(k: String): JsonArray? = this[k] as? JsonArray
    private fun img(path: String?, size: String): String? = path?.let { "https://image.tmdb.org/t/p/$size$it" }

    private fun item(o: JsonObject, forced: String?): JsonObject? {
        val type = forced ?: o.str("media_type") ?: return null
        if (type != "movie" && type != "tv") return null
        val id = o.str("id") ?: return null
        val title = o.str("title") ?: o.str("name") ?: return null
        val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
        return buildJsonObject {
            put("id", id); put("type", type); put("title", title)
            put("year", date.take(4))
            img(o.str("poster_path"), "w342")?.let { put("poster", it) }
            o.str("vote_average")?.toDoubleOrNull()?.takeIf { it > 0 }?.let { put("rating", Math.round(it * 10) / 10.0) }
        }
    }

    private fun items(r: JsonObject?, forced: String?): JsonArray = buildJsonArray {
        r?.arr("results")?.forEach { e -> (e as? JsonObject)?.let { item(it, forced) }?.let { add(it) } }
    }

    private class Cached(val at: Long, val body: String)
    private var rowsCache: Cached? = null
    private var moreCache: Cached? = null

    /** The first rows of the home page (fast), or with [more] the extra shelves (new releases, genres, anime, Indian cinema) that load afterwards. */
    private suspend fun rows(more: Boolean = false): String {
        val cache = if (more) moreCache else rowsCache
        cache?.let { if (System.currentTimeMillis() - it.at < 10 * 60_000) return it.body }
        val defs = if (more) listOf(
            Triple("In cinemas now", "movie/now_playing", "movie"),
            Triple("Coming soon", "movie/upcoming", "movie"),
            Triple("On the air this week", "tv/on_the_air", "tv"),
            Triple("Anime", "discover/tv?with_genres=16&with_original_language=ja&sort_by=popularity.desc", "tv"),
            Triple("Hindi cinema", "discover/movie?with_original_language=hi&sort_by=popularity.desc&vote_count.gte=50", "movie"),
            Triple("Action", "discover/movie?with_genres=28&sort_by=popularity.desc&vote_count.gte=200", "movie"),
            Triple("Comedy", "discover/movie?with_genres=35&sort_by=popularity.desc&vote_count.gte=200", "movie"),
            Triple("Science fiction", "discover/movie?with_genres=878&sort_by=popularity.desc&vote_count.gte=200", "movie"),
            Triple("Thrillers", "discover/movie?with_genres=53&sort_by=popularity.desc&vote_count.gte=200", "movie"),
            Triple("Horror", "discover/movie?with_genres=27&sort_by=popularity.desc&vote_count.gte=200", "movie"),
            Triple("Animation", "discover/movie?with_genres=16&sort_by=popularity.desc&vote_count.gte=200", "movie"),
            Triple("Crime series", "discover/tv?with_genres=80&sort_by=popularity.desc&vote_count.gte=100", "tv"),
            Triple("Documentaries", "discover/movie?with_genres=99&sort_by=popularity.desc&vote_count.gte=50", "movie"),
        ) else listOf(
            Triple("Trending movies", "trending/movie/week", "movie"),
            Triple("Trending series", "trending/tv/week", "tv"),
            Triple("Popular movies", "movie/popular", "movie"),
            Triple("Popular series", "tv/popular", "tv"),
            Triple("Top rated movies", "movie/top_rated", "movie"),
            Triple("Top rated series", "tv/top_rated", "tv"),
        )
        val got = coroutineScope { defs.map { d -> async { StremioServer.tmdb(d.second) } }.awaitAll() }
        val body = buildJsonArray {
            defs.forEachIndexed { i, d ->
                val list = items(got[i], d.third)
                if (list.isNotEmpty()) add(buildJsonObject { put("title", d.first); put("items", list) })
            }
        }.toString()
        if (body != "[]") { if (more) moreCache = Cached(System.currentTimeMillis(), body) else rowsCache = Cached(System.currentTimeMillis(), body) }
        return body
    }

    private val SORTS = setOf("popular", "new", "rating")
    private var genresCache: Cached? = null

    private suspend fun genres(): String {
        genresCache?.let { if (System.currentTimeMillis() - it.at < 24 * 3600_000L) return it.body }
        val m = StremioServer.tmdb("genre/movie/list")
        val t = StremioServer.tmdb("genre/tv/list")
        fun list(o: JsonObject?) = buildJsonArray {
            o?.arr("genres")?.forEach { e ->
                val g = e as? JsonObject ?: return@forEach
                val id = g.str("id") ?: return@forEach
                val name = g.str("name") ?: return@forEach
                add(buildJsonObject { put("id", id); put("name", name) })
            }
        }
        val body = buildJsonObject { put("movie", list(m)); put("tv", list(t)) }.toString()
        if (m != null && t != null) genresCache = Cached(System.currentTimeMillis(), body)
        return body
    }

    private suspend fun ApplicationCall.json(body: String) {
        // private library answers must not sit in a browser or proxy cache
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(body, ContentType.Application.Json)
    }

    private suspend fun ApplicationCall.guard(): Boolean {
        if (authed()) return true
        respond(HttpStatusCode.Unauthorized)
        return false
    }

    private val DIGITS = Regex("[0-9]{1,10}")
    private val CNC_ID = Regex("cnc:[A-Za-z0-9+/=_%.:-]{1,2000}")
    private val ID_OK = Regex("tmdb:[0-9]{1,10}(:[0-9]{1,4}:[0-9]{1,4})?")
    private const val TV_PAGE = 120
    private val LEADING_SYMBOLS = Regex("^[^\\p{L}\\p{N}]+")

    /** The A-Z group of a channel name (leading symbols and emoji ignored); "#" for digits and other scripts. */
    private fun letterOf(name: String): String {
        val c = name.replace(LEADING_SYMBOLS, "").firstOrNull()?.uppercaseChar()
        return if (c != null && c in 'A'..'Z') c.toString() else "#"
    }

    /** One channel for the page: the same name from several sources is one entry that holds every source's id. */
    private class ChannelGroup(val name: String, val key: String, val letter: String, val poster: String?, val ids: List<String>)

    private var groupedFrom: List<com.cncverse.stremiobridge.model.StremioMeta>? = null
    private var grouped: List<ChannelGroup> = emptyList()

    private suspend fun channelGroups(): List<ChannelGroup> {
        val all = StremioServer.liveChannels()
        if (all === groupedFrom) return grouped
        val by = LinkedHashMap<String, MutableList<com.cncverse.stremiobridge.model.StremioMeta>>()
        for (m in all) {
            // the same rules as the add-on's combined TV catalog ("Star Plus HD" and "IN: STAR PLUS" are one)
            val key = TvNames.parse(m.name).key
            if (key.isNotEmpty()) by.getOrPut(key) { mutableListOf() }.add(m)
        }
        grouped = by.map { (key, ms) ->
            val name = if (ms.size == 1) ms.first().name.trim() else TvNames.shown(ms.map { it.name }).ifEmpty { ms.first().name.trim() }
            ChannelGroup(
                name, key, letterOf(name),
                ms.firstNotNullOfOrNull { m -> (m.poster ?: m.logo)?.takeIf { it.startsWith("http") } },
                ms.sortedByDescending { TvNames.sharpness(it.name) }.map { it.id }.distinct().take(8),
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.replace(LEADING_SYMBOLS, "").ifEmpty { it.name } })
        groupedFrom = all
        return grouped
    }

    fun Route.webRoutes() {
        get("/home") {
            if (!prefs.enabled) return@get call.respond(HttpStatusCode.NotFound)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondText(WebPage.HTML, ContentType.Text.Html)
        }
        get("/home/") { call.respondRedirect("/home") }
        with(WebSimkl) { simklRoutes { guard() } }

        post("/web/login") {
            if (!prefs.enabled) return@post call.respond(HttpStatusCode.NotFound)
            val who = call.who()
            // one entry per address that ever got the password wrong, for ever: bounded now
            if (tries.size > 2_000) tries.entries.removeIf { System.currentTimeMillis() >= it.value.until }
            if (tries.size > 10_000) tries.clear()
            val t = tries.getOrPut(who) { Tries() }
            // The guess is counted BEFORE the password is looked at. It used to be counted after the 800 ms pause, so any number of
            // guesses sent at the same moment all passed the check together: the limit of 5 a minute did not hold.
            val allowed = synchronized(t) {
                val now = System.currentTimeMillis()
                when {
                    now < t.until -> false
                    ++t.count > 5 -> { t.count = 0; t.until = now + 60_000; false }
                    else -> true
                }
            }
            if (!allowed) return@post call.respond(HttpStatusCode.TooManyRequests)
            val pw = with(WebConfigure) { call.form() }["password"].orEmpty()
            val ok = prefs.password.length >= 4 &&
                MessageDigest.isEqual(pw.toByteArray(), prefs.password.toByteArray())
            if (!ok) {
                delay(800)
                return@post call.respond(HttpStatusCode.Unauthorized)
            }
            tries.remove(who)
            call.response.cookies.append(
                Cookie(
                    COOKIE, token(), maxAge = 30 * 24 * 3600, path = "/", httpOnly = true,
                    secure = call.isHttps(), extensions = mapOf("SameSite" to "Lax"),
                )
            )
            call.respond(HttpStatusCode.OK)
        }
        post("/web/logout") {
            call.response.cookies.append(Cookie(COOKIE, "", maxAge = 0, path = "/", httpOnly = true))
            call.respond(HttpStatusCode.OK)
        }

        get("/web/api/session") {
            if (!prefs.enabled) return@get call.respond(HttpStatusCode.NotFound)
            call.json("""{"ok":${call.authed()}}""")
        }
        get("/web/api/config") {
            if (!call.guard()) return@get
            call.json(buildJsonObject { put("bases", buildJsonArray { StremioServer.webBases().forEach { add(it) } }) }.toString())
        }
        get("/web/api/rows") {
            if (!call.guard()) return@get
            call.json(rows(call.request.queryParameters["more"] == "1"))
        }
        get("/web/api/search") {
            if (!call.guard()) return@get
            val q = call.request.queryParameters["q"]?.trim().orEmpty().take(100)
            if (q.isEmpty()) return@get call.json("[]")
            val r = StremioServer.tmdb("search/multi?include_adult=false&query=" + java.net.URLEncoder.encode(q, "UTF-8"))
            call.json(items(r, null).toString())
        }
        get("/web/api/tv") {
            if (!call.guard()) return@get
            val q = call.request.queryParameters["q"]?.trim().orEmpty().take(100).lowercase()
            val letter = call.request.queryParameters["l"]?.trim().orEmpty().take(1).uppercase()
            val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val found = channelGroups().filter { c ->
                (q.isEmpty() || TvNames.found(q, c.name)) && (letter.isEmpty() || c.letter == letter)
            }
            call.json(buildJsonObject {
                put("total", found.size)
                put("items", buildJsonArray {
                    found.drop(offset).take(TV_PAGE).forEach { c ->
                        add(buildJsonObject {
                            put("name", c.name)
                            c.poster?.let { put("poster", it) }
                            put("ids", buildJsonArray { c.ids.forEach { add(it) } })
                        })
                    }
                })
            }.toString())
        }
        // Live results of a title: start=1 begins the search, later calls return the links found so far (and how far the search is)
        // Browse: TMDB's genre lists, and "discover" with genre / year / sort
        get("/web/api/genres") {
            if (!call.guard()) return@get
            call.json(genres())
        }
        get("/web/api/discover") {
            if (!call.guard()) return@get
            val q = call.request.queryParameters
            val type = q["type"]
            val genre = q["genre"].orEmpty()
            val year = q["year"].orEmpty()
            val sort = q["sort"].orEmpty()
            val page = q["page"]?.toIntOrNull()?.coerceIn(1, 20) ?: 1
            if ((type != "movie" && type != "tv") || (genre.isNotEmpty() && !DIGITS.matches(genre)) ||
                (year.isNotEmpty() && !Regex("[0-9]{4}").matches(year)) || (sort.isNotEmpty() && sort !in SORTS)) {
                return@get call.respond(HttpStatusCode.BadRequest)
            }
            val sortBy = when (sort) {
                "new" -> if (type == "movie") "primary_release_date.desc" else "first_air_date.desc"
                "rating" -> "vote_average.desc"
                else -> "popularity.desc"
            }
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val path = buildString {
                append("discover/$type?include_adult=false&sort_by=$sortBy&page=$page")
                if (genre.isNotEmpty()) append("&with_genres=$genre")
                if (year.isNotEmpty()) append(if (type == "movie") "&primary_release_year=$year" else "&first_air_date_year=$year")
                if (sort == "rating") append("&vote_count.gte=300")
                if (sort == "new") append("&vote_count.gte=5" + if (type == "movie") "&primary_release_date.lte=$today" else "&first_air_date.lte=$today")
            }
            val r = StremioServer.tmdb(path) ?: return@get call.respond(HttpStatusCode.BadGateway)
            call.json(buildJsonObject {
                put("items", items(r, type))
                put("pages", r.str("total_pages")?.toIntOrNull()?.coerceAtMost(20) ?: 1)
            }.toString())
        }
        get("/web/api/streams") {
            if (!call.guard()) return@get
            val type = call.request.queryParameters["type"]
            val id = call.request.queryParameters["id"].orEmpty()
            if ((type != "movie" && type != "series") || !ID_OK.matches(id)) return@get call.respond(HttpStatusCode.BadRequest)
            call.json(StremioServer.webStreamsJson(type, id, call.request.queryParameters["start"] == "1"))
        }
        // Search mode "all extensions": the list of extensions, one extension's results, one title, one movie / episode's links
        get("/web/api/xexts") {
            if (!call.guard()) return@get
            call.json(StremioServer.webExtListJson())
        }
        get("/web/api/xsearch") {
            if (!call.guard()) return@get
            val q = call.request.queryParameters["q"]?.trim().orEmpty().take(100)
            val ext = call.request.queryParameters["ext"].orEmpty().take(200)
            if (q.isEmpty() || ext.isEmpty()) return@get call.json("[]")
            call.json(StremioServer.webExtSearchJson(ext, q))
        }
        get("/web/api/xtitle") {
            if (!call.guard()) return@get
            val ext = call.request.queryParameters["ext"].orEmpty().take(200)
            val url = call.request.queryParameters["url"].orEmpty().take(4000)
            if (ext.isEmpty() || url.isEmpty()) return@get call.respond(HttpStatusCode.BadRequest)
            val r = StremioServer.webExtTitleJson(ext, url) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.json(r)
        }
        get("/web/api/xlinks") {
            if (!call.guard()) return@get
            val ext = call.request.queryParameters["ext"].orEmpty().take(200)
            val data = call.request.queryParameters["data"].orEmpty().take(8000)
            if (ext.isEmpty() || data.isEmpty()) return@get call.respond(HttpStatusCode.BadRequest)
            call.json(StremioServer.webExtLinksJson(ext, data))
        }
        // "Short dramas" and "Music" pages: one catalog each
        get("/web/api/shelf") {
            if (!call.guard()) return@get
            val qp = call.request.queryParameters
            val skip = qp["skip"]?.toIntOrNull()?.coerceIn(0, 100_000) ?: 0
            val genre = qp["genre"]?.take(200)
            val q = qp["q"]?.trim()?.take(100)
            when (qp["kind"]) {
                "drama" -> call.json(StremioServer.webDramaJson(skip, genre, q))
                "music" -> call.json(StremioServer.webMusicJson(skip, genre, q))
                else -> call.respond(HttpStatusCode.BadRequest)
            }
        }
        // One source of a live channel: its links only, no slow checks
        get("/web/api/tvstreams") {
            if (!call.guard()) return@get
            val id = call.request.queryParameters["id"].orEmpty()
            if (!CNC_ID.matches(id)) return@get call.respond(HttpStatusCode.BadRequest)
            call.json(StremioServer.webTvStreamsJson(id))
        }
        get("/web/api/title") {
            if (!call.guard()) return@get
            val type = call.request.queryParameters["type"]
            val id = call.request.queryParameters["id"].orEmpty()
            if ((type != "movie" && type != "tv") || !DIGITS.matches(id)) return@get call.respond(HttpStatusCode.BadRequest)
            val o = StremioServer.tmdb("$type/$id?append_to_response=videos,credits,recommendations") ?: return@get call.respond(HttpStatusCode.BadGateway)
            val date = o.str("release_date") ?: o.str("first_air_date") ?: ""
            val runtime = o.str("runtime")?.toIntOrNull()
                ?: (o.arr("episode_run_time")?.firstOrNull() as? JsonPrimitive)?.intOrNull
            call.json(buildJsonObject {
                put("id", id); put("type", type)
                put("title", o.str("title") ?: o.str("name") ?: "")
                put("year", date.take(4))
                put("overview", o.str("overview") ?: "")
                img(o.str("backdrop_path"), "w1280")?.let { put("backdrop", it) }
                img(o.str("poster_path"), "w342")?.let { put("poster", it) }
                o.str("vote_average")?.toDoubleOrNull()?.takeIf { it > 0 }?.let { put("rating", Math.round(it * 10) / 10.0) }
                runtime?.takeIf { it > 0 }?.let { put("runtime", it) }
                put("genres", buildJsonArray { o.arr("genres")?.forEach { g -> (g as? JsonObject)?.str("name")?.let { add(it) } } })
                o.str("tagline")?.takeIf { it.isNotBlank() }?.let { put("tagline", it) }
                // the official trailer (a YouTube key), the main cast and what to watch next
                val vids = (o["videos"] as? JsonObject)?.arr("results")?.mapNotNull { it as? JsonObject }.orEmpty()
                    .filter { it.str("site") == "YouTube" && it.str("key")?.matches(Regex("[A-Za-z0-9_-]{6,20}")) == true }
                (vids.firstOrNull { it.str("type") == "Trailer" && it.str("official") == "true" } ?: vids.firstOrNull { it.str("type") == "Trailer" } ?: vids.firstOrNull())
                    ?.str("key")?.let { put("trailer", it) }
                put("cast", buildJsonArray {
                    ((o["credits"] as? JsonObject)?.arr("cast"))?.take(14)?.forEach { c ->
                        val co = c as? JsonObject ?: return@forEach
                        val nm = co.str("name") ?: return@forEach
                        add(buildJsonObject { put("name", nm); co.str("character")?.takeIf { it.isNotBlank() }?.let { put("as", it) }; img(co.str("profile_path"), "w185")?.let { put("photo", it) } })
                    }
                })
                put("similar", items(o["recommendations"] as? JsonObject, type))
                if (type == "tv") put("seasons", buildJsonArray {
                    o.arr("seasons")?.forEach { s ->
                        val so = s as? JsonObject ?: return@forEach
                        val n = so.str("season_number")?.toIntOrNull() ?: return@forEach
                        if (n > 0) add(buildJsonObject {
                            put("n", n); put("name", so.str("name") ?: "Season $n")
                            put("episodes", so.str("episode_count")?.toIntOrNull() ?: 0)
                        })
                    }
                })
            }.toString())
        }
        get("/web/api/season") {
            if (!call.guard()) return@get
            val id = call.request.queryParameters["id"].orEmpty()
            val n = call.request.queryParameters["n"]?.toIntOrNull()
            if (!DIGITS.matches(id) || n == null || n < 0 || n > 999) return@get call.respond(HttpStatusCode.BadRequest)
            val o = StremioServer.tmdb("tv/$id/season/$n") ?: return@get call.respond(HttpStatusCode.BadGateway)
            call.json(buildJsonArray {
                o.arr("episodes")?.forEach { e ->
                    val eo = e as? JsonObject ?: return@forEach
                    val num = eo.str("episode_number")?.toIntOrNull() ?: return@forEach
                    add(buildJsonObject {
                        put("e", num); put("name", eo.str("name") ?: "Episode $num")
                        put("overview", eo.str("overview") ?: "")
                        put("date", eo.str("air_date") ?: "")
                        img(eo.str("still_path"), "w300")?.let { put("still", it) }
                    })
                }
            }.toString())
        }
    }
}
