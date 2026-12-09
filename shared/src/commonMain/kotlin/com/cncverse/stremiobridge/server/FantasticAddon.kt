package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.ServerState
import com.cncverse.stremiobridge.state.ServerState.info
import com.cncverse.stremiobridge.state.ServerState.warn
import com.cncverse.stremiobridge.state.ServerState.error
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.*
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.File

/**
 * Built-in Eclipse Music addon that serves decrypted lossless music from Apple Music
 * via Fantastic (music.1412520.xyz).
 *
 * Architecture:
 *   - Search & album detail: proxied through the Fantastic server's amp-api endpoints
 *   - Streaming: a Node.js sidecar (decrypt-server.mjs) handles the full DRM decrypt
 *     pipeline — fetches encrypted HLS segments from Apple CDN, decrypts them with
 *     hook.wasm (FairPlay) or media.wasm (Widevine), and remuxes to plain M4A via ffmpeg.
 *   - The Kotlin addon manages the Node.js process lifecycle and proxies decrypted audio.
 *
 * Eclipse protocol:
 *   GET /fantastic/manifest.json        → addon manifest
 *   GET /fantastic/search?q=…           → {tracks, albums}
 *   GET /fantastic/stream/{id}          → {url, format, quality}  (url points to /fantastic/audio/{id}.m4a)
 *   GET /fantastic/album/{id}           → {id, title, artist, tracks}
 *   GET /fantastic/audio/{id}.m4a       → decrypted audio stream (proxied from Node.js decrypt server)
 */
object FantasticAddon {

    // ── Constants ────────────────────────────────────────────────────────────
    private const val BASE_URL = "https://music.1412520.xyz"
    private const val ADDON_ID = "com.cncverse.fantastic"
    private const val VERSION  = "1.1.0"
    private const val DECRYPT_PORT = 17395

    @Volatile var storefront: String = "in"
    @Volatile var language: String = "en-GB"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    // ── HTTP client ─────────────────────────────────────────────────────────
    private val client by lazy {
        HttpClient(io.ktor.client.engine.cio.CIO) {
            install(io.ktor.client.plugins.HttpTimeout) {
                requestTimeoutMillis = 120_000  // decryption can take a while
                connectTimeoutMillis = 15_000
                socketTimeoutMillis  = 120_000
            }
        }
    }

    // ── Robust HTTP reads ────────────────────────────────────────────────────

    /**
     * Reads a response body as text while streaming it, bypassing Ktor's strict
     * Content-Length validation.
     *
     * The upstream sits behind Cloudflare, which sometimes reports a Content-Length that
     * doesn't match the bytes actually delivered (seen in logs as
     * "Content-Length mismatch: expected 150539 bytes, but received 65018 bytes"). That
     * makes `bodyAsText()` throw and kills the whole search. Draining the channel
     * ourselves tolerates a short read and returns whatever arrived.
     */
    private suspend fun getText(
        url: String,
        block: HttpRequestBuilder.() -> Unit,
    ): Pair<HttpStatusCode, String> =
        client.prepareGet(url, block).execute { resp ->
            val channel = resp.bodyAsChannel()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (!channel.isClosedForRead) {
                val read = channel.readAvailable(buf)
                if (read > 0) out.write(buf, 0, read)
            }
            resp.status to out.toByteArray().toString(Charsets.UTF_8)
        }

    /** Retries [block] on transient upstream failures, backing off between attempts. */
    private suspend fun <T> withRetry(label: String, attempts: Int = 3, block: suspend () -> T): T {
        var last: Throwable? = null
        for (i in 0 until attempts) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e  // never swallow cancellation
            } catch (e: Throwable) {
                last = e
                warn("[Fantastic] $label attempt ${i + 1}/$attempts failed: ${e.message}")
                if (i < attempts - 1) delay(300L * (i + 1))
            }
        }
        throw last ?: IllegalStateException("$label failed")
    }

    // ── Node.js decrypt server lifecycle ─────────────────────────────────────

    @Volatile private var decryptHandle: NodeHandle? = null
    @Volatile private var decryptDir: File? = null
    @Volatile private var decryptReady = false
    private val decryptLock = Any()

    /**
     * Extracts decrypt-server.mjs + WASM files from resources to a temp directory,
     * then starts the Node.js decrypt server via NodeRunner (embedded on Android,
     * system node on desktop).
     */
    private fun ensureDecryptServer() {
        if (decryptReady && decryptHandle?.isAlive == true) return
        synchronized(decryptLock) {
            if (decryptReady && decryptHandle?.isAlive == true) return
            info("[Fantastic] decrypt server not running, starting…")

            if (!NodeRunner.isAvailable()) {
                error("[Fantastic] Node.js runtime is not available")
                throw IllegalStateException("Node.js runtime is not available. On Android it should be bundled; on desktop make sure Node.js is installed.")
            }

            // Extract resources to temp dir
            val dir = decryptDir ?: run {
                val d = File(System.getProperty("java.io.tmpdir"), "fantastic-decrypt")
                d.mkdirs()
                d
            }
            decryptDir = dir

            val resources = listOf("decrypt-server.mjs", "hook.wasm", "media.wasm")
            for (name in resources) {
                val target = File(dir, name)
                // Always overwrite to ensure latest version
                val stream = FantasticAddon::class.java.getResourceAsStream("/fantastic/$name")
                if (stream == null) {
                    error("[Fantastic] Missing resource: fantastic/$name")
                    throw IllegalStateException("Missing resource: fantastic/$name")
                }
                stream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                info("[Fantastic] extracted $name (${target.length()} bytes) to ${dir.absolutePath}")
            }

            // Create cache subdirectory
            val cacheDir = File(dir, "cache")
            cacheDir.mkdirs()

            // Stop old handle if any
            decryptHandle?.stop()

            // Provide ffmpeg path for the Node.js script (Android: bundled via ffmpeg-kit, Desktop: system)
            val ffmpegPath = FfmpegRunner.ffmpegPath()

            // Start Node.js decrypt server via NodeRunner
            val scriptFile = File(dir, "decrypt-server.mjs")
            val args = mutableListOf(
                "--port", DECRYPT_PORT.toString(),
                "--server", BASE_URL,
                "--cache", cacheDir.absolutePath,
                "--max-cache", "50"
            )
            if (ffmpegPath != null) {
                args += listOf("--ffmpeg", ffmpegPath)
            }

            info("[Fantastic] starting node via NodeRunner: ${scriptFile.absolutePath} ${args.joinToString(" ")}")

            val handle = try {
                NodeRunner.start(scriptFile, args, dir) { line ->
                    println("[Fantastic] $line")
                    if (line.contains("listening on")) {
                        decryptReady = true
                    }
                }
            } catch (e: Exception) {
                error("[Fantastic] failed to start node: ${e.message}")
                throw IllegalStateException("Failed to start Node.js: ${e.message}", e)
            }
            decryptHandle = handle
            info("[Fantastic] node process started via NodeRunner")

            // Wait for server to become ready
            val startTime = System.currentTimeMillis()
            val timeout = 30_000L  // 30 seconds to load WASM and start

            while (!decryptReady && System.currentTimeMillis() - startTime < timeout) {
                if (!handle.isAlive) {
                    error("[Fantastic] decrypt server process died")
                    throw IllegalStateException("Decrypt server exited unexpectedly")
                }
                Thread.sleep(200)
            }
            if (!decryptReady) {
                error("[Fantastic] decrypt server timed out after ${timeout / 1000}s")
                handle.stop()
                throw IllegalStateException("Decrypt server failed to start within ${timeout / 1000}s")
            }

            info("[Fantastic] decrypt server ready on port $DECRYPT_PORT")
            Thread.sleep(500)  // give the HTTP server a moment
        }
    }

    /** Stops the decrypt server on shutdown. Called from bridge lifecycle. */
    fun shutdown() {
        decryptHandle?.stop()
        decryptHandle = null
        decryptReady = false
    }

    // ── Eclipse routes ───────────────────────────────────────────────────────

    fun Routing.fantasticRoutes() {
        // Manifest
        get("/fantastic/manifest.json") {
            val base = ServerState.publicBaseUrl.ifBlank {
                "http://127.0.0.1:${ServerState.serverPort}"
            }
            info("[Fantastic] manifest.json requested (base=$base)")
            call.respondText(manifestJson(base), ContentType.Application.Json)
        }
        // Search
        get("/fantastic/search") {
            val q = call.request.queryParameters["q"] ?: ""
            if (q.isBlank()) {
                info("[Fantastic] search called with empty query")
                call.respondText("""{"tracks":[],"albums":[]}""", ContentType.Application.Json)
                return@get
            }
            info("[Fantastic] search q='$q' storefront=$storefront lang=$language")
            // Eclipse repeats the same search several times per user action — serve repeats
            // from cache so the upstream only sees one request.
            val result = SearchCache.get("fantastic:$storefront:$language:$q") { search(q) }
            info("[Fantastic] search result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Stream metadata — returns URL pointing to the audio endpoint
        get("/fantastic/stream/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            info("[Fantastic] stream id=$id")
            val result = stream(id, call)
            info("[Fantastic] stream result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Album detail
        get("/fantastic/album/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            info("[Fantastic] album id=$id")
            val result = album(id)
            info("[Fantastic] album result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Audio serving — proxies decrypted M4A from the Node.js decrypt server
        get("/fantastic/audio/{id}.m4a") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val appleId = id.removePrefix("track:")
            info("[Fantastic] audio request id=$id appleId=$appleId")
            serveAudio(call, appleId)
        }
    }

    // ── Manifest ─────────────────────────────────────────────────────────────

    private fun manifestJson(baseUrl: String): String = json.encodeToString(buildJsonObject {
        put("id", ADDON_ID)
        put("name", "Fantastic Music")
        put("version", VERSION)
        put("description", "Lossless music from Apple Music via Fantastic (music.1412520.xyz)")
        put("icon", "$BASE_URL/assets/h/icons/icon-192.808105ee50e25880.png")
        put("manifestUrl", "$baseUrl/fantastic/manifest.json")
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
            addJsonObject {
                put("key", "quality")
                put("type", "select")
                put("label", "Audio Quality")
                put("default", "best")
                putJsonArray("options") {
                    addJsonObject { put("value", "best"); put("label", "Best (ALAC Lossless)") }
                    addJsonObject { put("value", "aac"); put("label", "AAC 256kbps") }
                }
            }
        }
    })

    // ── Search ───────────────────────────────────────────────────────────────

    private suspend fun search(query: String): String {
        val cc = storefront
        val lang = language
        return try {
            info("[Fantastic] search: GET $BASE_URL/amp/v1/catalog/$cc/search?term=$query&l=$lang")
            val (status, body) = withRetry("search") {
                getText("$BASE_URL/amp/v1/catalog/$cc/search") {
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
            }
            info("[Fantastic] search response status=$status body=${body.take(300)}")
            val parsed = json.parseToJsonElement(body).jsonObject
            val results = parsed["results"]?.jsonObject
            if (results == null) {
                warn("[Fantastic] search: no 'results' key in response. Keys: ${parsed.keys}")
                return """{"tracks":[],"albums":[]}"""
            }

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

            info("[Fantastic] search: found ${tracks.size} tracks, ${albums.size} albums")
            json.encodeToString(buildJsonObject {
                putJsonArray("tracks") { tracks.forEach { add(it) } }
                putJsonArray("albums") { albums.forEach { add(it) } }
            })
        } catch (e: Exception) {
            error("[Fantastic] search failed: ${e.stackTraceToString().take(500)}")
            """{"tracks":[],"albums":[],"error":"${e.message?.replace("\"", "'")}"}"""
        }
    }

    // ── Album detail ─────────────────────────────────────────────────────────

    private suspend fun album(rawId: String): String {
        val appleId = rawId.removePrefix("album:")
        val cc = storefront
        val lang = language
        return try {
            info("[Fantastic] album: GET $BASE_URL/amp/v1/catalog/$cc/albums/$appleId")
            val resp = client.get("$BASE_URL/amp/v1/catalog/$cc/albums/$appleId") {
                parameter("include", "songs,artists")
                parameter("l", lang)
                header(HttpHeaders.UserAgent, UA)
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
            }
            val body = resp.bodyAsText()
            info("[Fantastic] album response status=${resp.status} body=${body.take(300)}")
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
            error("[Fantastic] album failed for $rawId: ${e.stackTraceToString().take(500)}")
            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", appleId)
                put("error", e.message ?: "Failed to fetch album")
                putJsonArray("tracks") {}
            })
        }
    }

    // ── Stream (returns URL to the decrypted audio endpoint) ─────────────────

    private suspend fun stream(rawId: String, call: ApplicationCall): String {
        val appleId = rawId.removePrefix("track:")

        // Build the audio URL using the bridge's own base URL so Eclipse can reach it
        val baseUrl = ServerState.publicBaseUrl.ifBlank {
            val host = call.request.local.serverHost
            val port = call.request.local.serverPort
            "http://$host:$port"
        }
        val audioUrl = "$baseUrl/fantastic/audio/track:$appleId.m4a"
        info("[Fantastic] stream: audioUrl=$audioUrl")

        // Also fetch song metadata from the catalog for display
        val cc = storefront
        val lang = language
        return try {
            info("[Fantastic] stream: fetching metadata GET $BASE_URL/amp/v1/catalog/$cc/songs/$appleId")
            val resp = client.get("$BASE_URL/amp/v1/catalog/$cc/songs/$appleId") {
                parameter("include", "albums,artists")
                parameter("l", lang)
                header(HttpHeaders.UserAgent, UA)
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
            }
            val body = resp.bodyAsText()
            info("[Fantastic] stream metadata response status=${resp.status} body=${body.take(300)}")
            val parsed = json.parseToJsonElement(body).jsonObject
            val song = parsed["data"]?.jsonArray?.firstOrNull()?.jsonObject
            val attrs = song?.get("attributes")?.jsonObject

            json.encodeToString(buildJsonObject {
                put("url", audioUrl)
                put("format", "m4a")
                put("quality", "lossless")
                put("mimeType", "audio/mp4")
                // Include metadata for the player
                attrs?.str("name")?.takeIf { it.isNotEmpty() }?.let { put("title", it) }
                attrs?.str("artistName")?.takeIf { it.isNotEmpty() }?.let { put("artist", it) }
                attrs?.str("albumName")?.takeIf { it.isNotEmpty() }?.let { put("album", it) }
                attrs?.get("durationInMillis")?.jsonPrimitive?.longOrNull?.let { put("duration", it) }
                artworkUrl(attrs)?.let { put("artworkURL", it) }
                attrs?.get("audioTraits")?.jsonArray?.let { traits ->
                    putJsonArray("audioTraits") {
                        traits.forEach { add(it.jsonPrimitive.content) }
                    }
                }
            })
        } catch (e: Exception) {
            warn("[Fantastic] stream metadata fetch failed (audio still available): ${e.message}")
            // Even if metadata fetch fails, we can still serve audio
            json.encodeToString(buildJsonObject {
                put("url", audioUrl)
                put("format", "m4a")
                put("quality", "lossless")
                put("mimeType", "audio/mp4")
            })
        }
    }

    // ── Audio serving (proxy from Node.js decrypt server) ────────────────────

    private suspend fun serveAudio(call: ApplicationCall, appleId: String) {
        try {
            // Ensure decrypt server is running
            info("[Fantastic] audio: ensuring decrypt server for appleId=$appleId")
            withContext(Dispatchers.IO) { ensureDecryptServer() }

            // Request decrypted audio from the Node.js server
            val quality = "best"  // could be read from settings
            val decryptUrl = "http://127.0.0.1:$DECRYPT_PORT/decrypt/$appleId?quality=$quality"
            info("[Fantastic] audio: GET $decryptUrl")

            val response = client.get(decryptUrl)
            info("[Fantastic] audio: decrypt server response status=${response.status} contentLength=${response.headers[HttpHeaders.ContentLength]}")

            if (response.status != HttpStatusCode.OK) {
                val errorBody = response.bodyAsText()
                error("[Fantastic] audio: decrypt server error ${response.status}: $errorBody")
                call.respondText(
                    """{"error":"Decrypt server returned ${response.status}: $errorBody"}""",
                    ContentType.Application.Json,
                    response.status
                )
                return
            }

            info("[Fantastic] audio: streaming decrypted audio to client")
            // Set headers before starting response body
            val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            contentLength?.let { call.response.header(HttpHeaders.ContentLength, it.toString()) }
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")

            // Stream the decrypted audio back to the client
            call.respondOutputStream(
                ContentType.parse("audio/mp4"),
                HttpStatusCode.OK
            ) {
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(8192)
                while (!channel.isClosedForRead) {
                    val read = channel.readAvailable(buffer)
                    if (read > 0) {
                        write(buffer, 0, read)
                        flush()
                    }
                }
            }
        } catch (e: Exception) {
            error("[Fantastic] audio failed for $appleId: ${e.stackTraceToString().take(500)}")
            try {
                call.respondText(
                    """{"error":"${e.message?.replace("\"", "'")}"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.InternalServerError
                )
            } catch (_: Exception) {
                // Response already committed, nothing we can do
            }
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
