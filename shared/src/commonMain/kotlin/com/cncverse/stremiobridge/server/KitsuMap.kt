package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Kitsu <-> IMDb episode mapping, the way Stremio's own Kitsu add-on keeps it (and what CineStream reads): every episode
 * of a Kitsu entry lists the IMDb series it belongs to and its IMDb season and episode
 * (`anime-kitsu.strem.fun/meta/…/kitsu:ID.json` -> `videos[].imdb_id / imdbSeason / imdbEpisode`). The other ids of an
 * entry come from arm.haglund.dev. This is exact per entry, where adding up TMDB season sizes is not (Kitsu splits a
 * show into cours, specials and parts differently from TMDB).
 */
object KitsuMap {
    class Vid(val episode: Int, val imdb: String?, val season: Int?, val imdbEpisode: Int?)

    private const val ADDON = "https://anime-kitsu.strem.fun"
    private const val ARM = "https://arm.haglund.dev/api/v2"
    private const val TTL_MS = 12 * 3_600_000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
    }

    /** kitsu id -> (when, its episodes); an entry the add-on does not know is remembered as an empty list. */
    private val metas = ConcurrentHashMap<String, Pair<Long, List<Vid>>>()
    /** imdb id -> (when, the Kitsu entries of that series). */
    private val byImdb = ConcurrentHashMap<String, Pair<Long, List<String>>>()
    /** "source:id" -> (when, kitsu id or "" when none). */
    private val toKitsu = ConcurrentHashMap<String, Pair<Long, String>>()
    /** kitsu id -> (when, AniList id or 0 when none). */
    private val toAniList = ConcurrentHashMap<String, Pair<Long, Int>>()

    /** The names Kitsu stores for one entry, and its episode count. */
    class Names(val titles: List<String>, val episodeCount: Int?, val subtype: String?, val year: Int? = null)

    /** kitsu id -> (when, its names, or null when Kitsu does not know it). */
    private val names = ConcurrentHashMap<String, Pair<Long, Names?>>()

    /**
     * Every name of Kitsu entry [kitsuId] as Kitsu lists it - English ("Farming Life in Another World Season 2"), romaji
     * ("Isekai Nonbiri Nouka 2"), the canonical and abbreviated titles, Japanese last. Null when Kitsu cannot be reached.
     */
    suspend fun names(kitsuId: String): Names? = withContext(Dispatchers.IO) {
        names[kitsuId]?.takeIf { fresh(it.first) }?.let { return@withContext it.second }
        val el = runCatching {
            client.newCall(okhttp3.Request.Builder().url("https://kitsu.io/api/edge/anime/$kitsuId")
                .header("Accept", "application/vnd.api+json").build()).execute().use { r ->
                if (r.code == 404) JsonObject(emptyMap())
                else if (!r.isSuccessful) null
                else r.body?.string()?.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it) }
            }
        }.getOrNull() ?: return@withContext null
        val a = el.obj()?.get("data").obj()?.get("attributes").obj()
        val result = a?.let {
            val t = it["titles"].obj()
            val abbr = (it["abbreviatedTitles"] as? JsonArray).orEmpty().mapNotNull { x -> (x as? JsonPrimitive)?.contentOrNull?.trim() }
            val all = (listOfNotNull(t?.str("en"), t?.str("en_us"), t?.str("en_jp"), it.str("canonicalTitle")) +
                t?.entries.orEmpty().filter { (k, _) -> k !in setOf("en", "en_us", "en_jp", "ja_jp") }.mapNotNull { (_, v) -> (v as? JsonPrimitive)?.contentOrNull?.trim() } +
                abbr + listOfNotNull(t?.str("ja_jp")))
                .filter { n -> n.isNotBlank() }.distinct()
            if (all.isEmpty()) null else Names(all, it.int("episodeCount"), it.str("subtype"), it.str("startDate")?.take(4)?.toIntOrNull())
        }
        if (names.size > 2_000) names.clear()
        names[kitsuId] = System.currentTimeMillis() to result
        result
    }

    /** Low memory: the episode lists go (fetched again when needed); the small id maps stay. */
    fun trim() { metas.clear(); byImdb.clear() }

    private fun fresh(at: Long) = System.currentTimeMillis() - at < TTL_MS

    private fun fetch(url: String): JsonElement? = runCatching {
        client.newCall(okhttp3.Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.string()?.takeIf { it.isNotBlank() }?.let { json.parseToJsonElement(it) }
        }
    }.getOrNull()

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
    private fun JsonObject.str(k: String): String? =
        (this[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
    private fun JsonObject.int(k: String): Int? = str(k)?.toDoubleOrNull()?.toInt()

    /** Every entry object of an arm.haglund.dev answer (one object, or a list of them). */
    private fun entries(el: JsonElement?): List<JsonObject> = when (el) {
        is JsonArray -> el.mapNotNull { it.obj() }
        is JsonObject -> listOf(el)
        else -> emptyList()
    }

    /** The episodes of Kitsu entry [kitsuId] with their IMDb place; null when the add-on cannot be reached. */
    suspend fun videos(kitsuId: String): List<Vid>? = withContext(Dispatchers.IO) {
        metas[kitsuId]?.takeIf { fresh(it.first) }?.let { return@withContext it.second }
        var reached = false
        var meta: JsonObject? = null
        for (type in listOf("anime", "series", "movie")) {
            val el = fetch("$ADDON/meta/$type/kitsu:$kitsuId.json")
            if (el != null) reached = true
            meta = el.obj()?.get("meta").obj()
            if (meta != null) break
        }
        if (meta == null) {
            if (reached) metas[kitsuId] = System.currentTimeMillis() to emptyList()
            return@withContext if (reached) emptyList() else null
        }
        val top = meta.str("imdb_id")
        val list = (meta["videos"] as? JsonArray).orEmpty().mapNotNull { e ->
            val v = e.obj() ?: return@mapNotNull null
            val ep = v.int("episode") ?: v.str("id")?.substringAfterLast(':')?.toIntOrNull() ?: return@mapNotNull null
            Vid(ep, v.str("imdb_id") ?: top, v.int("imdbSeason"), v.int("imdbEpisode"))
        }
        if (metas.size > 2_000) metas.clear()
        metas[kitsuId] = System.currentTimeMillis() to list
        list
    }

    /** IMDb series, season and episode of episode [episode] of Kitsu entry [kitsuId]; null when the add-on has no mapping. */
    suspend fun toImdb(kitsuId: String, episode: Int): Triple<String, Int, Int>? {
        val v = videos(kitsuId)?.firstOrNull { it.episode == episode } ?: return null
        val imdb = v.imdb?.takeIf { it.startsWith("tt") } ?: return null
        return Triple(imdb, v.season ?: return null, v.imdbEpisode ?: return null)
    }

    /** The Kitsu entries of IMDb series [imdb] (arm.haglund.dev, then ani.zip), at most 12. */
    suspend fun kitsuIdsForImdb(imdb: String): List<String> = withContext(Dispatchers.IO) {
        byImdb[imdb]?.takeIf { fresh(it.first) }?.let { return@withContext it.second }
        val out = LinkedHashSet<String>()
        val answered = java.util.concurrent.atomic.AtomicBoolean()
        fun get(url: String): JsonElement? = fetch(url).also { if (it != null) answered.set(true) }
        entries(get("$ARM/imdb?id=$imdb")).forEach { o -> o.str("kitsu")?.let { out.add(it) } }
        // Any series that is no anime comes here: the two other places are asked at the same time
        if (out.isEmpty()) coroutineScope {
            val zip = async { get("https://api.ani.zip/mappings?imdb_id=$imdb").obj()?.get("mappings").obj()?.str("kitsu_id") }
            entries(get("$ARM/ids?source=imdb&id=$imdb")).forEach { o -> o.str("kitsu")?.let { out.add(it) } }
            zip.await()?.let { if (out.isEmpty()) out.add(it) }
        }
        val list = out.filter { it.all(Char::isDigit) }.take(12)
        // no service answered at all (offline, a blip): that is not "this series has no Kitsu entry", and must not be kept for 12 hours
        if (list.isEmpty() && !answered.get()) return@withContext list
        if (byImdb.size > 2_000) byImdb.clear()
        byImdb[imdb] = System.currentTimeMillis() to list
        list
    }

    /**
     * The Kitsu entry and its own episode number for IMDb [imdb] season [season] episode [episode], or null when the
     * Kitsu add-on maps no episode there. Every candidate entry is read at the same time.
     */
    suspend fun fromImdb(imdb: String, season: Int, episode: Int): Pair<String, Int>? {
        val ids = kitsuIdsForImdb(imdb)
        if (ids.isEmpty()) return null
        val found = coroutineScope { ids.map { kid -> async { kid to videos(kid) } }.awaitAll() }
        for ((kid, vids) in found) {
            val v = vids?.firstOrNull { (it.imdb == null || it.imdb == imdb) && it.season == season && it.imdbEpisode == episode }
            if (v != null) {
                ServerState.debug("Kitsu mapping: $imdb S${season}E$episode -> kitsu:$kid episode ${v.episode}")
                return kid to v.episode
            }
        }
        return null
    }

    /** The Kitsu entry of an AniList / MyAnimeList id. */
    suspend fun kitsuOf(scheme: String, id: String): String? = withContext(Dispatchers.IO) {
        val source = when (scheme) { "mal" -> "myanimelist"; else -> scheme }
        val key = "$source:$id"
        toKitsu[key]?.takeIf { fresh(it.first) }?.let { return@withContext it.second.ifEmpty { null } }
        val el = fetch("$ARM/ids?source=$source&id=$id") ?: return@withContext null
        val k = entries(el).firstNotNullOfOrNull { it.str("kitsu") }.orEmpty()
        if (toKitsu.size > 5_000) toKitsu.clear()
        toKitsu[key] = System.currentTimeMillis() to k
        k.ifEmpty { null }
    }

    /** kitsu id -> (when, MyAnimeList id or 0 when none). */
    private val toMal = ConcurrentHashMap<String, Pair<Long, Int>>()

    /** The MyAnimeList id of Kitsu entry [kitsuId] (arm.haglund.dev). */
    suspend fun malOf(kitsuId: String): Int? = withContext(Dispatchers.IO) {
        toMal[kitsuId]?.takeIf { fresh(it.first) }?.let { return@withContext it.second.takeIf { v -> v > 0 } }
        val el = fetch("$ARM/ids?source=kitsu&id=$kitsuId") ?: return@withContext null
        val m = entries(el).firstNotNullOfOrNull { it.int("myanimelist") } ?: 0
        entries(el).firstNotNullOfOrNull { it.int("anilist") }?.let { a -> toAniList.putIfAbsent(kitsuId, System.currentTimeMillis() to a) }
        if (toMal.size > 5_000) toMal.clear()
        toMal[kitsuId] = System.currentTimeMillis() to m
        m.takeIf { it > 0 }
    }

    /** One page of an anime on a streaming site, as MALSync lists it. */
    class SitePage(val site: String, val url: String, val title: String?)

    /** MAL id -> (when, the pages MALSync knows for it). */
    private val malSync = ConcurrentHashMap<Int, Pair<Long, List<SitePage>>>()

    /**
     * The anime's pages on streaming sites (HiAnime / Zoro, AnimePahe, KickAssAnime, AnimeKai, Gogoanime ...), from MALSync
     * (`api.malsync.moe/mal/anime/<id>` -> `Sites.<site>.<id>.url`) - the way StreamPlay finds an anime on a site without
     * searching. Empty when MALSync knows none or cannot be reached.
     */
    suspend fun sitePages(malId: Int): List<SitePage> = withContext(Dispatchers.IO) {
        malSync[malId]?.takeIf { fresh(it.first) }?.let { return@withContext it.second }
        val root = fetch("https://api.malsync.moe/mal/anime/$malId").obj() ?: return@withContext emptyList()
        val sites = (root["Sites"] ?: root["sites"]).obj()
        val out = ArrayList<SitePage>()
        sites?.forEach { (site, v) ->
            v.obj()?.values?.forEach { e ->
                val o = e.obj() ?: return@forEach
                o.str("url")?.takeIf { it.startsWith("http") }?.let { out += SitePage(site, it, o.str("title")) }
            }
        }
        if (malSync.size > 2_000) malSync.clear()
        malSync[malId] = System.currentTimeMillis() to out
        out
    }

    /** The AniList id of Kitsu entry [kitsuId]. */
    suspend fun aniListOf(kitsuId: String): Int? = withContext(Dispatchers.IO) {
        toAniList[kitsuId]?.takeIf { fresh(it.first) }?.let { return@withContext it.second.takeIf { v -> v > 0 } }
        val el = fetch("$ARM/ids?source=kitsu&id=$kitsuId") ?: return@withContext null
        val a = entries(el).firstNotNullOfOrNull { it.int("anilist") } ?: 0
        if (toAniList.size > 5_000) toAniList.clear()
        toAniList[kitsuId] = System.currentTimeMillis() to a
        a.takeIf { it > 0 }
    }
}
