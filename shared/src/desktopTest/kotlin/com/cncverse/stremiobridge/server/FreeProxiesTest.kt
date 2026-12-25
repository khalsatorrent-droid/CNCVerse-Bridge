package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.server.FreeProxies.Px
import com.cncverse.stremiobridge.server.FreeProxies.Verdict
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FreeProxiesTest {
    private val closers = ArrayList<() -> Unit>()

    @BeforeTest fun clean() = FreeProxies.resetForTest()

    @AfterTest fun close() {
        closers.reversed().forEach { runCatching { it() } }
        FreeProxies.fetchForTest = null
        FreeProxies.resetForTest()
    }

    // ── the list ─────────────────────────────────────────────────────────────

    @Test
    fun `only real public addresses are taken from the list`() {
        val got = FreeProxies.parse(
            "8.8.4.4:8080\r\n# comment\n\n1.2.3.4:80\n1.2.3.4:80\nhttp://5.6.7.8:3128\n" +
                "192.168.1.1:80\n10.0.0.1:8080\n127.0.0.1:8080\n172.20.1.1:80\n169.254.1.1:80\n100.64.0.1:80\n224.0.0.1:80\n" +
                "300.1.1.1:80\n1.2.3.4:99999\n1.2.3.4\nevil.example:80\n<html>", false,
        ).map { it.key }
        assertEquals(listOf("8.8.4.4:8080", "1.2.3.4:80", "5.6.7.8:3128"), got)
    }

    @Test
    fun `the list is asked again after half an hour, or sooner when it runs out`() {
        val long = (1..100).joinToString("\n") { "20.0.0.$it:8080" }
        var asked = 0
        FreeProxies.fetchForTest = { asked++; if (it.endsWith("https.txt")) "30.0.0.1:443" else long }
        val t = 1_000_000_000L
        val min = 60_000L
        FreeProxies.refreshIfDue(t)
        assertEquals(2, asked)
        assertEquals(101, FreeProxies.counts().second)
        FreeProxies.refreshIfDue(t + 20 * min)
        assertEquals(2, asked, "still fresh and plenty left")
        FreeProxies.refreshIfDue(t + 31 * min)
        assertEquals(4, asked)
        // most of them used up: not before 5 minutes have passed, but well before the half hour
        repeat(80) { assertNotNull(FreeProxies.take("h", t + 32 * min)).also { p -> FreeProxies.give(p, "h", Verdict.DEAD, t + 32 * min) } }
        assertFalse(FreeProxies.isDue(t + 33 * min))
        assertTrue(FreeProxies.isDue(t + 37 * min))
        FreeProxies.refreshIfDue(t + 37 * min)
        assertEquals(6, asked)
        assertEquals(21, FreeProxies.counts().second, "the dead ones rest for half an hour, on the list or not")
        FreeProxies.refreshIfDue(t + 70 * min)
        assertEquals(101, FreeProxies.counts().second, "then they get another chance")
    }

    @Test
    fun `a list that cannot be reached is asked for again a minute later, and the mirror is used`() {
        val asked = ArrayList<String>()
        FreeProxies.fetchForTest = { asked.add(it); null }
        FreeProxies.refreshIfDue(1_000_000_000L)
        assertEquals(4, asked.size, "two lists, each at its source and at the mirror")
        assertFalse(FreeProxies.isDue(1_000_030_000L))
        assertTrue(FreeProxies.isDue(1_000_061_000L))
    }

    @Test
    fun `every connection gets a proxy of its own and good ones are used again`() {
        FreeProxies.offer(listOf(Px("20.0.0.1", 80, false), Px("20.0.0.2", 8080, false), Px("20.0.0.3", 8443, true)))
        val a = assertNotNull(FreeProxies.take("h")); val b = assertNotNull(FreeProxies.take("h")); val c = assertNotNull(FreeProxies.take("h"))
        assertEquals(listOf("20.0.0.3:8443", "20.0.0.2:8080", "20.0.0.1:80"), listOf(a.key, b.key, c.key), "the https list first, port 80 last")
        assertNull(FreeProxies.take("h"))
        a.speed = 1e6; b.speed = 2e6
        FreeProxies.give(a, "h", Verdict.GOOD); FreeProxies.give(b, "h", Verdict.GOOD); FreeProxies.give(c, "h", Verdict.DEAD)
        assertEquals(b.key, FreeProxies.take("h")?.key, "the fastest known one")
        assertEquals(a.key, FreeProxies.take("h")?.key)
        assertNull(FreeProxies.take("h"))
        // refused by one host: still good for another
        FreeProxies.give(b, "h", Verdict.REFUSED)
        assertFalse(FreeProxies.hasAny("h"))
        assertEquals(b.key, FreeProxies.take("other")?.key)
    }

    @Test
    fun `proxies that worked are remembered over a restart`() {
        val dir = tempDir()
        FreeProxies.init(dir)
        val a = Px("20.0.0.1", 8080, false); val b = Px("20.0.0.2", 8443, true); val c = Px("20.0.0.3", 80, false)
        a.speed = 5e5; b.speed = 9e5 // c never delivered anything
        listOf(a, b, c).forEach { FreeProxies.give(it, "h", Verdict.GOOD) }
        FreeProxies.save()
        FreeProxies.resetForTest()
        assertFalse(FreeProxies.hasAny("h"))
        FreeProxies.init(dir)
        val first = assertNotNull(FreeProxies.take("h"))
        assertEquals("20.0.0.2:8443", first.key)
        assertTrue(first.tls && first.speed == 9e5)
        assertEquals("20.0.0.1:8080", FreeProxies.take("h")?.key)
        assertNull(FreeProxies.take("h"))
    }

    @Test
    fun `the list is gone through quickly and only those that take a connection are tried`() {
        // silent: the queue is full, a connection to it is never answered
        val silent = ServerSocket(0, 1, InetAddress.getByName("0.0.0.0")); closers += { silent.close() }
        val fill = (1..3).map { Socket().also { s -> runCatching { s.connect(InetSocketAddress("127.0.0.1", silent.localPort), 100) } } }; closers += { fill.forEach { it.close() } }
        val there = (1..6).map { ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { s -> closers += { s.close() } } }
        val list = (1..150).map { Px("127.7.0.$it", silent.localPort, false) } + there.map { Px("127.0.0.1", it.localPort, false) }
        FreeProxies.offer(list.shuffled())
        val t = System.currentTimeMillis()
        FreeProxies.sweep()
        val took = System.currentTimeMillis() - t
        assertTrue(took < 10_000, "150 silent ones, 2 s each, took $took ms")
        assertEquals(there.map { "127.0.0.1:${it.localPort}" }.toSet(), generateSequence { FreeProxies.take("h") }.map { it.key }.toSet())
        assertFalse(FreeProxies.hasAny("h")); assertFalse(FreeProxies.sweepDue())
    }

    @Test
    fun `when all places are taken only faster or unknown ones are handed out`() {
        val slow = Px("20.0.0.1", 8080, false); val quick = Px("20.0.0.2", 8080, false); val new = Px("20.0.0.3", 8080, false)
        slow.speed = 1e5; quick.speed = 9e5
        listOf(slow, quick, new).forEach { FreeProxies.give(it, "h", Verdict.GOOD) }
        assertEquals(2, FreeProxies.atHand("h", 2e5)); assertEquals(3, FreeProxies.atHand("h"))
        assertEquals(setOf(quick.key, new.key), generateSequence { FreeProxies.take("h", faster = 2e5) }.map { it.key }.toSet())
        assertEquals(slow.key, FreeProxies.take("h")?.key)
    }

    // ── the decisions ────────────────────────────────────────────────────────

    @Test
    fun `slow proxies make room for clearly faster ones, those with 4 Mbit a second stay`() {
        assertTrue(LanePlan.isBetter(300_000.0, 200_000.0)); assertFalse(LanePlan.isBetter(230_000.0, 200_000.0))
        assertFalse(LanePlan.isBetter(3_000_000.0, 500_000.0))
        val mb = 1024L * 1024
        assertTrue(LanePlan.nearPiece(400_000.0, 0, 1.6e6, 2_000) <= 800_000, "the very next part is small")
        assertTrue(LanePlan.nearPiece(400_000.0, 4 * mb, 1.6e6, 2_000) >= 2_400_000, "after two seconds of waiting six of work")
        assertTrue(LanePlan.pieceSize(400_000.0, 3_000) in 4_800_000L..5_600_000L); assertEquals(mb / 2, LanePlan.pieceSize(0.0, 3_000))
    }

    @Test
    fun `one connection always stays direct`() {
        assertEquals(7, LanePlan.lanes(8))
        assertEquals(1, LanePlan.lanes(2))
        assertEquals(0, LanePlan.lanes(1))
    }

    @Test
    fun `only links without special headers qualify`() {
        assertFalse(LanePlan.specialHeaders(emptyMap()))
        assertFalse(LanePlan.specialHeaders(mapOf("User-Agent" to "x", "Accept" to "*/*", "X-Cnc-Pin-Height" to "720")))
        assertTrue(LanePlan.specialHeaders(mapOf("Referer" to "https://a.example/")))
        assertTrue(LanePlan.specialHeaders(mapOf("Cookie" to "a=b")))
    }

    @Test
    fun `it is off unless switched on`() = assertFalse(MediaServerPrefs().freeProxies)

    @Test
    fun `with the option on a file without headers is served here in every mode`() {
        val before = MediaServer.prefs
        val dir = tempDir()
        try {
            MediaServer.init(dir.path)
            val s = com.cncverse.stremiobridge.model.StremioStream(url = "https://files.example.com/movie.mkv")
            for (mode in listOf("headers", "hls")) {
                MediaServer.updatePrefs(MediaServerPrefs(enabled = true, mode = mode))
                assertEquals(s.url, MediaServer.rewrite(s, "http://b").url, mode)
                MediaServer.updatePrefs(MediaServerPrefs(enabled = true, mode = mode, freeProxies = true))
                assertTrue(MediaServer.rewrite(s, "http://b").url!!.startsWith("http://b/media/"), mode)
                val plain = s.copy(url = "http://files.example.com/movie.mkv")
                assertEquals(plain.url, MediaServer.rewrite(plain, "http://b").url, "unencrypted links never go through a proxy")
            }
        } finally { MediaServer.updatePrefs(before) }
    }

    // ── real connections, on this machine ────────────────────────────────────

    @Test
    fun `a proxy has to deliver the very same file`() = withCertificate { tls ->
        val host = FileHost(tls, 4_000_000, 50_000_000)
        val plain = proxy("127.0.0.2", null)
        val secure = proxy("127.0.0.3", tls)
        val req = okhttp3.Request.Builder().url(host.url).header("Range", "bytes=1000-66535").build()
        val right = ByteArray(65_536) { byteAt(1000L + it) }
        val secureLane = Px("127.0.0.1", secure.port, true)
        assertEquals(Verdict.GOOD, FreeProxies.check(secureLane, req, host.size, right))
        assertTrue(secureLane.tls)
        assertEquals(Verdict.GOOD, FreeProxies.check(Px("127.0.0.1", plain.port, false), req, host.size, right))
        // listed as "https" but only speaks plain CONNECT: noticed, and remembered
        // (another one: a connection that is still open to the first would simply be used again)
        val mislabelled = Px("127.0.0.1", proxy("127.0.0.4", null).port, true)
        assertEquals(Verdict.GOOD, FreeProxies.check(mislabelled, req, host.size, right))
        assertFalse(mislabelled.tls)
        assertEquals(setOf("127.0.0.2", "127.0.0.3", "127.0.0.4"), host.served.keys.toSet(), "the host sees the proxies' addresses")

        assertEquals(Verdict.REFUSED, FreeProxies.check(Px("127.0.0.1", plain.port, false), req, host.size, ByteArray(65_536)), "other bytes")
        assertEquals(Verdict.REFUSED, FreeProxies.check(Px("127.0.0.1", plain.port, false), req, host.size + 1, right), "another size")
        host.onlyFor = "127.0.0.1"
        assertEquals(Verdict.REFUSED, FreeProxies.check(Px("127.0.0.1", plain.port, false), req, host.size, right), "a link tied to one address")
        val nobody = ServerSocket(0).use { it.localPort }
        assertEquals(Verdict.DEAD, FreeProxies.check(Px("127.0.0.1", nobody, false), req, host.size, right))
        assertEquals(Verdict.DEAD, FreeProxies.check(Px("127.0.0.1", host.port, false), req, host.size, right), "not a proxy at all")
    }

    @Test
    fun `a throttled file is read ahead over several proxies from the start while one connection stays direct`() = withCertificate { tls ->
        // every address gets 1 MB/s, however many connections it opens
        val host = FileHost(tls, 1_000_000, 160_000_000)
        val proxies = listOf(proxy("127.0.0.2", null), proxy("127.0.0.3", tls), proxy("127.0.0.4", null))
        playing(host, proxies, connections = 4) { player, base ->
            var first = 0L
            player.watch(90_000) {
                if (first == 0L && MediaServer.proxiedBytes.get() > base) first = System.currentTimeMillis() - player.startedAt
                MediaServer.proxiedBytes.get() - base >= 30_000_000 && player.pos >= 8_000_000
            }
            val got = MediaServer.proxiedBytes.get() - base
            assertTrue(got >= 30_000_000, "only $got bytes came through the proxies; the host served ${host.served}")
            assertTrue(first in 1..12_000, "the proxies work from the start of the video, not after $first ms")
            assertTrue(listOf("127.0.0.2", "127.0.0.3", "127.0.0.4").all { (host.served[it]?.get() ?: 0L) > 1_000_000 }, "each proxy works: ${host.served}")
            assertTrue((host.served["127.0.0.1"]?.get() ?: 0L) > 5_000_000, "and one connection stays direct: ${host.served}")
            assertFalse(MediaServer.proxiesUseless.containsKey("127.0.0.1"))

            // what the proxies brought (12 MB on from the player, and more) is on disk and right
            val from = player.pos + 12_000_000
            assertEquals(from + 8_000_000, Player(player.url, from, from + 7_999_999).also { it.watch(60_000, bytesPerMs = 1_000_000) { false } }.pos)
        }
    }

    @Test
    fun `where direct connections are faster the proxies leave again`() = withCertificate { tls ->
        // 0.7 MB/s for each connection, wherever it comes from - and proxies that manage 0.1
        val host = FileHost(tls, 700_000, 600_000_000, perConnection = true)
        val proxies = listOf(proxy("127.0.0.2", null, 100_000), proxy("127.0.0.3", null, 100_000), proxy("127.0.0.4", null, 100_000))
        playing(host, proxies, connections = 4) { player, base ->
            player.watch(90_000, bytesPerMs = 200) { MediaServer.proxiesUseless.containsKey("127.0.0.1") }
            assertTrue(MediaServer.proxiesUseless.containsKey("127.0.0.1"), "still at it; the host served ${host.served}")
            assertTrue(MediaServer.proxiedBytes.get() > base, "they were given a try")
            player.watch(3_000, bytesPerMs = 200) { false }
            val proxied = MediaServer.proxiedBytes.get()
            // (connections, not speed: the build machine is busy with other things meanwhile)
            var samples = 0; var open = 0
            player.watch(6_000, bytesPerMs = 200) { samples++; open += host.active["127.0.0.1"]?.get() ?: 0; false }
            assertEquals(proxied, MediaServer.proxiedBytes.get(), "nothing goes through them any more")
            assertTrue(open >= samples * 2.5, "all 4 direct connections are back, not ${open.toDouble() / samples}")
        }
    }

    @Test
    fun `a player that opens the start, the end and then the middle gets all of it`() = withCertificate { tls ->
        val host = FileHost(tls, 1_000_000, 160_000_000)
        val proxies = listOf(proxy("127.0.0.2", null), proxy("127.0.0.3", null), proxy("127.0.0.4", null))
        playing(host, proxies, connections = 4) { player, _ ->
            // how players open an .mkv: a look at the start, the index at the end, then on from where the viewer left off
            player.watch(20_000, bytesPerMs = 100_000) { player.pos >= 1_500_000 }
            player.close()
            val end = Player(player.url, host.size - 300_000, null)
            end.use { it.watch(30_000, bytesPerMs = 100_000) { false } }
            assertEquals(host.size, end.pos, "the index at the end of the file")
            assertTrue(System.currentTimeMillis() - end.startedAt < 15_000, "it took ${System.currentTimeMillis() - end.startedAt} ms")
            Player(player.url, 40_000_000, null).use {
                it.watch(25_000) { false }
                assertTrue(it.pos >= 45_000_000, "played only ${it.pos - 40_000_000} bytes in 25 s; the host served ${host.served}")
            }
        }
    }

    @Test
    fun `the end of the file can be read while the connection at the start is still open`() = withCertificate { tls ->
        // bigger than the read-ahead window, so that the end is "too far ahead" as seen from the start
        val host = FileHost(tls, 1_000_000, 900_000_000)
        val proxies = listOf(proxy("127.0.0.2", null), proxy("127.0.0.3", null), proxy("127.0.0.4", null))
        playing(host, proxies, connections = 4) { player, _ ->
            player.watch(20_000, bytesPerMs = 100_000) { player.pos >= 500_000 }
            val end = Player(player.url, host.size - 300_000, null, patience = 25_000)
            end.use { it.watch(30_000, bytesPerMs = 100_000) { false } }
            assertEquals(host.size, end.pos, "the index at the end of the file")
            val from = player.pos
            player.watch(25_000) { false }
            assertTrue(player.pos - from >= 5_000_000, "played only ${player.pos - from} bytes in 25 s; the host served ${host.served}")
        }
    }

    @Test
    fun `what the player needs next is always fetched, however slow the host and fast the proxies`() = withCertificate { tls ->
        // so slow that the direct connections keep giving up pieces, while the proxies fill the rest of the window in no time
        val host = FileHost(tls, 3_000_000, 120_000_000)
        host.rates["127.0.0.1"] = 600_000
        val proxies = listOf(proxy("127.0.0.2", null), proxy("127.0.0.3", null), proxy("127.0.0.4", null), proxy("127.0.0.5", null))
        playing(host, proxies, connections = 8) { player, _ ->
            player.watch(70_000, bytesPerMs = 300) { false }
            assertTrue(player.pos >= 12_000_000, "played only ${player.pos} bytes in 70 s; the host served ${host.served}")
        }
    }

    @Test
    fun `a connection the player left open does not hold the read-ahead back`() = withCertificate { tls ->
        // 0.5 MB/s for each connection: only all four together are fast enough
        val host = FileHost(tls, 500_000, 400_000_000, perConnection = true)
        MediaServer.windowForTest = 24_000_000
        try {
            playing(host, emptyList(), connections = 4) { player, _ ->
                // this one stops reading, but stays open...
                player.watch(20_000, bytesPerMs = 100_000) { player.pos >= 2_000_000 }
                // ...while the player goes on elsewhere, in short requests one after the other
                var pos = 100_000_000L
                val end = System.currentTimeMillis() + 50_000
                while (System.currentTimeMillis() < end) {
                    val to = pos + 4_000_000
                    Player(player.url, pos, to - 1).use { it.watch(30_000, bytesPerMs = 1_500) { false }; pos = it.pos }
                }
                val got = pos - 100_000_000L
                assertTrue(got >= 36_000_000, "only $got bytes in 50 s")
            }
        } finally { MediaServer.windowForTest = 0L }
    }

    @Test
    fun `the video that was left stops loading when another one plays`() = withCertificate { tls ->
        val first = FileHost(tls, 1_000_000, 400_000_000)
        val second = FileHost(tls, 1_000_000, 400_000_000)
        playing(first, emptyList(), connections = 4) { player, _ ->
            player.watch(4_000) { false }
            player.close()
            val id = MediaServer.register(second.url, emptyMap())
            Player(player.url.substringBefore("/media/") + "/media/$id/file/movie.mkv", 0, null).use {
                it.watch(28_000) { false }
                val before = first.served.values.sumOf { n -> n.get() }
                it.watch(6_000) { false }
                val more = first.served.values.sumOf { n -> n.get() } - before
                assertTrue(more < 200_000, "the first video still loaded $more bytes while the second one played")
                assertTrue(it.pos >= 10_000_000, "the second one played only ${it.pos} bytes")
            }
        }
    }

    @Test
    fun `playback starts soon on a slow host, also from the middle`() = withCertificate { tls ->
        // like pixeldrain: 0.5 MB/s for this address in all, and a second until the first byte
        val host = FileHost(tls, 1_500_000, 400_000_000)
        host.rates["127.0.0.1"] = 500_000
        host.firstByteMs = 1_000
        playing(host, (2..5).map { proxy("127.0.0.$it", null) }, connections = 8) { player, _ ->
            player.watch(20_000, bytesPerMs = 100_000) { player.pos >= 300_000 }
            player.close()
            val head = System.currentTimeMillis() - player.startedAt
            Player(player.url, host.size - 200_000, null).use { it.watch(30_000, bytesPerMs = 100_000) { false } }
            val asked = System.currentTimeMillis()
            val index = asked - player.startedAt - head
            Player(player.url, 60_000_000, null).use { it.watch(60_000, bytesPerMs = 100_000) { it.pos >= 65_000_000 } }
            val all = System.currentTimeMillis() - player.startedAt
            val said = "start $head ms, index $index ms, 5 MB from the middle ${System.currentTimeMillis() - asked} ms, $all ms in all; the host served ${host.served}"
            assertTrue(player.firstBytes < 4_000, "the first bytes after ${player.firstBytes} ms; $said")
            assertTrue(all < 11_000, said)
        }
    }

    @Test
    fun `every one of several quick skips is followed at once`() = withCertificate { tls ->
        val host = FileHost(tls, 1_500_000, 900_000_000)
        host.rates["127.0.0.1"] = 500_000
        host.firstByteMs = 500
        playing(host, (2..5).map { proxy("127.0.0.$it", null) }, connections = 8) { player, _ ->
            player.watch(20_000, bytesPerMs = 100_000) { player.pos >= 1_500_000 }
            player.close()
            for (at in listOf(200_000_000L, 350_000_000L, 500_000_000L, 650_000_000L)) {
                Player(player.url, at, null).use { it.watch(20_000, bytesPerMs = 100_000) { it.pos >= at + 300_000 }
                    assertTrue(it.firstBytes < 4_000, "${it.firstBytes} ms after the skip to $at") }
            }
        }
    }

    @Test
    fun `a host that takes few connections does not set off a new search`() = withCertificate { tls ->
        val host = FileHost(tls, 400_000, 200_000_000, perConnection = true)
        host.mostAtOnce = 3
        var asked = 0
        val old = TitleLinks.freshLinks
        TitleLinks.freshLinks = { asked++; emptyList() }
        try {
            playing(host, emptyList(), connections = 8) { player, _ ->
                val s = com.cncverse.stremiobridge.model.StremioStream(url = player.url, info = com.cncverse.stremiobridge.model.StreamInfo(providerName = "X"))
                TitleLinks.note("movie", "tt1", listOf(s), kotlin.coroutines.EmptyCoroutineContext)
                player.watch(40_000) { false }
                assertTrue(host.refused.get() > 0, "it did refuse some")
                assertEquals(0, asked, "the link works: only one connection too many was refused")
                assertTrue(host.refused.get() < 40, "asked ${host.refused.get()} times in vain")
                assertTrue(player.pos >= 10_000_000, "played only ${player.pos}")
            }
        } finally { TitleLinks.freshLinks = old }
    }

    @Test
    fun `running out of proxies does not start threads without end`() = withCertificate { tls ->
        val host = FileHost(tls, 400_000, 200_000_000, perConnection = true)
        // (one proxy in the list, and it takes no connection: whoever looks after it finds nothing and ends at once)
        playing(host, emptyList(), connections = 8) { player, _ ->
            val before = Thread(null, {}, "count").id
            player.watch(5_000) { false }
            val started = Thread(null, {}, "count").id - before
            assertTrue(started < 2_000, "$started threads started in 5 s")
        }
    }

    @Test
    fun `the refresh button is not one of the title's links`() {
        val video = com.cncverse.stremiobridge.model.StremioStream(url = "https://files.example.com/a.mkv")
        val button = com.cncverse.stremiobridge.model.StremioStream(url = "http://192.168.1.2:8080/refresh/series/tt12004706%3A5%3A7")
        TitleLinks.note("series", "tt12004706:5:7", listOf(button, video), kotlin.coroutines.EmptyCoroutineContext)
        val ref = TitleLinks.Ref("series", "tt12004706:5:7", null, kotlin.coroutines.EmptyCoroutineContext)
        assertEquals(listOf(video.url), TitleLinks.siblings(ref, "").map { it.src.url })
    }

    @Test
    fun `two places stay with direct connections until some proxies are fast`() {
        assertEquals(9, LanePlan.room(11, 0)); assertEquals(9, LanePlan.room(11, 2)); assertEquals(11, LanePlan.room(11, 3))
        assertEquals(1, LanePlan.room(1, 0)); assertEquals(2, LanePlan.room(2, 0)); assertEquals(0, LanePlan.room(0, 0))
    }

    @Test
    fun `the read-ahead is what the setting says`() {
        val before = MediaServer.prefs
        try {
            for ((set, mb) in listOf(128 to 128L, 512 to 512L, 5 to 32L, 0 to 0L)) {
                MediaServer.updatePrefs(before.copy(readAheadMb = set))
                assertEquals(mb * 1024 * 1024, MediaServer.aheadBytes(), "$set MB")
            }
        } finally { MediaServer.updatePrefs(before) }
    }

    /** Plays the file of [host] through the media server, with the option on. [block] gets the player and what was proxied before. */
    private fun playing(host: FileHost, proxies: List<ToyProxy>, connections: Int, block: (Player, Long) -> Unit) {
        val before = MediaServer.prefs
        val dead = ServerSocket(0).use { it.localPort }
        FreeProxies.fetchForTest = { "" }
        FreeProxies.offer(proxies.map { Px("127.0.0.1", it.port, it.secure) } + Px("127.0.0.1", dead, false))
        MediaServer.proxiesForLocalTest = true
        MediaServer.forgetHostsForTest()
        MediaServer.init(tempDir().path)
        MediaServer.updatePrefs(MediaServerPrefs(enabled = true, mode = "all", connections = connections, freeProxies = true))
        val port = ServerSocket(0).use { it.localPort }
        val bridge = embeddedServer(CIO, port = port, host = "127.0.0.1") {
            routing { get("/media/{id}/file/{name}") { MediaServer.serveFile(call, call.parameters["id"]!!, call.parameters["name"]!!) } }
        }.start(wait = false)
        closers += { bridge.stop(0, 0) }
        try {
            val id = MediaServer.register(host.url, emptyMap())
            val base = MediaServer.proxiedBytes.get()
            Player("http://127.0.0.1:$port/media/$id/file/movie.mkv", 0, null).use { block(it, base) }
        } finally {
            MediaServer.updatePrefs(before.copy(freeProxies = false))
            MediaServer.proxiesForLocalTest = false
            MediaServer.forgetHostsForTest()
            // switched off, every proxied connection ends by itself (and gives its proxy back, which must not land in the next test)
            val t = System.currentTimeMillis()
            while (Thread.getAllStackTraces().keys.any { it.name.startsWith("media-px") } && System.currentTimeMillis() - t < 20_000) Thread.sleep(100)
            assertTrue(System.currentTimeMillis() - t < 20_000, "proxied connections still running after the option was switched off: " +
                Thread.getAllStackTraces().filterKeys { it.name.startsWith("media-px") }.entries.joinToString("; ") { (th, st) -> th.name + " in " + st.take(14).joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber } })
        }
    }

    /** Reads like a player and checks every byte. */
    private class Player(val url: String, from: Long, to: Long?, patience: Int = 30_000) : java.io.Closeable {
        val startedAt = System.currentTimeMillis()
        /** ms until the first bytes came. */
        var firstBytes = 0L
        var pos = from
        private val conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            readTimeout = patience
            setRequestProperty("Range", "bytes=$from-${to ?: ""}")
        }
        private val input = run { assertEquals(206, conn.responseCode); conn.inputStream }
        private val buf = ByteArray(50_000)

        /** Plays on (0.4 MB/s unless told otherwise) until [done], the end of the answer, or [ms] have passed. */
        fun watch(ms: Long, bytesPerMs: Long = 400, done: () -> Boolean) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end && !done()) {
                val n = input.read(buf)
                if (n < 0) return
                for (i in 0 until n) if (buf[i] != byteAt(pos + i)) throw AssertionError("wrong byte at ${pos + i}")
                if (firstBytes == 0L) firstBytes = System.currentTimeMillis() - startedAt
                pos += n
                Thread.sleep(n / bytesPerMs)
            }
        }

        override fun close() { runCatching { input.close() }; conn.disconnect() }
    }

    // ── toy servers ──────────────────────────────────────────────────────────

    private fun tempDir(): File = kotlin.io.path.createTempDirectory("free-proxies").toFile().also { d -> closers += { d.deleteRecursively() } }

    /** Runs [block] with a certificate for 127.0.0.1 that this process trusts meanwhile (as it would a real host's). */
    private fun withCertificate(block: (SSLContext) -> Unit) {
        val (ctx, trust) = certificate
        val names = listOf("javax.net.ssl.trustStore", "javax.net.ssl.trustStoreType", "javax.net.ssl.trustStorePassword")
        val old = names.map { System.getProperty(it) }
        listOf(trust.path, "PKCS12", "secret").forEachIndexed { i, v -> System.setProperty(names[i], v) }
        try { block(ctx) } finally { names.forEachIndexed { i, n -> old[i]?.let { System.setProperty(n, it) } ?: System.clearProperty(n) } }
    }

    /** A file host that gives every address [rate] bytes per second in all, or every single connection when [perConnection]. */
    private inner class FileHost(tls: SSLContext, private val rate: Long, val size: Long, private val perConnection: Boolean = false) {
        val served = ConcurrentHashMap<String, AtomicLong>()
        /** Answers being sent to each address right now. */
        val active = ConcurrentHashMap<String, AtomicInteger>()
        private val nextAt = ConcurrentHashMap<String, AtomicLong>()
        @Volatile var onlyFor: String? = null
        /** Every answer keeps the caller waiting this long; more answers than this at once to one address are refused (403). */
        @Volatile var firstByteMs = 0L
        @Volatile var mostAtOnce = Int.MAX_VALUE
        val refused = AtomicInteger()
        /** Addresses with a rate of their own. */
        val rates = ConcurrentHashMap<String, Long>()
        private val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50)
        private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        val port get() = server.address.port
        val url get() = "https://127.0.0.1:$port/movie.mkv"

        init {
            server.httpsConfigurator = HttpsConfigurator(tls)
            server.executor = pool
            server.createContext("/") { ex ->
                val now = active.getOrPut(ex.remoteAddress.address.hostAddress) { AtomicInteger() }
                now.incrementAndGet()
                try { runCatching { answer(ex) } } finally { now.decrementAndGet() }
                runCatching { ex.close() }
            }
            server.start()
            closers += { server.stop(0); pool.shutdownNow() }
        }

        private fun answer(ex: HttpExchange) {
            val who = ex.remoteAddress.address.hostAddress
            if (onlyFor != null && onlyFor != who) { ex.sendResponseHeaders(403, -1); return }
            if ((active[who]?.get() ?: 0) > mostAtOnce) { refused.incrementAndGet(); ex.sendResponseHeaders(403, -1); return }
            if (firstByteMs > 0) Thread.sleep(firstByteMs)
            val m = Regex("bytes=(\\d+)-(\\d*)").matchEntire(ex.requestHeaders.getFirst("Range") ?: "bytes=0-")!!
            val from = m.groupValues[1].toLong()
            val to = m.groupValues[2].toLongOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
            ex.responseHeaders.add("Content-Range", "bytes $from-$to/$size")
            ex.responseHeaders.add("Content-Type", "video/x-matroska")
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.sendResponseHeaders(206, to - from + 1)
            if (ex.requestMethod == "HEAD") return
            val clock = nextAt.getOrPut(if (perConnection) "$who:${ex.remoteAddress.port}" else who) { AtomicLong(0) }
            val count = served.getOrPut(who) { AtomicLong(0) }
            var off = from
            val b = ByteArray(16_384)
            while (off <= to) {
                val n = minOf(b.size.toLong(), to - off + 1).toInt()
                for (i in 0 until n) b[i] = byteAt(off + i)
                // this address's turn
                val step = n * 1_000_000_000L / (rates[who] ?: rate)
                val now = System.nanoTime()
                val at = clock.updateAndGet { maxOf(it, now) + step }
                val wait = (at - now) / 1_000_000
                if (wait > 0) Thread.sleep(wait)
                ex.responseBody.write(b, 0, n); ex.responseBody.flush()
                count.addAndGet(n.toLong())
                off += n
            }
        }
    }

    private companion object {
        fun byteAt(o: Long): Byte = ((o * 1_103_515_245L + 12_345L) ushr 16).toByte()

        /** One for all tests: the proxies' shared client reads what this process trusts only once. */
        val certificate: Pair<SSLContext, File> by lazy {
            val dir = kotlin.io.path.createTempDirectory("free-proxies-tls").toFile().also { it.deleteOnExit() }
            val ks = File(dir, "k.p12").also { it.deleteOnExit() }
            val made = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=127.0.0.1", "-ext", "san=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.path, "-storepass", "secret",
            ).redirectErrorStream(true).start()
            val said = made.inputStream.bufferedReader().readText()
            assertEquals(0, made.waitFor(), said)
            val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "secret".toCharArray()) } }
            val trust = File(dir, "t.p12").also { it.deleteOnExit() }
            KeyStore.getInstance("PKCS12").apply {
                load(null, null); setCertificateEntry("t", store.getCertificate("t")); trust.outputStream().use { store(it, "secret".toCharArray()) }
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "secret".toCharArray()) }
            SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) } to trust
        }
    }

    private class ToyProxy(val port: Int, val secure: Boolean, val tunnels: AtomicInteger)

    /** A CONNECT proxy whose connections come from [address] (Linux answers on all of 127.x.x.x); [tls]: spoken to over TLS; at most [rate] bytes per second. */
    private fun proxy(address: String, tls: SSLContext?, rate: Long = Long.MAX_VALUE): ToyProxy {
        val loop = InetAddress.getByName("127.0.0.1")
        val ss: ServerSocket = tls?.serverSocketFactory?.createServerSocket(0, 50, loop) ?: ServerSocket(0, 50, loop)
        val made = ToyProxy(ss.localPort, tls != null, AtomicInteger())
        closers += { ss.close() }
        fun daemon(work: () -> Unit) = Thread { runCatching(work) }.apply { isDaemon = true; start() }
        daemon {
            while (true) {
                val c = ss.accept()
                daemon {
                    c.use {
                        val input = c.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) { val k = input.read(); if (k < 0 || head.length > 8_000) return@use; head.append(k.toChar()) }
                        val to = Regex("^CONNECT ([^:]+):(\\d+) ").find(head) ?: return@use
                        Socket(to.groupValues[1], to.groupValues[2].toInt(), InetAddress.getByName(address), 0).use { far ->
                            made.tunnels.incrementAndGet()
                            c.getOutputStream().apply { write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()); flush() }
                            daemon { try { input.copyTo(far.getOutputStream()) } finally { far.close() } }
                            val b = ByteArray(8_192)
                            while (true) {
                                val k = far.getInputStream().read(b); if (k < 0) break
                                c.getOutputStream().write(b, 0, k)
                                if (rate < Long.MAX_VALUE) Thread.sleep(k * 1000L / rate)
                            }
                        }
                    }
                }
            }
        }
        return made
    }
}
