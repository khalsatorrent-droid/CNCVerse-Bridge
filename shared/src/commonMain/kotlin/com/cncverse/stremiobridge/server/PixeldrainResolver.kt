package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * https://cdn.pixeldrain.eu.cc/<id> is only a doorway: it answers with a redirect to the server that really holds the file
 * (https://cdn33.pixeldrain.eu.cc/api/file/<id>, a different server per file). Players and the media server follow that
 * redirect themselves, but a link that went through a redirect is judged badly (seek check, "cannot seek" on the doorway).
 * So the redirect is resolved here, once, and the final address goes into the result list. A file the mirror does not hand out
 * (it is down, blocked or slow today) keeps its own Pixeldrain address: a slower link plays, a dead one does not.
 */
object PixeldrainResolver {
    private val MIRROR = Regex("^https://cdn\\.pixeldrain\\.eu\\.cc/([A-Za-z0-9_-]+)/?$", RegexOption.IGNORE_CASE)
    private val FINAL_HOST = Regex("^[a-z0-9-]+\\.pixeldrain\\.eu\\.cc$", RegexOption.IGNORE_CASE)
    private const val TTL_MS = 20L * 60 * 1000
    /** Pixeldrain's own addresses: a file (/api/file/ID) or its web page (/u/ID). */
    private val OWN = Regex("^https?://(?:www\\.)?(pixeldrain\\.(?:com|dev|net|biz|tech|nl|eu)|pixeldra\\.in)/(?:api/file|u)/([A-Za-z0-9_-]+)(?:[/?#].*)?$", RegexOption.IGNORE_CASE)
    /** The mirror could not be reached at all: not asked again for a while, the links keep their own address at once. */
    @Volatile private var downUntil = 0L
    private const val DOWN_MS = 90_000L
    private val failed = ConcurrentHashMap<String, Long>()

    private class Entry(val url: String, val at: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Unit>>()
    private val gate = kotlinx.coroutines.sync.Semaphore(8)

    private val client by lazy {
        val dns = runCatching { Class.forName("com.cncverse.stremiobridge.network.AdaptiveHostDns").getField("INSTANCE").get(null) as okhttp3.Dns }
            .getOrDefault(okhttp3.Dns.SYSTEM)
        okhttp3.OkHttpClient.Builder().dns(dns).followRedirects(false).followSslRedirects(false)
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS).build()
    }

    /** The file behind a Pixeldrain page: "https://pixeldrain.com/u/ID" is a web page no player can open. */
    fun playable(url: String): String {
        val m = OWN.matchEntire(url) ?: return url
        return if (url.contains("/u/", true)) "https://${m.groupValues[1].lowercase()}/api/file/${m.groupValues[2]}" else url
    }

    private fun known(id: String): String? = cache[id]?.takeIf { System.currentTimeMillis() - it.at < TTL_MS }?.url

    /** The address the doorway link redirects to (the doorway itself when it hands the file out), or null when it does not or cannot be reached. */
    private fun resolve(id: String, doorway: String): String? {
        known(id)?.let { return it }
        val now = System.currentTimeMillis()
        if (now < downUntil || (failed[id] ?: 0L) > now - DOWN_MS) return null
        fun keep(url: String): String { if (cache.size > 5_000) cache.clear(); cache[id] = Entry(url, System.currentTimeMillis()); return url }
        val got = try {
            // a one-byte range request: the redirect comes back at once and no file data is downloaded
            val req = okhttp3.Request.Builder().url(doorway).header("Range", "bytes=0-0")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36").build()
            client.newCall(req).execute().use { r ->
                val loc = r.header("Location")
                if (r.code in 300..399 && loc != null) {
                    val target = r.request.url.resolve(loc)?.toString()
                    val host = r.request.url.resolve(loc)?.host.orEmpty()
                    if (target != null && target.startsWith("https://") && FINAL_HOST.matches(host)) keep(target) else null
                } else if (r.code in 200..299 && !r.header("Content-Type").orEmpty().startsWith("text/")) keep(doorway)
                else null
            }
        } catch (_: Exception) {
            downUntil = System.currentTimeMillis() + DOWN_MS
            null
        }
        if (got == null) { if (failed.size > 5_000) failed.clear(); failed[id] = System.currentTimeMillis() }
        return got
    }

    private fun ask(id: String): Deferred<Unit> = inFlight.computeIfAbsent(id) {
        scope.async {
            try { gate.acquire(); try { resolve(id, "https://cdn.pixeldrain.eu.cc/$id") } finally { gate.release() }; Unit }
            finally { inFlight.remove(id) }
        }
    }

    private fun idOf(url: String?, mirror: Boolean): String? = url?.let { u ->
        MIRROR.matchEntire(u)?.groupValues?.get(1) ?: if (mirror) OWN.matchEntire(u)?.groupValues?.get(2) else null
    }

    /** For tests: nothing is known about any file or the mirror. */
    internal fun forget() { cache.clear(); failed.clear(); downUntil = 0L }

    /** Asks for the final addresses of links that have just been found, so they are known by the time the list goes out. */
    fun early(streams: List<StremioStream>, mirror: Boolean) {
        for (s in streams) idOf(s.url, mirror)?.let { if (known(it) == null) ask(it) }
    }

    /**
     * Every Pixeldrain link of [streams] in the form that is played: with [mirror] (the setting "Pixeldrain fast mirror") the
     * address of the mirror's server that holds the file, otherwise its own; mirror links an extension gives are followed too.
     */
    suspend fun resolveAll(streams: List<StremioStream>, mirror: Boolean = false): List<StremioStream> {
        val ids = streams.mapNotNull { idOf(it.url, mirror) }.distinct()
        if (ids.isNotEmpty()) {
            // at most 8 requests together (thirty or more at once is how a host starts refusing), in a scope of their own: a
            // blocking request cannot be cut short, and the ones still waiting their turn are ready for the next list
            val jobs = ids.filter { known(it) == null }.map { ask(it) }
            if (jobs.isNotEmpty()) withTimeoutOrNull(3_000L) { jobs.awaitAll() }
            ServerState.debug("[Pixeldrain] resolved ${ids.count { known(it) != null }} of ${ids.size} mirror link(s) to their final address")
        }
        return streams.map { s ->
            val url = s.url ?: return@map s
            val target = idOf(url, mirror)?.let { known(it) } ?: playable(url)
            if (target == url) s else s.copy(url = target)
        }
    }
}
