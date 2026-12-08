package com.cncverse.stremiobridge.server

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*

/**
 * Built-in Eclipse Music addon that serves music from music.1412520.xyz (Fantastic),
 * an Apple Music catalog browser with HLS streaming.
 * Completely separate from any other Eclipse addon in the bridge.
 *
 * API (proxied Apple Music catalog):
 *   Search:      GET /amp/v1/catalog/{cc}/search?term=...&types=songs,albums&l=en-GB&limit=25&platform=web
 *   Song detail:  GET /amp/v1/catalog/{cc}/songs/{id}?extend=extendedAssetUrls&include=albums,artists&l=en-GB
 *   Album detail: GET /amp/v1/catalog/{cc}/albums/{id}?include=songs&l=en-GB
 *
 * Streams come as HLS m3u8 URLs from aod.itunes.apple.com (extendedAssetUrls.enhancedHls).
 *
 * Eclipse protocol:
 *   GET /fantastic/manifest.json        → addon manifest
 *   GET /fantastic/search?q=…           → {tracks, albums}
 *   GET /fantastic/stream/{id}          → {url, format, quality}
 *   GET /fantastic/album/{id}           → {id, title, artist, tracks}
 */
object FantasticAddon {

    // ── Constants ────────────────────────────────────────────────────────────
    private const val BASE_URL = "https://music.1412520.xyz"
    private const val ADDON_ID = "com.cncverse.fantastic"
    private const val VERSION  = "1.0.0"

    @Volatile var storefront: String = "in"
    @Volatile var language: String = "en-GB"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    // ── HTTP client ─────────────────────────────────────────────────────────
    private val client by lazy {
        HttpClient(io.ktor.client.engine.cio.CIO) {
            install(io.ktor.client.plugins.HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 15_000
                socketTimeoutMillis  = 30_000
            }
        }
    }

    // ── Eclipse routes ───────────────────────────────────────────────────────

    fun Routing.fantasticRoutes() {
        // Manifest
        get("/fantastic/manifest.json") {
            call.respondText(manifestJson(), ContentType.Application.Json)
        }
        // Search
        get("/fantastic/search") {
            val q = call.request.queryParameters["q"] ?: ""
            if (q.isBlank()) {
                call.respondText("""{"tracks":[],"albums":[]}""", ContentType.Application.Json)
                return@get
            }
            val result = search(q)
            call.respondText(result, ContentType.Application.Json)
        }
        // Stream
        get("/fantastic/stream/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val result = stream(id)
            call.respondText(result, ContentType.Application.Json)
        }
        // Album detail
        get("/fantastic/album/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val result = album(id)
            call.respondText(result, ContentType.Application.Json)
        }
    }

    // ── Manifest ─────────────────────────────────────────────────────────────

    private fun manifestJson(): String = json.encodeToString(buildJsonObject {
        put("id", ADDON_ID)
        put("name", "Fantastic Music")
        put("version", VERSION)
        put("description", "Lossless music from Apple Music via Fantastic (music.1412520.xyz)")
        put("icon", "$BASE_URL/assets/h/icons/icon-192.808105ee50e25880.png")
        putJsonArray("resources") {
            add("search"); add("stream"); add("album")
        }
        putJsonArray("types") { add("track"); add("album") }
        put("contentType", "audio")
        putJsonArray("settings") {
            addJsonObject {
                put("key", "storefront")
                put("type", "select")
                put("label", "Region / Storefront")
                put("default", "in")
                putJsonArray("options") {
                    for ((code, label) in listOf(
                        "in" to "India", "us" to "United States", "gb" to "United Kingdom",
                        "ca" to "Canada", "au" to "Australia", "de" to "Germany",
                        "fr" to "France", "jp" to "Japan", "kr" to "South Korea",
                        "br" to "Brazil", "mx" to "Mexico", "es" to "Spain",
                        "it" to "Italy", "ru" to "Russia", "se" to "Sweden",
                        "nl" to "Netherlands", "nz" to "New Zealand", "sg" to "Singapore"
                    )) addJsonObject { put("value", code); put("label", "$label ($code)") }
                }
            }
            addJsonObject {
                put("key", "language")
                put("type", "select")
                put("label", "Catalog Language")
                put("default", "en-GB")
                putJsonArray("options") {
                    for ((tag, label) in listOf(
                        "en-GB" to "English (UK)", "en-US" to "English (US)",
                        "hi" to "Hindi", "ja" to "Japanese", "ko" to "Korean",
                        "zh-Hans-CN" to "Chinese (Simplified)", "zh-Hant-TW" to "Chinese (Traditional)",
                        "de-DE" to "German", "fr-FR" to "French", "es-ES" to "Spanish",
                        "pt-BR" to "Portuguese (Brazil)", "it" to "Italian", "ru" to "Russian"
                    )) addJsonObject { put("value", tag); put("label", label) }
                }
            }
        }
    })

    // ── Search ───────────────────────────────────────────────────────────────

    private suspend fun search(query: String): String {
        val cc = storefront
        val lang = language
        return try {
            val resp = client.get("$BASE_URL/amp/v1/catalog/$cc/search") {
                parameter("term", query)
                parameter("l", lang)
                parameter("types", "songs,albums,music-videos,playlists,artists")
                parameter("limit", "25")
                parameter("platform", "web")
                parameter("with", "serverBubbles")
                parameter("omit[resource]", "autos")
                header(HttpHeaders.UserAgent, UA)
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
            }
            val body = resp.bodyAsText()
            val parsed = json.parseToJsonElement(body).jsonObject
            val results = parsed["results"]?.jsonObject ?: return """{"tracks":[],"albums":[]}"""

            // Extract albums from results.album.data[]
            val albums = results["album"]?.jsonObject?.get("data")?.jsonArray?.map { a ->
                val attrs = a.jsonObject["attributes"]?.jsonObject ?: return@map null
                val id = a.jsonObject.str("id")
                buildJsonObject {
                    put("id", "album:$id")
                    put("title", attrs.str("name"))
                    put("artist", attrs.str("artistName"))
                    artworkUrl(attrs)?.let { put("artworkURL", it) }
                }
            }?.filterNotNull() ?: emptyList()

            // Extract tracks from results.song.data[]
            val tracks = results["song"]?.jsonObject?.get("data")?.jsonArray?.map { s ->
                val attrs = s.jsonObject["attributes"]?.jsonObject ?: return@map null
                val id = s.jsonObject.str("id")
                buildJsonObject {
                    put("id", "track:$id")
                    put("title", attrs.str("name"))
                    put("artist", attrs.str("artistName"))
                    attrs["durationInMillis"]?.jsonPrimitive?.longOrNull?.let { put("duration", it) }
                    artworkUrl(attrs)?.let { put("artworkURL", it) }
                    attrs.str("albumName").takeIf { it.isNotEmpty() }?.let { put("album", it) }
                }
            }?.filterNotNull() ?: emptyList()

            json.encodeToString(buildJsonObject {
                putJsonArray("tracks") { tracks.forEach { add(it) } }
                putJsonArray("albums") { albums.forEach { add(it) } }
            })
        } catch (e: Exception) {
            """{"tracks":[],"albums":[],"error":"${e.message?.replace("\"", "'")}"}"""
        }
    }

    // ── Album detail ─────────────────────────────────────────────────────────

    private suspend fun album(rawId: String): String {
        val appleId = rawId.removePrefix("album:")
        val cc = storefront
        val lang = language
        return try {
            val resp = client.get("$BASE_URL/amp/v1/catalog/$cc/albums/$appleId") {
                parameter("include", "songs,artists")
                parameter("l", lang)
                header(HttpHeaders.UserAgent, UA)
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
            }
            val body = resp.bodyAsText()
            val parsed = json.parseToJsonElement(body).jsonObject
            val album = parsed["data"]?.jsonArray?.firstOrNull()?.jsonObject
            val attrs = album?.get("attributes")?.jsonObject

            val title = attrs?.str("name") ?: appleId
            val artist = attrs?.str("artistName") ?: ""

            // Get tracks from relationships.tracks.data[]
            val tracksData = album?.get("relationships")?.jsonObject
                ?.get("tracks")?.jsonObject
                ?.get("data")?.jsonArray

            val tracks = tracksData?.mapIndexed { i, t ->
                val tAttrs = t.jsonObject["attributes"]?.jsonObject ?: return@mapIndexed null
                val tId = t.jsonObject.str("id")
                buildJsonObject {
                    put("id", "track:$tId")
                    put("title", tAttrs.str("name"))
                    put("artist", tAttrs.str("artistName"))
                    tAttrs["durationInMillis"]?.jsonPrimitive?.longOrNull?.let { put("duration", it) }
                    artworkUrl(tAttrs)?.let { put("artworkURL", it) }
                    put("trackNumber", i + 1)
                }
            }?.filterNotNull() ?: emptyList()

            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", title)
                put("artist", artist)
                artworkUrl(attrs)?.let { put("artworkURL", it) }
                putJsonArray("tracks") { tracks.forEach { add(it) } }
            })
        } catch (e: Exception) {
            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", appleId)
                put("error", e.message ?: "Failed to fetch album")
                putJsonArray("tracks") {}
            })
        }
    }

    // ── Stream (fetch song detail with extendedAssetUrls) ────────────────────

    private suspend fun stream(rawId: String): String {
        val appleId = rawId.removePrefix("track:")
        val cc = storefront
        val lang = language
        return try {
            val resp = client.get("$BASE_URL/amp/v1/catalog/$cc/songs/$appleId") {
                parameter("extend", "extendedAssetUrls")
                parameter("include", "albums,artists")
                parameter("l", lang)
                header(HttpHeaders.UserAgent, UA)
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
            }
            val body = resp.bodyAsText()
            val parsed = json.parseToJsonElement(body).jsonObject
            val song = parsed["data"]?.jsonArray?.firstOrNull()?.jsonObject
            val attrs = song?.get("attributes")?.jsonObject
            val extUrls = attrs?.get("extendedAssetUrls")?.jsonObject

            // Try enhancedHls first (lossless HLS), then fall back to preview
            val hlsUrl = extUrls?.get("enhancedHls")?.jsonPrimitive?.contentOrNull
            val previewUrl = attrs?.get("previews")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull

            val streamUrl = hlsUrl ?: previewUrl

            if (streamUrl != null) {
                val isHls = streamUrl.contains(".m3u8")
                json.encodeToString(buildJsonObject {
                    put("url", streamUrl)
                    put("format", if (isHls) "hls" else "aac")
                    put("quality", if (hlsUrl != null) "lossless" else "preview")
                    // Audio traits info
                    attrs?.get("audioTraits")?.jsonArray?.let { traits ->
                        putJsonArray("audioTraits") {
                            traits.forEach { add(it.jsonPrimitive.content) }
                        }
                    }
                })
            } else {
                """{"error":"No stream URL available for this track"}"""
            }
        } catch (e: Exception) {
            """{"error":"${e.message?.replace("\"", "'")}"}"""
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Safari/537.36"

    /** Extract artwork URL from Apple Music attributes, replacing {w}x{h} with 600x600 */
    private fun artworkUrl(attrs: JsonObject?): String? {
        val raw = attrs?.get("artwork")?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            ?: return null
        return raw.replace("{w}", "600").replace("{h}", "600")
    }

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull ?: ""
}
