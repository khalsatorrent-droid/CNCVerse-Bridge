package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The bitrate of adaptive (HLS) streams that do not say it, or that say a made-up one: many sites put the same round figures
 * (5000000, 2800000 ...) in every playlist. The playlist lists how long each piece plays; the size of a few pieces, spread over the whole
 * film, gives the rest. Only the size is asked for (one byte per piece), never the video itself. A playlist that cuts one file into
 * byte ranges, or that gives the bitrate of its pieces, needs no question at all.
 */
object PlaylistRate {
    /** [exact] = every piece was counted, not a few of them. */
    class Rate(val bps: Long, val seconds: Double, val exact: Boolean)

    /** Pieces looked at in one round; a second round follows when they differ a lot in size (action next to quiet scenes). */
    private const val SAMPLES = 12
    private const val UNEVEN = 0.3
    private const val MAX_IN_FLIGHT = 24
    private const val KEPT_MS = 6 * 60 * 60_000L
    private const val FAIL_TTL_MS = 10 * 60_000L

    private class Kept(val at: Long, val rate: Rate?)
    private val rates = ConcurrentHashMap<String, Kept>()
    private val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Unit>>()
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val limit = Semaphore(6)

    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns).fastFallback(true)
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .addInterceptor(com.cncverse.stremiobridge.network.CfCookieInterceptor)
            .build()
    }

    /** True for a figure somebody typed in (a multiple of 10,000) or none at all: the real one never comes out that round. */
    fun madeUp(bandwidth: Long): Boolean = bandwidth <= 0 || bandwidth % 10_000L == 0L

    fun known(url: String?): Rate? = url?.let { rates[it] }?.takeIf { System.currentTimeMillis() - it.at < KEPT_MS }?.rate

    private fun settled(url: String): Boolean = rates[url]?.let { System.currentTimeMillis() - it.at < (if (it.rate == null) FAIL_TTL_MS else KEPT_MS) } == true

    /** Works out the bitrate of the playlist [url] (its [text] and final address when they were just read), with the headers of the link. */
    fun start(url: String, headers: Map<String, String>, text: String? = null, finalUrl: String = url) {
        if (settled(url) || inFlight.size >= MAX_IN_FLIGHT) return
        inFlight.computeIfAbsent(url) { u ->
            scope.async {
                try {
                    val r = runCatching { limit.withPermit { measure(u, headers, text, finalUrl) } }.getOrNull()
                    if (rates.size > 3_000) rates.clear()
                    rates[u] = Kept(System.currentTimeMillis(), r)
                } finally { inFlight.remove(u) }
                Unit
            }
        }
    }

    /** Waits up to [budgetMs] for the bitrates of [streams] that are being worked out. */
    suspend fun await(streams: List<StremioStream>, budgetMs: Long) {
        val jobs = streams.mapNotNull { s -> s.info?.playlist?.let { inFlight[it] } }.distinct()
        if (jobs.isNotEmpty()) withTimeoutOrNull(budgetMs) { jobs.awaitAll() } // (null = the rest is there for the next request)
    }

    internal class Piece(val url: String, val seconds: Double, val bytes: Long?, val kbps: Long?)

    /** The pieces of a finished media playlist. */
    internal fun pieces(text: String, base: String): List<Piece> {
        val out = ArrayList<Piece>()
        var sec = 0.0; var bytes: Long? = null; var kbps: Long? = null
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXTINF:") -> sec = l.substring(8).substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                l.startsWith("#EXT-X-BYTERANGE:") -> bytes = l.substringAfter(':').substringBefore('@').trim().toLongOrNull()
                l.startsWith("#EXT-X-BITRATE:") -> kbps = l.substringAfter(':').trim().toLongOrNull()
                l.isEmpty() || l.startsWith("#") -> Unit
                else -> { if (sec > 0) out += Piece(l, sec, bytes, kbps); sec = 0.0; bytes = null }
            }
        }
        return out.let { if (it.isEmpty()) it else it.map { p -> Piece(MediaServer.resolve(base, p.url), p.seconds, p.bytes, p.kbps) } }
    }

    private suspend fun measure(url: String, headers: Map<String, String>, given: String?, givenUrl: String): Rate? {
        fun request(u: String, range: Boolean): okhttp3.Request {
            val b = okhttp3.Request.Builder().url(u).header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36")
            headers.forEach { (k, v) -> if (!k.equals("range", true)) runCatching { b.header(k, v) } }
            if (range) b.header("Range", "bytes=0-0")
            return b.build()
        }
        var base = givenUrl
        val text = given ?: client.newCall(request(url, false)).execute().use { r ->
            if (!r.isSuccessful) return null
            base = r.request.url.toString()
            val src = r.body?.source() ?: return null
            src.request(3_000_000L)
            src.buffer.readByteArray(minOf(3_000_000L, src.buffer.size)).decodeToString().also { MediaServer.rememberPlaylist(url, base, it) }
        }
        // (a live channel has no whole film to measure)
        if (!MediaServer.isM3u(text) || !text.contains("#EXT-X-ENDLIST")) return null
        val all = pieces(text, base)
        val seconds = all.sumOf { it.seconds }
        if (all.isEmpty() || seconds < 5.0) return null
        if (all.all { it.bytes != null }) return Rate((all.sumOf { it.bytes!! } * 8 / seconds).toLong(), seconds, true)
        if (all.all { it.kbps != null }) return Rate((all.sumOf { it.kbps!! * 1000.0 * it.seconds } / seconds).toLong(), seconds, true)
        // spread evenly over the film; the second round looks between the pieces of the first
        val n = minOf(SAMPLES, all.size)
        val first = (0 until n).map { i -> ((i + 0.5) * all.size / n).toInt() }
        val second = (0 until n).map { i -> (i * all.size / n) }.filter { it !in first }
        var bytes = 0L; var time = 0.0; var asked = 0
        val speeds = ArrayList<Double>()
        fun uneven(): Boolean {
            val mean = speeds.average()
            return speeds.size >= 4 && Math.sqrt(speeds.sumOf { (it - mean) * (it - mean) } / speeds.size) > UNEVEN * mean
        }
        // a few at a time, and no more once the site refuses
        for ((round, group) in (first.chunked(4).map { 1 to it } + second.chunked(4).map { 2 to it })) {
            if (round == 2 && !uneven()) break
            // (good enough to show if the list goes out before the second round is through)
            if (round == 2 && asked == first.size && time > 0) rates[url] = Kept(System.currentTimeMillis(), Rate((bytes * 8 / time).toLong(), seconds, false))
            val got = coroutineScope {
                group.map { all[it] }.map { p -> async(Dispatchers.IO) {
                    runCatching {
                        client.newCall(request(p.url, true)).execute().use { r ->
                            when (r.code) {
                                206 -> r.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                                200 -> r.header("Content-Length")?.toLongOrNull()
                                else -> null
                            }?.takeIf { it > 1 }?.let { it to p.seconds }
                        }
                    }.getOrNull()
                } }.awaitAll()
            }.filterNotNull()
            asked += group.size
            got.forEach { bytes += it.first; time += it.second; speeds += it.first / it.second }
            if (got.isEmpty()) break
        }
        return if (time > 0) Rate((bytes * 8 / time).toLong(), seconds, asked >= all.size) else null
    }
}
