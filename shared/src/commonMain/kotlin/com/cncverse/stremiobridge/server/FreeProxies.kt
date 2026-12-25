package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.ServerState
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Free public proxies for the media server's read-ahead (Settings -> Media server -> "Free proxies for slow hosts").
 *
 * A host that gives every address only so much speed (fsl, pixeldrain...) gives each proxy its own share. Most free proxies are
 * dead, slow or gone within the hour, so nothing here trusts the list: every proxy has to deliver a piece of the very file that
 * is being played, byte for byte, before it gets any work ([check]), and is dropped the moment it stops being useful.
 *
 * What a proxy can see: this device's address and the name of the file host. The link, the request and the video travel inside
 * TLS from this device to the file host, whose certificate is checked as always, so a proxy can neither read nor change them.
 */
internal object FreeProxies {

    /** One proxy. [tls]: it is spoken to over TLS itself (the "https" list), else in the clear (it only sees CONNECT host:443). */
    class Px(val host: String, val port: Int, @Volatile var tls: Boolean) {
        val key = "$host:$port"
        /** Bytes per second it last delivered (0 = no work done yet). */
        @Volatile var speed = 0.0
        /** How long it takes until the first byte (ms), 0 = not known. */
        @Volatile var wait = 0L
        override fun toString() = key
    }

    enum class Verdict {
        /** Works: kept at hand for the next connection. */
        GOOD,
        /** Does not connect, breaks the connection, or is not a proxy at all. */
        DEAD,
        /** Works, but too slowly to help. */
        SLOW,
        /** Works, but the file host does not give it this file (blocked address, a link bound to the address that asked for it...). */
        REFUSED,
    }

    private const val REPO = "iplocate/free-proxy-list"
    private class Listing(val file: String, val tls: Boolean) {
        /** GitHub first; its mirror only when GitHub cannot be reached (the mirror can be hours behind). */
        val urls = listOf(
            "https://raw.githubusercontent.com/$REPO/main/protocols/$file",
            "https://cdn.jsdelivr.net/gh/$REPO@main/protocols/$file",
        )
        @Volatile var etag: String? = null
        @Volatile var last: List<Px> = emptyList()
    }
    /** https.txt is asked first. It is short (a dozen or so), so http.txt - which can tunnel TLS as well - fills up the rest. */
    private val listings = listOf(Listing("https.txt", true), Listing("http.txt", false))

    /** The list is made anew every 30 minutes at its source. */
    private const val LIST_MAX_AGE_MS = 30 * 60_000L
    /** Running out of untried proxies: asked again this soon already. */
    private const val LIST_MIN_AGE_MS = 5 * 60_000L
    private const val LIST_RETRY_MS = 60_000L
    private const val LOW_WATER = 40
    private const val MAX_LIST_BYTES = 2 * 1024 * 1024

    private const val DEAD_REST_MS = 30 * 60_000L
    private const val SLOW_REST_MS = 15 * 60_000L
    private const val REFUSED_REST_MS = 20 * 60_000L

    private const val CONNECT_S = 4L
    private const val READ_S = 6L

    // everything below is guarded by [lock]
    private val lock = Any()
    private val untried = java.util.ArrayDeque<Px>()
    /** Took a connection a moment ago (see [sweep]), nearest first: these are asked for the file next. */
    private val reachable = ArrayList<Px>()
    private val good = ArrayList<Px>()
    private val busy = HashSet<String>()
    /** proxy (or "file host|proxy") -> not before */
    private val resting = HashMap<String, Long>()
    private var listAt = 0L
    private var triedAt = 0L

    private val refreshing = AtomicBoolean(false)

    /** Replaces the download of a list in tests: url -> text, or null when it cannot be reached. */
    @Volatile internal var fetchForTest: ((String) -> String?)? = null

    internal fun resetForTest() = synchronized(lock) {
        untried.clear(); reachable.clear(); good.clear(); busy.clear(); resting.clear(); listAt = 0L; triedAt = 0L
        file = null
        listings.forEach { it.etag = null; it.last = emptyList() }
    }

    /** Proxies that worked lately, and ones not tried yet (for the settings screen and the log). */
    fun counts(): Pair<Int, Int> = synchronized(lock) { good.size to untried.size + reachable.size }

    // ── the list ─────────────────────────────────────────────────────────────

    fun isRefreshing(): Boolean = refreshing.get()

    internal fun isDue(now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val age = now - listAt
        when {
            now - triedAt < LIST_RETRY_MS -> false
            listAt == 0L || age >= LIST_MAX_AGE_MS -> true
            else -> untried.size < LOW_WATER && age >= LIST_MIN_AGE_MS
        }
    }

    /**
     * Downloads the lists again when they are older than their source's own half hour, or when the untried proxies run low.
     * An unchanged list costs one small "304" answer. Blocks: only called from a crew's own thread.
     */
    fun refreshIfDue(now: Long = System.currentTimeMillis()) {
        if (!isDue(now) || !refreshing.compareAndSet(false, true)) return
        try {
            synchronized(lock) { triedAt = now }
            var reached = false
            for (l in listings) {
                val text = l.urls.firstNotNullOfOrNull { u -> runCatching { fetch(l, u) }.getOrNull() } ?: continue
                reached = true
                if (text != UNCHANGED) l.last = parse(text, l.tls)
            }
            if (!reached) {
                ServerState.warn("[Proxies] the free proxy list could not be downloaded - trying again in a minute")
                return
            }
            offer(listings.flatMap { it.last }, now)
            val (g, u) = counts()
            ServerState.info("[Proxies] list refreshed: ${listings.sumOf { it.last.size }} proxies, $u to try, $g known to work")
        } finally {
            refreshing.set(false)
        }
    }

    private const val UNCHANGED = "\u0000same"

    private val listClient by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns).fastFallback(true)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()
    }

    private fun fetch(l: Listing, url: String): String? {
        fetchForTest?.let { return it(url) }
        val github = url == l.urls.first()
        val b = okhttp3.Request.Builder().url(url)
        if (github) l.etag?.let { b.header("If-None-Match", it) }
        listClient.newCall(b.build()).execute().use { r ->
            if (r.code == 304) return UNCHANGED
            if (r.code != 200) return null
            val src = r.body?.source() ?: return null
            src.request(MAX_LIST_BYTES + 1L)
            if (src.buffer.size > MAX_LIST_BYTES) return null
            val text = src.buffer.readUtf8()
            if (github) l.etag = r.header("ETag")
            return text
        }
    }

    private val LINE = Regex("^(?:https?://)?(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3}):(\\d{1,5})$")

    /** "1.2.3.4:8080" per line. Addresses inside a home or company network are never taken: a list must not point this device at its own router. */
    internal fun parse(text: String, tls: Boolean): List<Px> = text.lineSequence().mapNotNull { raw ->
        val m = LINE.matchEntire(raw.trim()) ?: return@mapNotNull null
        val o = (1..4).map { m.groupValues[it].toInt() }
        val port = m.groupValues[5].toInt()
        if (o.any { it > 255 } || port !in 1..65535 || !isPublic(o[0], o[1])) null else Px(o.joinToString("."), port, tls)
    }.distinctBy { it.key }.toList()

    private fun isPublic(a: Int, b: Int): Boolean = !(a == 0 || a == 10 || a == 127 || a >= 224 ||
        (a == 100 && b in 64..127) || (a == 169 && b == 254) || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 198 && b in 18..19))

    /** Most promising first: the https list, then the usual proxy ports, last port 80 (mostly web servers that are not proxies at all). */
    private fun rank(p: Px): Int = if (p.tls) 0 else if (p.port == 80 || p.port == 443) 2 else 1

    /** The new list takes the place of the old one. Proxies at work and ones known to work stay until they fail. */
    internal fun offer(list: List<Px>, now: Long = System.currentTimeMillis()) = synchronized(lock) {
        listAt = now
        resting.entries.removeAll { it.value <= now }
        val have = good.mapTo(HashSet()) { it.key } + busy
        untried.clear(); reachable.clear()
        list.distinctBy { it.key }.filter { it.key !in have && !resting.containsKey(it.key) }
            .shuffled().sortedBy { rank(it) }.forEach { untried.addLast(it) }
    }

    // ── remembered for the next start ────────────────────────────────────────

    @Volatile private var file: java.io.File? = null
    private const val KEEP_MS = 24 * 3_600_000L

    /** Proxies that worked in the last hours are tried first after a restart: finding new ones takes a while. */
    fun init(dir: java.io.File) {
        val f = java.io.File(dir, "free_proxies.txt")
        file = f
        val now = System.currentTimeMillis()
        val known = runCatching { if (f.exists()) f.readLines() else emptyList() }.getOrDefault(emptyList()).mapNotNull { line ->
            val (addr, tls, speed, at) = line.split(' ').takeIf { it.size == 4 } ?: return@mapNotNull null
            if (now - (at.toLongOrNull() ?: 0L) > KEEP_MS) return@mapNotNull null
            parse(addr, tls == "tls").firstOrNull()?.also { it.speed = speed.toDoubleOrNull() ?: 0.0 }
        }
        synchronized(lock) { for (p in known) if (good.none { it.key == p.key }) good.add(p) }
    }

    fun save() {
        val f = file ?: return
        val now = System.currentTimeMillis()
        val lines = synchronized(lock) { good.filter { it.speed > 0 }.sortedByDescending { it.speed }.take(40).map { "${it.key} ${if (it.tls) "tls" else "plain"} ${it.speed.toLong()} $now" } }
        if (lines.isNotEmpty()) runCatching { f.writeText(lines.joinToString("\n")) }
    }

    // ── handing them out ─────────────────────────────────────────────────────

    /**
     * The next proxy for a connection to [fileHost], reserved for the caller until [give]: never one that is already at work. The
     * fastest known one first, then those that took a connection, then the rest of the list. [faster]: only one that is known to
     * bring more than that, or that nobody has measured yet.
     */
    fun take(fileHost: String, now: Long = System.currentTimeMillis(), faster: Double = 0.0): Px? = synchronized(lock) {
        fun rests(p: Px) = (resting[p.key] ?: 0L) > now || (resting["$fileHost|${p.key}"] ?: 0L) > now
        val known = good.filter { it.key !in busy && (it.speed == 0.0 || it.speed > faster) && !rests(it) }.maxByOrNull { it.speed }
        if (known != null) { busy.add(known.key); return known }
        while (reachable.isNotEmpty()) {
            val p = reachable.removeAt(0)
            if (p.key !in busy && !rests(p)) { busy.add(p.key); return p }
        }
        // (while the list is being gone through, the ones that answer are here in a moment)
        if (sweeping.get()) return null
        var p = untried.pollFirst()
        while (p != null) {
            if (p.key !in busy && !rests(p)) { busy.add(p.key); return p }
            p = untried.pollFirst()
        }
        null
    }

    /** Whether [take] has something to give for [fileHost], now or as soon as the list has been gone through. */
    fun hasAny(fileHost: String, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        sweeping.get() || untried.isNotEmpty() || reachable.isNotEmpty() || idle(fileHost, now, 0.0) > 0
    }

    private fun idle(fileHost: String, now: Long, faster: Double): Int =
        good.count { it.key !in busy && (it.speed == 0.0 || it.speed > faster) && (resting[it.key] ?: 0L) <= now && (resting["$fileHost|${it.key}"] ?: 0L) <= now }

    /** How many [take] could hand out at once: more than this need not look at the same time. */
    fun atHand(fileHost: String, faster: Double = 0.0, now: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        idle(fileHost, now, faster) + reachable.size + if (sweeping.get()) 0 else untried.size
    }

    // ── who is there at all ──────────────────────────────────────────────────

    private val sweeping = AtomicBoolean(false)
    /** So many connections are tried at once, each for this long. Nothing is sent on them. */
    private const val SWEEP_AT_ONCE = 100
    private const val SWEEP_WAIT_MS = 2_000L
    /** So many that answer are enough for the moment. */
    private const val SWEEP_ENOUGH = 48

    /** Whether [sweep] should run: few that answer are left, and there are some nobody has knocked at yet. */
    fun sweepDue(): Boolean = !sweeping.get() && synchronized(lock) { reachable.size < SWEEP_ENOUGH / 3 && untried.isNotEmpty() }

    /**
     * Goes through the list and keeps those that take a connection, nearest first. Nineteen of twenty do not answer at all, and
     * asking them for the file one by one cost four seconds each: with a dozen at a time a list of five thousand lasted for half an
     * hour, while the few that worked left one after the other. One thread looks after a hundred at once. Blocks; ends when
     * [enough] have answered, the list is used up or [goOn] says no.
     */
    fun sweep(enough: Int = SWEEP_ENOUGH, goOn: () -> Boolean = { true }) {
        if (!sweeping.compareAndSet(false, true)) return
        class Try(val p: Px, val at: Long)
        try {
            java.nio.channels.Selector.open().use { sel ->
                try {
                    while (goOn()) {
                        val full = synchronized(lock) { reachable.size >= enough }
                        while (!full && sel.keys().size < SWEEP_AT_ONCE) {
                            val p = synchronized(lock) { untried.pollFirst() } ?: break
                            val now = System.currentTimeMillis()
                            if (synchronized(lock) { p.key in busy || (resting[p.key] ?: 0L) > now }) continue
                            var ch: java.nio.channels.SocketChannel? = null
                            try {
                                ch = java.nio.channels.SocketChannel.open()
                                ch.configureBlocking(false)
                                val there = ch.connect(InetSocketAddress(InetAddress.getByName(p.host), p.port))
                                if (there) { answered(p); ch.close() } else ch.register(sel, java.nio.channels.SelectionKey.OP_CONNECT, Try(p, now))
                            } catch (_: Exception) {
                                runCatching { ch?.close() }
                                gone(p)
                            }
                        }
                        if (sel.keys().isEmpty()) break
                        sel.select(200)
                        val now = System.currentTimeMillis()
                        for (k in sel.keys().toList()) {
                            val t = k.attachment() as Try
                            val ch = k.channel() as java.nio.channels.SocketChannel
                            val open = if (k.isValid && k.isConnectable) runCatching { ch.finishConnect() }.getOrNull() else false
                            if (open == true) answered(t.p) else if (open == null || now - t.at > SWEEP_WAIT_MS) gone(t.p) else continue
                            k.cancel(); runCatching { ch.close() }
                        }
                        sel.selectNow() // (lets go of the closed ones)
                    }
                } finally {
                    // what was still being tried goes back to the front of the list
                    for (k in sel.keys().toList()) { (k.attachment() as? Try)?.let { t -> if (k.isValid) synchronized(lock) { untried.addFirst(t.p) } }; runCatching { k.channel().close() } }
                }
            }
        } catch (_: Exception) {
            // no selector on this device: they are asked one by one, as before
        } finally {
            sweeping.set(false)
        }
    }

    // (in the order they answer: the nearest ones first, which are the quicker ones)
    private fun answered(p: Px) { synchronized(lock) { reachable.add(p) } }
    private fun gone(p: Px) { synchronized(lock) { resting[p.key] = System.currentTimeMillis() + DEAD_REST_MS } }

    fun give(p: Px, fileHost: String, v: Verdict, now: Long = System.currentTimeMillis()): Unit = synchronized(lock) {
        busy.remove(p.key)
        when (v) {
            Verdict.GOOD -> if (good.none { it.key == p.key }) good.add(p)
            Verdict.DEAD -> { good.removeAll { it.key == p.key }; resting[p.key] = now + DEAD_REST_MS }
            Verdict.SLOW -> { good.removeAll { it.key == p.key }; resting[p.key] = now + SLOW_REST_MS }
            Verdict.REFUSED -> {
                if (good.none { it.key == p.key }) good.add(p) // it may well do for another host
                resting["$fileHost|${p.key}"] = now + REFUSED_REST_MS
            }
        }
        if (good.size > 60) good.sortedBy { it.speed }.take(good.size - 60).forEach { g -> if (g.key !in busy) good.remove(g) }
    }

    // ── talking through one ──────────────────────────────────────────────────

    private val base by lazy {
        okhttp3.OkHttpClient.Builder()
            .dns(okhttp3.Dns.SYSTEM) // only ever asked for a proxy's plain address; the proxy looks up the file host itself
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(24, 90, TimeUnit.SECONDS))
            .connectTimeout(CONNECT_S, TimeUnit.SECONDS)
            .readTimeout(READ_S, TimeUnit.SECONDS)
            .writeTimeout(READ_S, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false) // never on to an unencrypted address: a proxy could read and change that
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .build()
    }

    fun clientFor(p: Px): okhttp3.OkHttpClient = base.newBuilder()
        .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByName(p.host), p.port)))
        .apply { if (p.tls) socketFactory(TlsHopSockets) }
        .build()

    /**
     * Does [p] deliver this very file? [req] asks for a range whose bytes are on disk already ([expected]; null = only the size
     * is compared). A proxy of the https list that does not speak TLS itself is tried in the clear once.
     */
    fun check(p: Px, req: okhttp3.Request, total: Long, expected: ByteArray?): Verdict {
        for (tls in if (p.tls) listOf(true, false) else listOf(false)) {
            p.tls = tls
            try {
                val call = clientFor(p).newCall(req)
                call.timeout().timeout(10, TimeUnit.SECONDS)
                call.execute().use { r ->
                    if (r.code != 206 || totalOf(r.header("Content-Range")) != total) return Verdict.REFUSED
                    if (expected == null) return Verdict.GOOD
                    val got = ByteArray(expected.size)
                    val input = r.body?.byteStream() ?: return Verdict.DEAD
                    var n = 0
                    while (n < got.size) { val k = input.read(got, n, got.size - n); if (k < 0) break; n += k }
                    return if (n == got.size && got.contentEquals(expected)) Verdict.GOOD else Verdict.REFUSED
                }
            } catch (_: Exception) {
                // no connection, not a proxy, "CONNECT refused", a certificate that is not the file host's...
            }
        }
        return Verdict.DEAD
    }

    internal fun totalOf(contentRange: String?): Long? = contentRange?.substringAfter('/', "")?.trim()?.toLongOrNull()

    // ── TLS to the proxy itself ──────────────────────────────────────────────

    /**
     * Any certificate will do on this hop: free proxies sign their own, and nothing secret is said on it. The connection to the
     * file host runs inside it with its own TLS, whose certificate is checked as always.
     */
    private val anyCertificate: SSLSocketFactory by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }.socketFactory
    }

    private object TlsHopSockets : SocketFactory() {
        override fun createSocket(): Socket = TlsHopSocket()
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
    }

    /**
     * A socket whose far end is reached over TLS. OkHttp puts the file host's TLS on top of it, and on older Androids TLS writes
     * straight to a socket's file descriptor - past any TLS it is wrapped around. So this is a real, plain socket, connected to
     * this app itself, and two threads carry the bytes between it and the TLS connection to the proxy.
     */
    private class TlsHopSocket : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val to = endpoint as? InetSocketAddress ?: throw IOException("unsupported address")
            val ms = if (timeout > 0) timeout else (CONNECT_S * 1000).toInt()
            val tcp = Socket()
            var near: Socket? = null
            try {
                tcp.connect(InetSocketAddress(to.address, to.port), ms)
                tcp.tcpNoDelay = true
                tcp.soTimeout = ms
                val far = anyCertificate.createSocket(tcp, to.address.hostAddress, to.port, true) as SSLSocket
                far.startHandshake()
                far.soTimeout = 0
                val loop = InetAddress.getByName("127.0.0.1")
                ServerSocket(0, 1, loop).use { ss ->
                    ss.soTimeout = 2_000
                    super.connect(InetSocketAddress(loop, ss.localPort), 2_000)
                    near = ss.accept()
                }
                val n = near!!
                if (n.port != localPort) throw IOException("someone else connected")
                n.tcpNoDelay = true
                carry(n, far, "up"); carry(far, n, "down")
            } catch (e: Exception) {
                runCatching { near?.close() }
                runCatching { tcp.close() }
                runCatching { close() }
                throw if (e is IOException) e else IOException(e.message ?: e.javaClass.simpleName, e)
            }
        }

        private fun carry(from: Socket, to: Socket, way: String) {
            Thread({
                try {
                    val buf = ByteArray(32 * 1024)
                    val i = from.getInputStream(); val o = to.getOutputStream()
                    while (true) { val k = i.read(buf); if (k < 0) break; o.write(buf, 0, k); o.flush() }
                } catch (_: Exception) {
                } finally {
                    runCatching { from.close() }; runCatching { to.close() }
                }
            }, "proxy-tls-$way").apply { isDaemon = true; start() }
        }
    }
}

/** The decisions of the proxied read-ahead, apart from the downloading so they can be tested. */
internal object LanePlan {
    private const val MB = 1024.0 * 1024
    /** A proxied connection slower than this is not worth its slot. */
    const val MIN_LANE_RATE = 64.0 * 1024
    const val MAX_LANES = 12

    /** One of the [connections] always goes to the host directly; the others may each go through a proxy of their own. */
    fun lanes(connections: Int): Int = (connections - 1).coerceIn(0, MAX_LANES)

    /**
     * How many of the [most] places proxies may take while [fast] of them have shown to be fast: until there are a few of those, up
     * to two places stay with direct connections (slow proxies fetch nothing the player needs soon).
     */
    fun room(most: Int, fast: Int): Int = if (fast >= FAST_CREW || most <= 2) most else most - minOf(2, most / 4)

    /**
     * This close to the playing position (10 s of the video, 16-48 MB) only proxies that have shown to be fast fetch anything, in
     * small pieces that are taken back when they are late; the others work further ahead.
     */
    fun guard(videoRate: Double): Long = (videoRate * 10).coerceIn(16 * MB, 48 * MB).toLong()

    /** What a proxied connection still fetches when the player has come this close is handed back to the direct ones. */
    fun handBack(videoRate: Double): Long = guard(videoRate) / 4

    /**
     * About 8 s of work for this proxy: long enough to be worth a request, short enough to lose little when it dies. The first
     * piece of a proxy nobody knows yet is small: it shows how fast it is.
     */
    fun pieceSize(speed: Double, wait: Long = 0L): Long =
        if (speed <= 0) (MB / 2).toLong() else (speed * maxOf(8.0, wait / 250.0).coerceAtMost(14.0)).coerceIn(1 * MB, 12 * MB).toLong()

    /** 4 Mbit/s: what a connection should bring. Slower ones make room when a faster one is found (eleven of these carry 4K). */
    const val WANTED_RATE = 500_000.0

    /** A proxy with [speed] takes the place of one with [slowest]. */
    fun isBetter(speed: Double, slowest: Double): Boolean = slowest < WANTED_RATE && speed > slowest * 1.3

    /** A proxy nobody has measured yet starts this far from the player. */
    const val UNKNOWN_FROM = 2L * 1024 * 1024

    /** A proxy this fast may also fetch what the player needs soon (at the start, after a seek), in small pieces. */
    const val NEAR_LANE_RATE = 200.0 * 1024

    /**
     * Whether a proxy that delivers [speed] is as good as a direct connection ([direct] bytes per second each, 0 = not known yet)
     * for what the player needs soon. A host that is fast directly gets nothing from a proxy in the front row.
     */
    fun isFast(speed: Double, direct: Double): Boolean = speed >= NEAR_LANE_RATE && speed >= direct * 0.6

    /** This many of them, and the extra direct connections step back. */
    const val FAST_CREW = 3

    /**
     * A piece the player needs soon, [ahead] bytes from where it is: 2 s of work at the very front, more where there is more time
     * (every piece costs a wait for its first byte). Behind the first two megabytes it is at least three times that [wait]: with two
     * seconds of work after two seconds of waiting, a host that is slow to answer got half of what the proxies could bring, just
     * when the player was short of data - and so it stayed short.
     */
    fun nearPiece(speed: Double, ahead: Long, videoRate: Double, wait: Long = 0L): Long {
        if (speed <= 0) return (MB / 2).toLong()
        var seconds = minOf(2 + ahead / maxOf(videoRate, 1.5 * MB) / 3, 6.0)
        if (ahead > 2 * MB) seconds = maxOf(seconds, minOf(wait * 3 / 1000.0, 8.0))
        return (speed * seconds).coerceIn(MB / 4, 6 * MB).toLong()
    }

    /** How long a proxy may take for such a piece of [size] bytes before the direct connections take it back. */
    fun nearTime(size: Long, speed: Double, wait: Long): Long =
        1_500L + (if (wait > 0) wait * 3 / 2 else 1_500L) + (size * 1_500.0 / maxOf(speed, NEAR_LANE_RATE)).toLong()

    /**
     * The proxies were sent away because the host was as fast without them ([withProxies] bytes a second with them). It no longer
     * is: it brings [direct], less than the video needs ([video]), and what is in stock lasts [stockSec] - they get another chance.
     */
    fun worthAgain(direct: Double, video: Double, withProxies: Double, stockSec: Double, sinceMs: Long): Boolean =
        sinceMs > 45_000 && withProxies > 0 && video > 0 && stockSec < 90 && direct < video && direct * 1.3 < withProxies

    /** Whether the proxies earn their keep: [rate] with them against [before] without. */
    fun helps(before: Double, rate: Double): Boolean = rate >= before * 1.1

    private val HARMLESS = setOf("user-agent", "accept", "accept-language", "accept-encoding", "connection", "range", "host", "cache-control")

    /** Headers the extension attached that a plain player would not send (Referer, Origin, Cookie, Authorization, a site's own...). */
    fun specialHeaders(headers: Map<String, String>): Boolean =
        headers.any { (k, v) -> v.isNotBlank() && k.lowercase() !in HARMLESS && !k.startsWith("X-Cnc-", true) }
}
