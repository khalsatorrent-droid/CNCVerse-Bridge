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

    /**
     * Why startup failed, once it has failed unrecoverably.
     *
     * On Android the embedded runtime gets one attempt per process (node::Start is
     * one-shot), so retrying is pointless. Remembering the reason lets every later request
     * fail fast with the original cause instead of repeating the whole extract-and-start
     * dance — a single session previously logged 35 identical failed attempts.
     */
    @Volatile private var decryptFatalError: String? = null
    private val decryptLock = Any()

    /**
     * Extracts decrypt-server.mjs + WASM files into the platform's payload directory,
     * then starts the Node.js decrypt server via NodeRunner (embedded on Android,
     * system node on desktop).
     */
    private fun ensureDecryptServer() {
        if (decryptReady && decryptHandle?.isAlive == true) return
        decryptFatalError?.let {
            throw IllegalStateException("Decrypt server unavailable: $it")
        }
        synchronized(decryptLock) {
            if (decryptReady && decryptHandle?.isAlive == true) return
            decryptFatalError?.let {
                throw IllegalStateException("Decrypt server unavailable: $it")
            }
            info("[Fantastic] decrypt server not running, starting…")

            if (!NodeRunner.isAvailable()) {
                val why = "Node.js runtime is not available. On Android it should be bundled " +
                    "(arm64-v8a only); on desktop make sure Node.js is installed."
                decryptFatalError = why
                error("[Fantastic] $why")
                throw IllegalStateException(why)
            }

            // Platform-chosen payload directory: filesDir on Android (node-bridge resolves
            // its entry there, and cacheDir can be evicted), tmpdir on desktop.
            val dir = decryptDir ?: NodeRunner.payloadDir().apply { mkdirs() }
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

            // An ffmpeg *binary path* the Node script can exec. Null on Android, where
            // ffmpeg-kit runs FFmpeg in-process through a Java API and ships no executable.
            val ffmpegPath = FfmpegRunner.ffmpegPath()

            // Record which runtimes are actually in play — the first thing worth knowing
            // when the decrypt path misbehaves on a device.
            info(
                "[Fantastic] decrypt runtimes: node=${if (NodeRunner.isAvailable()) "available" else "MISSING"}, " +
                    "ffmpeg-exec=${ffmpegPath ?: "none"}, " +
                    "ffmpeg-inprocess=${if (FfmpegRunner.isAvailable()) "available" else "unavailable"}"
            )
            if (ffmpegPath == null) {
                warn("[Fantastic] no ffmpeg binary to exec — audio will be served as fMP4 without remuxing")
            }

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
            } else {
                // Skip the remux attempt entirely rather than letting execFile fail with
                // ENOENT on every single track.
                args += "--no-remux"
            }

            info("[Fantastic] starting node via NodeRunner: ${scriptFile.absolutePath} ${args.joinToString(" ")}")

            val handle = try {
                NodeRunner.start(scriptFile, args, dir) { line ->
                    // Route decrypt-server output into the bridge log. This used to be a
                    // bare println(), which only reached stdout/logcat — so the entire
                    // decrypt pipeline left no trace in the logs users can export.
                    if (line.contains("Error", ignoreCase = true) || line.contains("failed", ignoreCase = true)) {
                        error("[decrypt] $line")
                    } else {
                        info("[decrypt] $line")
                    }
                    if (line.contains("listening on")) {
                        decryptReady = true
                    }
                }
            } catch (e: Exception) {
                // Unrecoverable: on Android the embedded runtime cannot be started twice.
                decryptFatalError = "failed to start Node.js: ${e.message}"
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
            val result = AddonCache.get("fantastic:search:$storefront:$language:$q") { search(q) }
            info("[Fantastic] search result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Stream metadata — returns URL pointing to the audio endpoint
        get("/fantastic/stream/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            info("[Fantastic] stream id=$id")
            // Key on the resolved base URL: the response embeds an audio URL for whichever
            // host this request arrived on, so entries must not be shared across hosts.
            val result = AddonCache.get(
                "fantastic:stream:${audioBaseUrl(call)}:$storefront:$language:$id",
                AddonCache.STREAM_TTL_MS,
            ) { stream(id, call) }
            info("[Fantastic] stream result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Album detail
        get("/fantastic/album/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            info("[Fantastic] album id=$id")
            val result = AddonCache.get("fantastic:album:$storefront:$language:$id") { album(id) }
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

    /**
     * The base URL Eclipse should use to reach this bridge's audio endpoint.
     *
     * The bridge is reachable on several hosts at once (LAN address, Cloudflare quick
     * tunnel, fixed-link worker), so this is request-dependent whenever no public base URL
     * is configured. Any cache keyed on the stream response must include this value, or a
     * tunnel client could be handed a LAN-only URL.
     */
    private fun audioBaseUrl(call: ApplicationCall): String =
        ServerState.publicBaseUrl.ifBlank {
            val host = call.request.local.serverHost
            val port = call.request.local.serverPort
            "http://$host:$port"
        }

    private suspend fun stream(rawId: String, call: ApplicationCall): String {
        val appleId = rawId.removePrefix("track:")

        // Build the audio URL using the bridge's own base URL so Eclipse can reach it
        val audioUrl = "${audioBaseUrl(call)}/fantastic/audio/track:$appleId.m4a"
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

            // Set headers before starting response body
            val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            contentLength?.let { call.response.header(HttpHeaders.ContentLength, it.toString()) }
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header(HttpHeaders.CacheControl, "public, max-age=3600")

            info("[Fantastic] audio: streaming ${contentLength ?: -1} bytes to client for $appleId")
            val startedAt = System.currentTimeMillis()
            var sent = 0L

            // Stream the decrypted audio back to the client
            try {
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
                            sent += read
                        }
                    }
                }
            } finally {
                val ms = System.currentTimeMillis() - startedAt
                val rate = if (ms > 0) sent * 1000 / ms / 1024 else 0
                if (contentLength != null && sent < contentLength) {
                    // Normal when the player seeks or skips; a problem if playback broke.
                    warn("[Fantastic] audio: stream ended early for $appleId — sent $sent/$contentLength bytes in ${ms}ms (${rate}KB/s)")
                } else {
                    info("[Fantastic] audio: streamed $sent bytes for $appleId in ${ms}ms (${rate}KB/s)")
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
