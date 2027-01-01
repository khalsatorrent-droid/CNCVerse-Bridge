package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StreamInfo
import com.cncverse.stremiobridge.model.StremioStream
import com.sun.net.httpserver.HttpServer
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A link the site itself refuses: only the extension's video interceptor can serve it (M4uHD's Abyss). */
class PluginVideoRelayTest {
    private val film = ByteArray(300_000) { (it * 31 + it / 977).toByte() }
    private val refused = AtomicInteger()
    private val site = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { e -> refused.incrementAndGet(); e.sendResponseHeaders(403, -1); e.close() }
        start()
    }
    // (not a loopback name: links to an extension's own local server follow other rules. The interceptor answers, so nothing is looked up)
    // (one of its own for each test: the media server remembers a file it has loaded, and the folder goes with the test)
    private val link = "https://virtual.example.com/mp4/${System.nanoTime()}/2/${film.size}"
    private val dir: File = kotlin.io.path.createTempDirectory("videorelay").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private val bridge = embeddedServer(CIO, port = port, host = "127.0.0.1") {
        routing { get("/media/{id}/file/{name}") { MediaServer.serveFile(call, call.parameters["id"]!!, call.parameters["name"]!!) } }
    }
    private val prefs = MediaServer.prefs
    private val ask = PluginVideoRelay.ask

    /** Serves [film] without ever passing the request on. */
    private val serving = Interceptor { chain ->
        val m = chain.request().header("Range")?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val from = m?.groupValues?.get(1)?.toInt() ?: 0
        val to = (m?.groupValues?.get(2)?.toIntOrNull() ?: (film.size - 1)).coerceAtMost(film.size - 1)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("").code(if (m == null) 200 else 206)
            .header("Accept-Ranges", "bytes").header("Content-Type", "video/mp4").header("Content-Length", "${to - from + 1}")
            .apply { if (m != null) header("Content-Range", "bytes $from-$to/${film.size}") }
            .body(film.copyOfRange(from, to + 1).toResponseBody(null)).build()
    }

    @BeforeTest fun start() { MediaServer.init(dir.path); bridge.start(wait = false) }

    @AfterTest fun stop() {
        PluginVideoRelay.ask = ask
        MediaServer.updatePrefs(prefs)
        bridge.stop(0, 0); site.stop(0); dir.deleteRecursively()
    }

    private fun get(url: String, range: String? = null): Pair<Int, ByteArray> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.readTimeout = 30_000
        if (range != null) c.setRequestProperty("Range", range)
        val code = c.responseCode
        return code to ((if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0))
    }

    private fun served(): String =
        MediaServer.rewrite(StremioStream(url = link, info = StreamInfo(linkType = "VIDEO")), "http://127.0.0.1:$port").url!!

    @Test fun `the interceptor of the extension serves the file, in every mode and with the media server off`() {
        PluginVideoRelay.register(link, "M4uHD", serving)
        for (p in listOf("all", "hls", "headers").map { MediaServerPrefs(enabled = true, mode = it) } + MediaServerPrefs(enabled = false)) {
            MediaServer.updatePrefs(p)
            val url = served()
            assertTrue("/media/" in url, "$p -> $url")
            val (code, body) = get(url)
            assertEquals(200, code, "$p"); assertContentEquals(film, body)
            val (partCode, part) = get(url, "bytes=200000-200099")
            assertEquals(206, partCode); assertContentEquals(film.copyOfRange(200_000, 200_100), part)
        }
    }

    @Test fun `a saved link plays after a restart`() {
        PluginVideoRelay.register(link, "M4uHD", serving)
        val saved = File(dir, "video_handlers.json")
        for (i in 0 until 50) { if (saved.exists()) break; Thread.sleep(50) }
        PluginVideoRelay.init(dir)
        val asked = AtomicInteger()
        PluginVideoRelay.ask = { owner, url -> asked.incrementAndGet(); serving.takeIf { owner == "M4uHD" && url == link } }
        MediaServer.updatePrefs(MediaServerPrefs(enabled = false))
        val (code, body) = get(served())
        assertEquals(200, code); assertContentEquals(film, body)
        assertEquals(1, asked.get(), "asked once, then remembered")
    }

    @Test fun `other links go to the network as before`() {
        PluginVideoRelay.register(link, "M4uHD", serving)
        val other = "http://127.0.0.1:${site.address.port}/film.mp4"
        assertFalse(PluginVideoRelay.has(other))
        val client = okhttp3.OkHttpClient.Builder().addInterceptor(PluginVideoRelay).build()
        client.newCall(okhttp3.Request.Builder().url(other).build()).execute().use { assertEquals(403, it.code) }
        assertEquals(1, refused.get())
        MediaServer.updatePrefs(MediaServerPrefs(enabled = false))
        val s = StremioStream(url = "https://other.example.com/film.mp4", info = StreamInfo(linkType = "VIDEO"))
        assertEquals(s.url, MediaServer.rewrite(s, "http://127.0.0.1:$port").url)
    }
}
