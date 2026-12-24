package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The real size and running time of direct files, for the bitrate shown in the results (size / time). A link's text rarely gives
 * the size, and when it does it can be the size of a whole season or of another version; the running time TMDB knows is not the
 * one of an extended cut. The file's server knows the size (Content-Range) and the file's first 16 KB hold its running time.
 * Both are remembered per link, so a lookup that did not finish in time is there for the next request.
 */
object SizeProbe {
    private val sizes = ConcurrentHashMap<String, Long>()
    private val times = ConcurrentHashMap<String, Double>()
    /** Links that gave nothing: not asked again for a while. */
    private val failed = ConcurrentHashMap<String, Long>()
    private const val FAIL_TTL_MS = 5 * 60_000L
    private val limit = Semaphore(12)
    // Lookups run here, not inside the request: a blocking read cannot be cut short, so the request waited past its budget,
    // and the lookups still queued were dropped instead of finishing for the next request.
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Unit>>()
    private const val MAX_IN_FLIGHT = 80
    /** A link whose text gives a size already has something to show: the answer waits only this long for the real one. */
    private const val STATED_BUDGET_MS = 800L

    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .addInterceptor(com.cncverse.stremiobridge.network.CfCookieInterceptor)
            .build()
    }

    fun known(url: String?): Long? = url?.let { sizes[it] }

    /** The file's own running time in seconds, when it was read. */
    fun seconds(url: String?): Double? = url?.let { times[it] }

    /** A size (and running time) another check already read (the MKV probe). */
    fun remember(url: String, bytes: Long, seconds: Double? = null) {
        if (sizes.size > 5_000) { sizes.clear(); times.clear() }
        if (bytes >= 2_000_000L) sizes[url] = bytes
        // (a clip of a few seconds is a "link expired" notice or a sample, but its bitrate is still its own)
        if (seconds != null && seconds >= 5.0) times[url] = seconds
    }

    private fun wanted(s: StremioStream): Boolean {
        val url = s.url ?: return false
        if (sizes[url] != null || !SeekProbe.isDirectFile(s) || SeekProbe.isDownloadOnlyUrl(url)) return false
        return failed[url]?.let { System.currentTimeMillis() - it > FAIL_TTL_MS } != false
    }

    private fun start(s: StremioStream): kotlinx.coroutines.Deferred<Unit>? {
        inFlight[s.url!!]?.let { return it }
        if (inFlight.size >= MAX_IN_FLIGHT) return null
        return inFlight.computeIfAbsent(s.url!!) { u -> scope.async { try { probe(s); Unit } finally { inFlight.remove(u) } } }
    }

    /** Starts with links that have just been found, so the answers are there by the time the list goes out; [mkvToo] = no other check reads the MKV files. */
    fun early(streams: List<StremioStream>, mkvToo: Boolean) {
        for (s in streams) if (wanted(s) && (mkvToo || !MkvProbe.candidate(s))) start(s)
    }

    /** Looks up the sizes and running times of the direct files in [streams], as far as they are known within [budgetMs]. */
    suspend fun fill(streams: List<StremioStream>, budgetMs: Long) {
        val jobs = streams.filter { wanted(it) }.distinctBy { it.url }.mapNotNull { s -> start(s)?.let { it to com.cncverse.stremiobridge.format.StreamVariables.statedSizeOf(s) } }
        if (jobs.isEmpty()) return
        val t0 = System.currentTimeMillis()
        withTimeoutOrNull(budgetMs) { jobs.filter { it.second == null }.map { it.first }.awaitAll() }
        val left = minOf(budgetMs, STATED_BUDGET_MS) - (System.currentTimeMillis() - t0)
        if (left > 0) withTimeoutOrNull(left) { jobs.map { it.first }.awaitAll() }
    }

    private suspend fun probe(s: StremioStream) = limit.withPermit {
        withContext(Dispatchers.IO) {
            val url = s.url!!
            fun ask(from: Long, length: Int): okhttp3.Response {
                val req = okhttp3.Request.Builder().url(url).header("Range", "bytes=$from-${from + length - 1}").header("User-Agent", "ExoPlayerLib/2.19.1")
                s.behaviorHints?.proxyHeaders?.request?.forEach { (k, v) -> runCatching { req.header(k, v) } }
                return client.newCall(req.build()).execute()
            }
            fun bytes(r: okhttp3.Response, max: Int): ByteArray? {
                val src = r.body?.source() ?: return null
                // (only this much, also when the range was ignored and the whole file is coming)
                runCatching { src.request(max.toLong()) }
                return src.buffer.readByteArray(minOf(max.toLong(), src.buffer.size))
            }
            runCatching {
                var total: Long? = null
                var ranges = false
                val head = ask(0, FileFacts.HEAD).use { r ->
                    val type = r.header("Content-Type").orEmpty().lowercase()
                    if (r.code !in 200..299 || type.startsWith("text/") || "mpegurl" in type || "dash+xml" in type) return@use null
                    ranges = r.code == 206
                    total = if (ranges) r.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                            else r.header("Content-Length")?.toLongOrNull()
                    bytes(r, FileFacts.HEAD)
                }
                val size = total
                if (head != null && size != null && size >= 2_000_000L) {
                    remember(url, size)
                    FileFacts.read(head, size) { from, n ->
                        if (!ranges) null else runCatching { ask(from, n).use { r -> if (r.code == 206) bytes(r, n) else null } }.getOrNull()
                    }?.seconds?.let { remember(url, size, it) }
                }
            }
            if (sizes[url] == null) { if (failed.size > 5_000) failed.clear(); failed[url] = System.currentTimeMillis() }
        }
    }
}
