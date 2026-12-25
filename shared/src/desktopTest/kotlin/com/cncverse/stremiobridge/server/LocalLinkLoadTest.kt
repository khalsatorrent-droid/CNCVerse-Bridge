package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StreamInfo
import com.cncverse.stremiobridge.model.StremioStream
import com.sun.net.httpserver.HttpServer
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Links into an extension's own local server, with a slow site or one that counts requests behind it. */
class LocalLinkLoadTest {
    /** Like GoTaku's: a piece is sent when all of it has arrived from the site, and whatever goes wrong there is a 404. */
    private class Extension {
        /** "link/piece" in the order they were asked for */
        val asked = ConcurrentLinkedQueue<String>()
        @Volatile var slowMs = 0L
        val refuse = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
            createContext("/") { e ->
                val (_, link, name) = e.requestURI.path.split('/')
                val list = name.endsWith(".m3u8")
                if (!list) { asked += "$link/${name.removeSuffix(".ts")}"; if (slowMs > 0) Thread.sleep(slowMs) }
                val no = !list && refuse.get() > 0 && refuse.decrementAndGet() >= 0
                val body = if (list) "#EXTM3U\n#EXT-X-TARGETDURATION:6\n" + (0 until PIECES).joinToString("\n") { "#EXTINF:6.0,\n$it.ts" } + "\n#EXT-X-ENDLIST\n" else "piece $name of $link"
                runCatching {
                    if (no) e.sendResponseHeaders(404, -1) else { e.sendResponseHeaders(200, body.length.toLong()); e.responseBody.write(body.toByteArray()) }
                }
                e.close()
            }
            start()
        }
        fun link(name: String) = "http://127.0.0.1:${server.address.port}/$name/index.m3u8"
        fun pieces(name: String) = asked.count { it.startsWith("$name/") }
        fun stop() = server.stop(0)
    }

    private val ext = Extension()
    private val dir: File = kotlin.io.path.createTempDirectory("local-links").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private val bridge = embeddedServer(CIO, port = port, host = "127.0.0.1") {
        routing {
            get("/media/{id}/pl/{tok}") { MediaServer.servePlaylist(call, call.parameters["id"]!!, call.parameters["tok"]!!) }
            get("/media/{id}/seg/{tok}") { MediaServer.serveSegment(call, call.parameters["id"]!!, call.parameters["tok"]!!) }
        }
    }
    private val prefs = MediaServer.prefs
    private val asking = TitleLinks.freshLinks
    /** Titles that were searched again. (The streams of an earlier test live on for a while, and their server is gone.) */
    private val searches = ConcurrentLinkedQueue<String>()

    @BeforeTest fun start() {
        MediaServer.init(dir.path)
        MediaServer.updatePrefs(MediaServerPrefs(enabled = true, mode = "all", prefetchSegments = 10))
        TitleLinks.freshLinks = { searches += it.id; emptyList() }
        bridge.start(wait = false)
    }

    @AfterTest fun stop() {
        TitleLinks.freshLinks = asking
        MediaServer.updatePrefs(prefs)
        bridge.stop(0, 0); ext.stop(); dir.deleteRecursively()
    }

    private fun get(url: String): Pair<Int, String> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.readTimeout = 60_000
        val code = c.responseCode
        return code to (if (code < 400) c.inputStream else c.errorStream)?.use { String(it.readBytes()) }.orEmpty()
    }

    /** As the list hands the link out; [title] is what it was found for. */
    private fun listed(name: String, title: String): String {
        val s = StremioStream(url = ext.link(name), info = StreamInfo(providerName = "GoTaku", linkName = name, quality = 1080))
        val out = MediaServer.rewrite(s, "http://127.0.0.1:$port")
        TitleLinks.note("series", title, listOf(out), EmptyCoroutineContext)
        return out.url!!
    }

    private fun open(url: String): List<String> {
        val (code, text) = get(url)
        assertEquals(200, code)
        return text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { URI(url).resolve(it).toString() }
    }

    @Test fun `a list loads no video and does not wait for its links`() {
        val t = System.currentTimeMillis()
        val urls = (1..12).map { listed("list$it", "tt5:1:1") }
        assertTrue(System.currentTimeMillis() - t < 1_500)
        assertTrue(urls.all { "/media/" in it && "/pl/" in it }, urls.first())
        Thread.sleep(1_500)
        assertEquals(0, ext.asked.size, "pieces nobody asked for")
        // opened: the first pieces are fetched from now on
        val pieces = open(urls[3])
        Thread.sleep(1_000)
        assertEquals(10, ext.pieces("list4"))
        assertEquals(ext.asked.size, ext.pieces("list4"))
        assertEquals(200 to "piece 0.ts of list4", get(pieces[0]))
    }

    @Test fun `a piece that takes long to come is waited for, not asked for again and again`() {
        val pieces = open(listed("slow", "tt5:1:2"))
        ext.slowMs = 10_000
        assertEquals(200 to "piece 20.ts of slow", get(pieces[20]))
        assertEquals(1, ext.asked.count { it == "slow/20" })
        assertTrue("tt5:1:2" !in searches)
    }

    @Test fun `too many requests is waited out without a new search`() {
        val pieces = open(listed("strict", "tt5:1:3"))
        Thread.sleep(700)
        ext.refuse.set(3)
        assertEquals(200 to "piece 20.ts of strict", get(pieces[20]))
        assertTrue("tt5:1:3" !in searches, "a slow site is not searched again")
    }

    @Test fun `the link that was left stops loading`() {
        ext.slowMs = 400
        val a = open(listed("first", "tt5:1:4"))
        assertEquals(200, get(a[0]).first)
        val b = open(listed("second", "tt5:1:4"))
        val end = System.currentTimeMillis() + 12_000
        var i = 0
        while (System.currentTimeMillis() < end) { get(b[i++ % PIECES]); Thread.sleep(700) }
        val before = ext.pieces("first")
        Thread.sleep(6_000)
        assertEquals(before, ext.pieces("first"))
        assertTrue(before <= 12, "$before pieces of the link that was left")
        // taken up again
        assertEquals(200 to "piece 30.ts of first", get(a[30]))
    }

    @Test fun `fewer pieces at once when they do not come and more when they do`() {
        val g = MediaServer.Gate(most = 12, start = 8)
        repeat(8) { assertTrue(g.enter()) }
        assertTrue(!g.enter())
        repeat(8) { g.leave(false, now = 100_000L + it) } // they fail together: halved once
        assertEquals(4, g.limit)
        assertTrue(g.enter()); g.leave(false, now = 106_000L)
        assertEquals(2, g.limit)
        repeat(3) { assertTrue(g.enter()); g.leave(false, now = 120_000L + it * 6_000L) }
        assertEquals(1, g.limit, "never none")
        repeat(100) { assertTrue(g.enter()); g.leave(true) }
        assertEquals(12, g.limit)
        assertEquals(0, g.active)
    }

    private companion object { const val PIECES = 40 }
}
