package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.network.answer
import com.cncverse.stremiobridge.state.ServerState
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.*
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Another music add-on running on this device (an Eclipse add-on server on http://127.0.0.1:8088/music/manifest.json) is only
 * reachable from the device itself. When it answers, the bridge forwards it as {bridge}/local-music/..., so it rides the same
 * Cloudflare tunnel as the bridge: {tunnel}/local-music/manifest.json can be added to Eclipse anywhere.
 *
 * Only the /music/ part of that one port is forwarded. Links inside its answers that point back at 127.0.0.1 are rewritten to
 * the address the asking app reached the bridge on (the tunnel), so search results and stream links work from outside too.
 */
object LocalMusicForward {
    const val PORT = 8088
    private const val UPSTREAM_PREFIX = "/music"
    const val PREFIX = "/local-music"
    const val MANIFEST_PATH = "$PREFIX/manifest.json"

    private const val TEXT_LIMIT = 4_000_000L

    private val _available = MutableStateFlow<Boolean?>(null)
    /** null: not checked yet; true: 127.0.0.1:8088/music/manifest.json answered with JSON. */
    val available: StateFlow<Boolean?> = _available

    private val client by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    private val LOOPBACK_IN_TEXT = Regex(
        "https?:(?:\\\\?/){2}(?:127\\.0\\.0\\.1|localhost|\\[::1\\]|0\\.0\\.0\\.0):([0-9]{2,5})((?:\\\\?/[^\\s\"'<>]*)?)",
        RegexOption.IGNORE_CASE,
    )

    /** Checks whether the local add-on answers; updates [available]. */
    suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        val ok = try {
            val req = okhttp3.Request.Builder().url("http://127.0.0.1:$PORT$UPSTREAM_PREFIX/manifest.json").build()
            client.newBuilder().readTimeout(4, TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                r.isSuccessful && r.body?.string()?.trimStart()?.startsWith("{") == true
            }
        } catch (e: Exception) {
            false
        }
        if (_available.value != ok) {
            if (ok) ServerState.info("[LocalMusic] add-on found on 127.0.0.1:$PORT$UPSTREAM_PREFIX - forwarded as $MANIFEST_PATH")
            else if (_available.value == true) ServerState.info("[LocalMusic] add-on on 127.0.0.1:$PORT stopped answering")
        }
        _available.value = ok
        ok
    }

    /** The address the asking app reached the bridge on (the tunnel host when it came through Cloudflare). */
    private fun ApplicationCall.reachedBase(): String {
        val host = request.headers["X-Forwarded-Host"]?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() } ?: request.host()
        val https = request.headers["X-Forwarded-Proto"]?.substringBefore(',')?.trim()?.equals("https", true) == true ||
            request.origin.scheme.equals("https", true) || host.endsWith(".trycloudflare.com", true)
        val port = if (request.headers["X-Forwarded-Host"] != null) -1 else request.port()
        val scheme = if (https) "https" else "http"
        return if (port > 0 && port != 80 && port != 443) "$scheme://$host:$port" else "$scheme://$host"
    }

    /** The part of the request URI after /local-music, kept raw so encoded slashes in ids survive. */
    private fun rawSubPath(uri: String): String =
        uri.substringBefore('?').removePrefix(PREFIX).let { if (it.isEmpty()) "/" else it }

    /** A loopback link inside an answer, made reachable from where the app is. */
    private fun outside(base: String, port: Int, path: String): String {
        if (port == ServerState.serverPort) return base + path
        if (port == PORT && (path == UPSTREAM_PREFIX || path.startsWith("$UPSTREAM_PREFIX/") || path.startsWith("$UPSTREAM_PREFIX?"))) {
            return base + PREFIX + path.removePrefix(UPSTREAM_PREFIX)
        }
        LocalRelay.allow(port)
        return "$base/proxy/local/$port" + path.ifEmpty { "/" }
    }

    private fun rewriteText(text: String, base: String, playlist: Boolean): String {
        var out = LOOPBACK_IN_TEXT.replace(text) { m ->
            val port = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val escaped = m.value.contains("\\/")
            val path = m.groupValues[2].replace("\\/", "/")
            val url = outside(base, port, path)
            if (escaped) url.replace("/", "\\/") else url
        }
        if (playlist) {
            // root-relative playlist entries ("/music/seg1.ts") belong to the local add-on, not to the bridge
            out = out.lines().joinToString("\n") { line ->
                if (line.startsWith("/") && !line.startsWith("//")) outside("", PORT, line) else line
            }
        }
        return out
    }

    private fun isText(type: String, path: String): Boolean {
        val t = type.lowercase()
        return t.contains("json") || t.startsWith("text/") || t.contains("javascript") || t.contains("xml") ||
            t.contains("mpegurl") || path.endsWith(".m3u8", true) || path.endsWith(".json", true)
    }

    suspend fun handle(call: ApplicationCall) {
        val sub = rawSubPath(call.request.uri)
        val query = call.request.queryString()
        val target = "http://127.0.0.1:$PORT$UPSTREAM_PREFIX$sub" + (if (query.isNotEmpty()) "?$query" else "")
        // Only /music/ of that port: "/local-music/../admin" was made into "/admin" on the way and handed out whatever else runs there
        val inside = target.toHttpUrlOrNull()?.let { u ->
            u.encodedPath.startsWith("$UPSTREAM_PREFIX/") && u.pathSegments.none { seg -> seg.split('/', '\\').any { it == ".." } }
        } == true
        if (!inside) return call.respond(HttpStatusCode.NotFound)
        val method = call.request.httpMethod.value
        val reqB = okhttp3.Request.Builder().url(target)
        listOf("Range", "User-Agent", "Accept", "Accept-Language", "Content-Type", "Authorization").forEach { h ->
            call.request.header(h)?.let { reqB.header(h, it) }
        }
        when (method) {
            "GET" -> reqB.get()
            "HEAD" -> reqB.head()
            else -> {
                val bytes = call.receive<ByteArray>()
                reqB.method(method, bytes.toRequestBody(call.request.header("Content-Type")?.toMediaTypeOrNull()))
            }
        }
        if (sub == "/manifest.json") ServerState.info("[Request] local music manifest (127.0.0.1:$PORT)")

        val resp = try {
            client.newCall(reqB.build()).answer()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _available.value = false
            ServerState.warn("[LocalMusic] 127.0.0.1:$PORT$UPSTREAM_PREFIX$sub - ${e.javaClass.simpleName}: ${e.message}. Nothing answers on port $PORT")
            return call.respondText("The music add-on on port $PORT is not running", status = HttpStatusCode.BadGateway)
        }
        resp.use { r ->
            if (!r.isSuccessful && r.code !in 300..399) ServerState.warn("[LocalMusic] $sub -> HTTP ${r.code} ${r.message}")
            val status = HttpStatusCode.fromValue(r.code)
            val base = call.reachedBase()
            r.header("Location")?.let { loc ->
                val m = LOOPBACK_IN_TEXT.matchEntire(loc)
                val fixed = when {
                    m != null -> outside(base, m.groupValues[1].toInt(), m.groupValues[2])
                    loc.startsWith("/") && !loc.startsWith("//") -> outside(base, PORT, loc)
                    else -> loc
                }
                call.response.header("Location", fixed)
            }
            listOf("Content-Range", "Accept-Ranges", "Cache-Control", "Content-Disposition").forEach { h ->
                r.header(h)?.let { call.response.header(h, it) }
            }
            val body = r.body ?: return call.respondText("", status = status)
            val type = r.header("Content-Type").orEmpty()
            val ct = runCatching { ContentType.parse(type) }.getOrDefault(ContentType.Application.OctetStream)
            val len = body.contentLength()
            if (method != "HEAD" && isText(type, sub) && len <= TEXT_LIMIT && r.header("Content-Range") == null) {
                val text = withContext(Dispatchers.IO) { body.string() }
                val playlist = type.contains("mpegurl", true) || sub.endsWith(".m3u8", true)
                return call.respondBytes(rewriteText(text, base, playlist).toByteArray(Charsets.UTF_8), ct, status)
            }
            if (method == "HEAD") {
                // the headers of the file itself: "0 bytes" made a player take the song for empty
                val size = r.header("Content-Length")?.toLongOrNull()
                return call.respond(object : io.ktor.http.content.OutgoingContent.NoContent() {
                    override val contentLength: Long? = size
                    override val contentType: ContentType = ct
                    override val status: HttpStatusCode = status
                })
            }
            if (len in 0..2_000_000) {
                val bytes = withContext(Dispatchers.IO) { body.bytes() }
                call.respondBytes(bytes, ct, status)
            } else {
                call.respondOutputStream(ct, status, len.takeIf { it >= 0 }) { body.byteStream().use { it.sendTo(this) } }
            }
        }
    }
}
