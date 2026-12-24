package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.CoroutineStart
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
 * "Hide non-seekable files": a direct-download file can be scrubbed only when its server
 * answers byte-range requests. Each direct-file host is asked for byte 0 once:
 * 206 = seekable, 200 with the whole file = not seekable (unless the server advertises "Accept-Ranges: bytes").
 * Redirects are followed, so the file the link finally leads to is judged. Results are kept per host.
 *
 * Never judged (always kept): HLS/DASH playlists, torrents, the bridge's own relay links
 * (/proxy/…, /decrypt, local relay) and anything the check could not decide in time.
 * The check uses its own direct client - never the geo proxy pool or the India tunnel.
 */
object SeekProbe {
    private const val HOST_TTL_MS = 6 * 60 * 60_000L
    private const val BUDGET_MS = 3_500L

    /** host -> (seekable, checkedAt) */
    private val verdicts = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val probeLimit = Semaphore(12)

    /**
     * Links whose check gave no answer (the host hangs, refuses, is gone): such a link is kept, and it is not asked again for a while -
     * a single one of them made every opening of the list wait for the whole time limit.
     */
    private val unknown = ConcurrentHashMap<String, Long>()
    private const val UNKNOWN_TTL_MS = 10 * 60_000L
    private fun isUnknown(key: String) = unknown[key]?.let { System.currentTimeMillis() - it < UNKNOWN_TTL_MS } == true

    /**
     * Hosts whose links only redirect to a download page on another site (HubCloud "10Gbps":
     * gpdl2.….workers.dev/?id=… -> ….online/dl.php): host -> seenAt. Every link of such a host is hidden
     * without asking again. (upstream)
     */
    private val pageHosts = ConcurrentHashMap<String, Long>()

    /**
     * Checks outlive the request that started them: one still running when the budget ends finishes here and its
     * verdict is kept, so the next request already knows the link. (upstream)
     */
    private val probeScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<Unit>>()

    /** Tests only: forget every host verdict. */
    internal fun resetForTest() { verdicts.clear(); pageHosts.clear(); unknown.clear() }

    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .addInterceptor(com.cncverse.stremiobridge.network.CfCookieInterceptor)
            .build()
    }

    /** Archive downloads (a whole season zipped): no player can play them. */
    private val ARCHIVE_PATH = Regex("[.](zip|rar|7z|tar|gz|tgz|r[0-9]{2}|z[0-9]{2})$", RegexOption.IGNORE_CASE)
    private val ARCHIVE_TYPES = listOf("zip", "x-rar", "vnd.rar", "x-7z", "x-tar", "gzip")

    /** True when the link's file name says it is an archive (checked for every request, no network). */
    fun isArchiveUrl(url: String?): Boolean {
        val path = LinkUrl.path(url ?: return false)
        if (path.isEmpty()) return false
        return ARCHIVE_PATH.containsMatchIn(path.trimEnd('/'))
    }

    private val PLAYLIST = Regex("\\.(m3u8|mpd)(\\?|#|$)", RegexOption.IGNORE_CASE)
    private val RELAY_PATH = Regex("^/(proxy/|decrypt|init_decrypt)")

    /** True for a plain direct file link this filter may judge. */
    fun isDirectFile(s: StremioStream): Boolean {
        val url = s.url ?: return false
        if (s.externalUrl != null || s.infoHash != null || s.ytId != null) return false
        val type = s.info?.linkType?.uppercase()
        if (type != null && type != "VIDEO") return false // M3U8, DASH, TORRENT, MAGNET…
        // (read with LinkUrl: java.net.URI refuses names like "[Hindi] Show.mkv", and such files were never checked for seeking or size)
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        if (PLAYLIST.containsMatchIn(url)) return false
        val host = LinkUrl.host(url) ?: return false
        // The bridge's own relay links (proxy, decrypt, local relay) are never filtered
        if (RELAY_PATH.containsMatchIn(LinkUrl.path(url))) return false
        if (ServerState.isOwnUrl(url)) return false
        ServerState.streamBaseUrl?.let { b -> if (runCatching { java.net.URI(b).host }.getOrNull() == host) return false }
        return true
    }

    /**
     * Links that are file downloads, never streams: Google Drive's download servers (they ignore ranges, expire quickly and
     * often refuse a second request, so a network check cannot be trusted - it used to leave them in the list).
     */
    fun isDownloadOnlyUrl(url: String?): Boolean {
        if (url == null || !url.contains("google", ignoreCase = true)) return false
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty().lowercase()
        val query = uri.query.orEmpty().lowercase()
        return host == "video-downloads.googleusercontent.com" ||
            (host == "drive.usercontent.google.com" && path.startsWith("/download")) ||
            ((host == "drive.google.com" || host == "docs.google.com") && path.startsWith("/uc") && "export=download" in query)
    }

    private fun cached(key: String): Boolean? {
        val (ok, at) = verdicts[key] ?: return null
        if (System.currentTimeMillis() - at > HOST_TTL_MS) { verdicts.remove(key); return null }
        return ok
    }

    private val VIDEO_FILE = Regex("[.](mkv|mp4|m4v|avi|mov|webm|ts|wmv|flv)$", RegexOption.IGNORE_CASE)

    /**
     * What a verdict is remembered for. A link that names a video file shares its host's verdict
     * (seeking is a server feature). A link with no file name (cinecloud /vz/ebb19ef3) is judged on
     * its own: the same host serves an MKV for one title and a season .zip for another.
     */
    private fun verdictKey(s: StremioStream): String? {
        if (!isDirectFile(s)) return null
        val host = LinkUrl.host(s.url) ?: return null
        val path = LinkUrl.path(s.url)
        return if (VIDEO_FILE.containsMatchIn(path.trimEnd('/'))) "host:$host" else "url:" + s.url
    }

    /** null = could not tell (blocked, timed out, error): such streams are kept. */
    private suspend fun probe(s: StremioStream): Boolean? = probeLimit.withPermit {
        withContext(Dispatchers.IO) {
            // Ask like a media player would: some hosts (cinecloud) refuse OkHttp's own User-Agent,
            // and a refused check counts as "unknown", which keeps the link. The extension's own
            // headers (proxyHeaders) still win.
            val req = okhttp3.Request.Builder().url(s.url!!).header("Range", "bytes=0-0")
                .header("User-Agent", "ExoPlayerLib/2.19.1")
            s.behaviorHints?.proxyHeaders?.request?.forEach { (k, v) -> runCatching { req.header(k, v) } }
            runCatching {
                client.newCall(req.build()).execute().use { r ->
                    val type = r.header("Content-Type").orEmpty().lowercase()
                    val finalHost = r.request.url.host.lowercase()
                    when {
                        // A playlist behind a plain-looking URL (workers.dev HLS bridges): never hidden
                        "mpegurl" in type || "dash+xml" in type -> true
                        r.code !in 200..299 -> null // 403/404/5xx: says nothing about seeking
                        // A web page is not a file at all (download pages such as gamerxyt dl.php,
                        // which can even answer 206 with one byte of HTML). Sent there from another
                        // host: that host only hands out such pages
                        type.startsWith("text/html") -> {
                            hostOf(s.url!!)?.takeIf { it != finalHost }?.let { pageHosts[it] = System.currentTimeMillis() }
                            false
                        }
                        // An archive (cinecloud /vz/… links serve whole-season .zip packs)
                        ARCHIVE_TYPES.any { "application/$it" in type } -> false
                        // Google Drive downloads ignore ranges
                        finalHost == "video-downloads.googleusercontent.com" -> false
                        r.code == 206 -> true
                        // 200 but the server says it seeks ("Accept-Ranges: bytes"): some servers and CDNs answer a one-byte
                        // range with the whole file yet honour real ranges. Hiding a good link costs more than showing a doubtful
                        // one (the media server checks again when it is played), so it is kept.
                        r.code == 200 && r.header("Accept-Ranges").orEmpty().contains("bytes", ignoreCase = true) -> true
                        else -> false // 200: ignored the range, sends the whole file
                    }
                }
            }.getOrNull()
        }
    }

    private fun hostOf(url: String): String? = LinkUrl.host(url)

    private fun isPageHost(s: StremioStream): Boolean {
        val host = hostOf(s.url ?: return false) ?: return false
        val at = pageHosts[host] ?: return false
        if (System.currentTimeMillis() - at > HOST_TTL_MS) { pageHosts.remove(host); return false }
        return true
    }

    /**
     * HubCloud "Instant Download": throwaway workers.dev hosts that often refuse a seek with 403 after the first
     * bytes, so they are hidden by name. (upstream)
     */
    private val INSTANT_DOWNLOAD = Regex("instant\\s*(download|dl)\\b", RegexOption.IGNORE_CASE)

    fun isInstantDownload(s: StremioStream): Boolean =
        listOfNotNull(s.info?.linkName, s.name, s.title).any { INSTANT_DOWNLOAD.containsMatchIn(it) }

    private fun start(s: StremioStream, key: String): kotlinx.coroutines.Deferred<Unit> {
        val job = probeScope.async(start = CoroutineStart.LAZY) {
            val v = probe(s)
            if (v != null) verdicts[key] = v to System.currentTimeMillis()
            else { if (unknown.size > 5_000) unknown.clear(); unknown[key] = System.currentTimeMillis() }
        }
        // (the spare job is cancelled: created but never started, it stayed attached to the scope for good)
        return inFlight.putIfAbsent(key, job)?.also { job.cancel() } ?: job.also {
            it.invokeOnCompletion { inFlight.remove(key, job) }
            it.start()
        }
    }

    /** Starts checking links that have just been found, so the answers are there by the time the list goes out. */
    fun early(streams: List<StremioStream>) {
        for (s in streams) {
            if (inFlight.size > 80) return
            if (isInstantDownload(s)) continue
            val key = verdictKey(s) ?: continue
            if (cached(key) == null && !isUnknown(key) && !isPageHost(s) && inFlight[key] == null) start(s, key)
        }
    }

    /** [streams] without the direct files that cannot seek or are not playable (pages, archives). */
    suspend fun dropNonSeekable(all: List<StremioStream>): List<StremioStream> {
        val streams = all.filterNot { isInstantDownload(it) }
        if (verdicts.size > 20_000) { val now = System.currentTimeMillis(); verdicts.entries.removeIf { now - it.value.second > HOST_TTL_MS } }
        val keyOf = streams.associateWith { s -> verdictKey(s) }
        // One probe per unknown key (host, or the link itself), all at once, within a small time budget
        val toProbe = keyOf.entries.filter { (s, k) -> k != null && cached(k) == null && !isUnknown(k) && !isPageHost(s) }
            .distinctBy { it.value }.map { it.key to it.value!! }
        if (toProbe.isNotEmpty()) {
            val jobs = toProbe.map { (s, key) -> start(s, key) }
            withTimeoutOrNull(BUDGET_MS) { jobs.awaitAll() }
        }
        return streams.filter { s ->
            if (isDirectFile(s) && isDownloadOnlyUrl(s.url)) return@filter false
            val key = keyOf[s] ?: return@filter true
            cached(key) != false && !isPageHost(s)
        }
    }
}
