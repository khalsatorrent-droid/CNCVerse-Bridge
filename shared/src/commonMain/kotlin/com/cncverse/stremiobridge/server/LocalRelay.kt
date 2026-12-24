package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.network.answer
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.state.ServerState
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Some extensions (Re:ANIME…) start their own HTTP server inside the bridge and return links
 * like http://127.0.0.1:41949/abc/master.m3u8 - reachable only on this machine. Those links go
 * out as {base}/proxy/local/41949/abc/master.m3u8 and are relayed here. The path keeps its
 * shape, so relative playlist entries resolve through the relay too; absolute loopback entries
 * inside playlists are rewritten. Only ports an extension actually handed out are relayed, so
 * this can never reach the server's other local services.
 */
object LocalRelay {
    private val LOOPBACK = Regex("^https?://(127\\.0\\.0\\.1|localhost|\\[::1\\]):([0-9]{2,5})(/[^\\s\"]*)?$", RegexOption.IGNORE_CASE)
    private val LOOPBACK_IN_TEXT = Regex("https?://(127\\.0\\.0\\.1|localhost|\\[::1\\]):([0-9]{2,5})(/[^\\s\"]*)?", RegexOption.IGNORE_CASE)

    /** port -> last time a stream link used it */
    private val allowed = ConcurrentHashMap<Int, Long>()
    private const val PORT_TTL_MS = 12 * 60 * 60_000L

    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val ROOT_URI = Regex("URI=\"(/[^/\"][^\"]*)\"")

    private fun base(): String = ServerState.streamBaseUrl ?: ServerState.publicBaseUrl.ifBlank { "http://127.0.0.1:${ServerState.serverPort}" }

    private fun relayUrl(port: Int, pathAndQuery: String?, from: String? = null): String {
        allowed[port] = System.currentTimeMillis()
        val p = pathAndQuery?.takeIf { it.isNotEmpty() } ?: "/"
        return (from?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: base()) + "/proxy/local/" + port + p
    }

    /** Rewrites a loopback link to the relay; any other link is returned unchanged. */
    /**
     * [from]: the address the asking player reached this bridge on. Without it the link was built on the configured address -
     * or on 127.0.0.1 when none is set - so a TV on the network was handed a link to "itself" that could never play.
     */
    fun rewrite(url: String?, from: String? = null): String? {
        val m = url?.let { LOOPBACK.matchEntire(it.trim()) } ?: return url
        val port = m.groupValues[2].toIntOrNull() ?: return url
        if (port == ServerState.serverPort) return url // the bridge itself
        return relayUrl(port, m.groupValues[3], from)
    }

    fun rewriteStream(s: StremioStream, from: String? = null): StremioStream {
        val u = rewrite(s.url, from)
        val subs = s.subtitles?.map { sub -> rewrite(sub.url, from)?.let { sub.copy(url = it) } ?: sub }
        return if (u == s.url && subs == s.subtitles) s else s.copy(url = u, subtitles = subs)
    }

    /**
     * True for a link into an extension's local server that no longer answers (the extension or the app restarted) and has
     * no copy on this device (see [MediaServer.hasLocalCopy]) - such a result is left out instead of shown as a dead link.
     */
    fun isDeadLink(s: StremioStream): Boolean = dropDeadLinks(listOf(s)).isEmpty()

    /**
     * [dropDeadLinks] for a whole list: the links into extension-local servers that are really gone are removed, the ones whose
     * server is only slow stay.
     *
     * The check used to be one 400 ms socket connect per link, done in a row. Two things were wrong with that. Forty links cost up
     * to sixteen seconds inside the request, and - worse - a server that took longer than 400 ms to accept (a busy device, an
     * extension still starting) was taken for dead: the link was dropped and the report still counted it as found, so a source
     * simply went missing.
     *
     * Each port is now probed once, all of them at the same time, and only a connection that is REFUSED counts as dead: a timeout
     * says nothing about a server that is merely busy, so those links are kept. An unknown answer also keeps the link - a missing
     * source is worse than a link that fails to play.
     */
    fun dropDeadLinks(list: List<StremioStream>): List<StremioStream> {
        if (list.isEmpty()) return list
        // which port each loopback link uses; links with a copy on this device are never dropped
        val linkPort = arrayOfNulls<Int>(list.size)
        val ports = LinkedHashSet<Int>()
        list.forEachIndexed { i, s ->
            val u = s.url ?: return@forEachIndexed
            val m = LOOPBACK.matchEntire(u.trim()) ?: return@forEachIndexed
            val port = m.groupValues[2].toIntOrNull() ?: return@forEachIndexed
            if (port == ServerState.serverPort) return@forEachIndexed
            if (MediaServer.hasLocalCopy(u, s.behaviorHints?.proxyHeaders?.request.orEmpty())) return@forEachIndexed
            linkPort[i] = port
            ports.add(port)
        }
        if (ports.isEmpty()) return list
        val alive = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
        val threads = ports.map { port ->
            Thread({ alive[port] = answers(port) }, "local-port-$port").apply { isDaemon = true; start() }
        }
        threads.forEach { runCatching { it.join(1_500) } }
        return list.filterIndexed { i, _ ->
            val port = linkPort[i] ?: return@filterIndexed true
            alive[port] ?: true // not answered in time: keep the link
        }
    }

    /** True unless the connect was REFUSED: a timeout only means the server is busy. */
    private fun answers(port: Int): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 600) }
        true
    } catch (e: java.net.SocketTimeoutException) {
        true
    } catch (e: java.net.ConnectException) {
        false // nothing listens on that port any more
    } catch (e: Throwable) {
        true // unknown: keep the link rather than hide a source
    }

    /** Lets a port be relayed (a local add-on's answer pointed at it). */
    fun allow(port: Int) { if (port != ServerState.serverPort) allowed[port] = System.currentTimeMillis() }

    internal fun isAllowed(port: Int): Boolean {
        val at = allowed[port] ?: return false
        if (System.currentTimeMillis() - at > PORT_TTL_MS) { allowed.remove(port); return false }
        return true
    }

    /**
     * The path after /proxy/local/{port}/ exactly as the player sent it. Ktor's path parameters
     * come decoded, and GoTaku puts a whole URL in one segment (/p/https%3A%2F%2Fhost%2Fp%2F1…):
     * decoded, its %2F became real slashes and the extension's server answered 404.
     */
    fun rawPath(uri: String, port: Int): String =
        uri.substringBefore('?').removePrefix("/proxy/local/$port").removePrefix("/")

    suspend fun handle(call: ApplicationCall, port: Int, path: String, rawQuery: String) {
        if (!isAllowed(port)) return call.respondText("Not found", status = HttpStatusCode.NotFound)
        allowed[port] = System.currentTimeMillis()
        val target = "http://127.0.0.1:$port/" + path + (if (rawQuery.isNotEmpty()) "?$rawQuery" else "")
        val reqB = okhttp3.Request.Builder().url(target)
        call.request.header("Range")?.let { reqB.header("Range", it) }
        call.request.header("User-Agent")?.let { reqB.header("User-Agent", it) }

        val resp = try {
            client.newCall(reqB.build()).answer()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            ServerState.warn("[LocalRelay] 127.0.0.1:$port/$path - ${e.javaClass.simpleName}: ${e.message}. The extension's own server is not answering (a link from before the app or extension restarted is dead - open the title again)")
            return call.respondText("Upstream unavailable", status = HttpStatusCode.BadGateway)
        }
        resp.use { r ->
            if (!r.isSuccessful) ServerState.warn("[LocalRelay] 127.0.0.1:$port/$path -> HTTP ${r.code} ${r.message}")
            val body = r.body ?: return call.respondText("", status = HttpStatusCode.fromValue(r.code))
            val type = r.header("Content-Type").orEmpty()
            val isPlaylist = path.endsWith(".m3u8", true) || type.contains("mpegurl", true)
            if (isPlaylist) {
                val text = withContext(Dispatchers.IO) { body.string() }
                // root-relative entries ("/x/y.ts") stay on this port
                // Absolute loopback entries become root-relative relay paths: they then resolve against whatever address the player
                // reached this bridge on. (They used to be built on the configured address - 127.0.0.1 when none is set - so a TV
                // on the network was sent to "itself" for every segment.)
                val fixed = text.lines().joinToString("\n") { line ->
                    if (line.startsWith("/") && !line.startsWith("//")) return@joinToString "/proxy/local/$port$line"
                    val l = line.replace(ROOT_URI) { "URI=\"/proxy/local/$port${it.groupValues[1]}\"" }
                    LOOPBACK_IN_TEXT.replace(l) { m ->
                        val p = m.groupValues[2].toIntOrNull()
                        if (p == null || p == ServerState.serverPort) m.value else {
                            allowed[p] = System.currentTimeMillis()
                            "/proxy/local/$p" + m.groupValues[3].ifEmpty { "/" }
                        }
                    }
                }
                call.respondText(fixed, ContentType.parse("application/vnd.apple.mpegurl"), HttpStatusCode.fromValue(r.code))
                return
            }
            r.header("Content-Range")?.let { call.response.header("Content-Range", it) }
            r.header("Accept-Ranges")?.let { call.response.header("Accept-Ranges", it) }
            val ct = runCatching { ContentType.parse(type) }.getOrDefault(ContentType.Application.OctetStream)
            val len = body.contentLength()
            if (len in 0..2_000_000) {
                val bytes = withContext(Dispatchers.IO) { body.bytes() }
                call.respondBytes(bytes, ct, HttpStatusCode.fromValue(r.code))
            } else {
                // (with its length: without it a player could not tell how long the file is, or skip in it)
                call.respondOutputStream(ct, HttpStatusCode.fromValue(r.code), len.takeIf { it >= 0 }) {
                    body.byteStream().use { it.sendTo(this) }
                }
            }
        }
    }
}
