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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A stream in pieces whose link dies while it is watched (its session on the site ended). */
class StreamRenewalTest {
    /** /<session>/index.m3u8 and /<session>/<n>.ts; a session in [dead] is refused. */
    private class Site {
        val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** session -> length of its pieces, when it is not 6 s */
        val length = ConcurrentHashMap<String, String>()
        val refused = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
            createContext("/") { e ->
                val (_, session, name) = e.requestURI.path.split('/')
                val body = when {
                    session in dead -> null
                    name == "index.m3u8" -> "#EXTM3U\n#EXT-X-TARGETDURATION:6\n" + (0 until PIECES).joinToString("\n") { "#EXTINF:${length[session] ?: "6.0"},\n$it.ts" } + "\n#EXT-X-ENDLIST\n"
                    else -> "piece $name of the film"
                }
                if (body == null) { refused.incrementAndGet(); e.sendResponseHeaders(410, -1) }
                else { e.sendResponseHeaders(200, body.length.toLong()); e.responseBody.write(body.toByteArray()) }
                e.close()
            }
            start()
        }
        fun link(session: String) = "http://127.0.0.1:${server.address.port}/$session/index.m3u8"
        fun stop() = server.stop(0)
    }

    private val site = Site()
    private val dir: File = kotlin.io.path.createTempDirectory("renewal").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private val bridge = embeddedServer(CIO, port = port, host = "127.0.0.1") {
        routing {
            get("/media/{id}/pl/{tok}") { MediaServer.servePlaylist(call, call.parameters["id"]!!, call.parameters["tok"]!!) }
            get("/media/{id}/seg/{tok}") { MediaServer.serveSegment(call, call.parameters["id"]!!, call.parameters["tok"]!!) }
        }
    }
    private val prefs = MediaServer.prefs
    private val asking = TitleLinks.freshLinks
    private val asked = AtomicInteger()

    @BeforeTest fun start() {
        MediaServer.init(dir.path)
        bridge.start(wait = false)
    }

    @AfterTest fun stop() {
        TitleLinks.freshLinks = asking
        MediaServer.updatePrefs(prefs)
        bridge.stop(0, 0); site.stop(); dir.deleteRecursively()
    }

    private fun get(url: String): Pair<Int, String> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.readTimeout = 60_000
        val code = c.responseCode
        return code to (if (code < 400) c.inputStream else c.errorStream)?.use { String(it.readBytes()) }.orEmpty()
    }

    /** Opens the link of [session] as a player does: the addresses of its pieces. */
    private fun open(session: String, label: String, ahead: Int): List<String> {
        MediaServer.updatePrefs(MediaServerPrefs(enabled = true, mode = "all", prefetchSegments = ahead))
        val url = site.link(session)
        val id = MediaServer.register(url, emptyMap())
        val served = "http://127.0.0.1:$port/media/$id/pl/${MediaServer.token(id, url)}.m3u8"
        TitleLinks.note("series", "tt1:1:$session", listOf(StremioStream(url = served, info = StreamInfo(providerName = "Pahenime", linkName = label, quality = 1080))), EmptyCoroutineContext)
        val (code, text) = get(served)
        assertEquals(200, code)
        return text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { URI(served).resolve(it).toString() }
    }

    /** The extension, asked again, gives these links. */
    private fun gives(vararg links: Pair<String, String>) {
        TitleLinks.freshLinks = { asked.incrementAndGet(); links.map { (session, label) -> TitleLinks.Fresh(MediaSource(site.link(session)), "$label|1080") } }
    }

    @Test fun `a stream whose session has ended goes on with a new link`() {
        val pieces = open("a1", "Film 1080p", ahead = 0)
        assertEquals("piece 0.ts of the film", get(pieces[0]).second)
        gives("a2" to "Film 1080p")
        site.dead += "a1"
        // several at once, as a player with a sound and a picture track asks
        val got = (5..12).map { i -> CompletableFuture.supplyAsync { get(pieces[i]) to i } }.map { it.get() }
        for ((answer, i) in got) assertEquals(200 to "piece $i.ts of the film", answer)
        assertEquals(1, asked.get(), "one look-up for all of them")
        assertEquals("piece 20.ts of the film", get(pieces[20]).second)
        assertEquals(1, asked.get())
    }

    @Test fun `the new link is there before the player needs it`() {
        val pieces = open("b1", "Film 1080p", ahead = 5)
        assertEquals(200, get(pieces[0]).first)
        Thread.sleep(500)
        gives("b2" to "Film 1080p")
        site.dead += "b1"
        for (i in 1..PIECES - 1) {
            val t = System.currentTimeMillis()
            assertEquals(200 to "piece $i.ts of the film", get(pieces[i]))
            assertTrue(System.currentTimeMillis() - t < 1_500, "piece $i took ${System.currentTimeMillis() - t} ms")
            Thread.sleep(60)
        }
    }

    @Test fun `another video or quality is not taken for the same one`() {
        val pieces = open("c1", "Film 1080p", ahead = 0)
        assertEquals(200, get(pieces[0]).first)
        site.length["c2"] = "5.0"
        gives("c2" to "Film 1080p", "c3" to "Film 720p")
        site.dead += "c1"
        assertEquals(502, get(pieces[4]).first)
        assertEquals(502, get(pieces[5]).first)
        assertEquals(1, asked.get(), "not asked again at once when it did not help")
    }

    @Test fun `a host that refuses the pieces is not asked for the next ones all the time`() {
        val pieces = open("d1", "Film 1080p", ahead = 10)
        assertEquals(200, get(pieces[0]).first)
        Thread.sleep(500)
        gives()
        site.dead += "d1"
        assertEquals(200, get(pieces[8]).first) // still there from before
        Thread.sleep(5_000)
        assertTrue(site.refused.get() <= 16, "asked ${site.refused.get()} times in vain")
    }

    @Test fun `the extension of a stream that is watched is known`() {
        val pieces = open("e1", "Film 1080p", ahead = 0)
        assertEquals(emptySet(), MediaServer.watchedProviders("series", "tt1:1:e1"))
        assertEquals(200, get(pieces[0]).first)
        assertEquals(setOf("Pahenime"), MediaServer.watchedProviders("series", "tt1:1:e1"))
        assertEquals(emptySet(), MediaServer.watchedProviders("series", "tt1:1:other"))
    }

    @Test fun `the log says whether free proxies take part`() {
        fun note(url: String, hls: Boolean = false, media: Boolean = true) = MediaServer.proxyNote(url, hls, media)
        val on = MediaServerPrefs(enabled = true, freeProxies = true, connections = 8)
        MediaServer.updatePrefs(on.copy(freeProxies = false))
        assertTrue("off" in note("https://a.example.com/x.mkv"))
        MediaServer.updatePrefs(on)
        assertTrue("on for this link" in note("https://a.example.com/x.mkv"))
        assertTrue("not used - this is a stream" in note("https://a.example.com/x.m3u8", hls = true))
        assertTrue("not used - the relay" in note("https://a.example.com/x.mkv", media = false))
        assertTrue("not used - the link is not encrypted" in note("http://a.example.com/x.mkv"))
        assertTrue("not used - the link is on the local network" in note("https://192.168.1.5/x.mkv"))
        MediaServer.updatePrefs(on.copy(connections = 1))
        assertTrue("only 1 connection" in note("https://a.example.com/x.mkv"))
    }

    private companion object { const val PIECES = 24 }
}
