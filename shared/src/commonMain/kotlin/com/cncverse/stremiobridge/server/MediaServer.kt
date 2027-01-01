package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.network.answer
import com.cncverse.stremiobridge.state.writeTextAtomic
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.state.ServerState
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.utils.io.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Settings of the caching media server (Settings -> Media server).
 */
@Serializable
data class MediaServerPrefs(
    /** Master switch. Off = streams go out exactly as the extension produced them. */
    val enabled: Boolean = false,
    /**
     * "headers": only streams that need a Referer / Cookie / custom header.
     * "hls": those plus every HLS stream (smooth playback of slow hosts).
     * "all": every http(s) stream.
     */
    val mode: String = "all",
    /** Download direct video files (mp4/mkv/...) to this device first, then serve them from disk. */
    val cacheFiles: Boolean = true,
    /** Open the first 2 direct-file links of every result list ahead of time (first 8 MB each). Off by default: it costs data and connections. */
    val prewarm: Boolean = false,
    /** Cache HLS playlists and segments on this device. */
    val cacheHls: Boolean = true,
    /** HLS segments fetched ahead of the player. */
    val prefetchSegments: Int = 30,
    /** How far (MB) past the playing position a file download may run (0 = download the whole file). */
    val readAheadMb: Int = 512,
    /** Connections used per file at once (the main one plus the rest). Pixeldrain-bypass sites suggest 8 or 16; 1-20 works. */
    val connections: Int = 8,
    /** Upper limit of the cache folder, in MB (never more than 2048). Oldest entries are deleted first. */
    val maxCacheMb: Int = 2048,
    /** Entries not used for this many hours are deleted. */
    val keepHours: Int = 24,
    /**
     * Relay: links that need headers the player cannot send go through this bridge as a pass-through (the headers are added on the
     * way, nothing is downloaded ahead or kept on disk). HLS: only the playlists pass through, segments that play without the
     * headers go straight from the host to the player. Works with the media server on or off; it takes those links before it.
     */
    val relay: Boolean = false,
    /**
     * Free proxies for slow hosts: a file whose host is slow (fsl, pixeldrain...: so much per address) is read ahead over several
     * public proxies at once, each connection through another one; one connection always stays direct. See [FreeProxies].
     */
    val freeProxies: Boolean = false,
    /** Settings generation (older files get the newer defaults once). */
    val ver: Int = 5,
)

@Serializable
internal class MediaSource(val url: String, val headers: Map<String, String> = emptyMap())

@Serializable
private class FileMeta(
    val total: Long,
    val ranges: Boolean,
    val mime: String,
    val have: List<List<Long>> = emptyList(),
)

data class MediaServerStats(val entries: Int, val bytes: Long, val activeDownloads: Int, val served: Long)

/**
 * A small caching media server inside the bridge (the idea of pencarimovie-server).
 *
 * Some links only play when the request carries a Referer, Cookie or User-Agent that the extension
 * knows. Players often cannot send those. With the media server on, such a stream is rewritten to
 * `/media/...` on this bridge. The bridge then
 *  - downloads the file (or the HLS playlist and its segments) itself, with the headers and cookies
 *    the extension asked for, onto this device's storage,
 *  - and serves the requesting device from that copy, with full range / seek support, while the
 *    download is still running.
 *
 * All paths that carry a remote URL are signed (HMAC), so the server cannot be used as an open proxy.
 */
object MediaServer {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    /** The cache folder never grows past this, whatever the settings file says. */
    const val HARD_MAX_MB = 5120
    /** Largest read-ahead window the settings accept (0 is no longer "the whole file"). */
    const val MAX_READ_AHEAD_MB = 2048
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    @Volatile var prefs: MediaServerPrefs = MediaServerPrefs()
        private set
    private var prefsFile: File? = null
    @Volatile private var root: File? = null
    @Volatile private var secret: ByteArray = ByteArray(32)
    private val served = AtomicLong(0)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    /**
     * HLS segment downloads in flight at once. This followed a fixed 12 whatever "Connections" said, so raising that setting to
     * 16 or 20 changed nothing for an HLS link - and HLS is what almost every source hands out. It follows the setting now.
     */
    @Volatile private var prefetchLimit = Semaphore(12)
    private fun segmentLimit(n: Int) = Semaphore(n.coerceIn(4, 20))
    /** A segment download that gets no data for this long is dropped and started again (a dead connection used to hold playback for up to 45 s). */
    private const val SEG_STALL_S = 8
    /** segments being fetched ahead right now (a second request for the same one must not take a download slot while it waits) */
    private val prefetching = ConcurrentHashMap.newKeySet<String>()

    private val sources = ConcurrentHashMap<String, MediaSource>()
    private val files = ConcurrentHashMap<String, FileEntry>()

    // ── Setup / settings ──────────────────────────────────────────────────────

    fun init(cacheDir: String) {
        val base = File(cacheDir)
        prefsFile = File(base, "media_server.json")
        runCatching { FreeProxies.init(base) }
        runCatching { PluginVideoRelay.init(base) }
        prefs = (runCatching { prefsFile?.takeIf { it.exists() }?.let { json.decodeFromString<MediaServerPrefs>(it.readText()) } }
            .getOrNull() ?: MediaServerPrefs()).let {
            var q = it.copy(maxCacheMb = it.maxCacheMb.coerceIn(256, HARD_MAX_MB))
            if (q.ver < 2) q = q.copy(ver = 2, mode = if (q.mode == "headers") "hls" else q.mode, prefetchSegments = maxOf(q.prefetchSegments, 30))
            // v3: files are kept in 8 MB pieces and only a window around the playing position is kept on disk
            if (q.ver < 3) q = q.copy(ver = 3, readAheadMb = if (q.readAheadMb >= 1024 || q.readAheadMb == 0) 256 else q.readAheadMb)
            // v4: aggressive read-ahead (512 MB) - a value that was still the old default (256 MB or less) is raised once
            if (q.ver < 4) q = q.copy(ver = 4, readAheadMb = if (q.readAheadMb in 1..256) 512 else q.readAheadMb)
            // v5: the 1 GB read-ahead of 1.5.16/1.5.17 goes back to the 512 MB default
            if (q.ver < 5) q = q.copy(ver = 5, readAheadMb = if (q.readAheadMb == 1024) 512 else q.readAheadMb)
            q
        }
        prefetchLimit = segmentLimit(prefs.connections)
        val dir = File(base, "media_cache")
        dir.mkdirs()
        root = dir
        val sf = File(dir, "secret.key")
        secret = runCatching { if (sf.exists() && sf.length() >= 16) sf.readBytes() else null }.getOrNull()
            ?: ByteArray(32).also { java.security.SecureRandom().nextBytes(it); runCatching { sf.writeBytes(it) } }
        scope.launch { runCatching { trim() } }
        // Old entries go after "Keep hours" even if nothing is being played
        if (cleaner?.isActive != true) cleaner = scope.launch { while (true) { delay(10 * 60_000L); runCatching { trim() } } }
        if (monitor?.isActive != true) monitor = scope.launch {
            while (true) {
                // Nothing being played: no checks at all until a player asks for something (they ran every 2 seconds, day and night)
                if (!somethingPlays()) kotlinx.coroutines.withTimeoutOrNull(10 * 60_000L) { monitorWake.receive() }
                delay(MONITOR_MS); runCatching { checkPlayback() }
            }
        }
    }
    private val monitorWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private fun somethingPlays(): Boolean {
        val now = System.currentTimeMillis()
        return hlsPlay.isNotEmpty() || waits.isNotEmpty() || files.values.any { !it.warmOnly && now - it.lastAccess <= IDLE_STOP_MS }
    }
    /** True while a file is being loaded for a player (also while the player is paused and the read-ahead fills up). */
    fun isLoading(): Boolean = files.values.any { it.worker != null && !it.complete && !it.stop }
    @Volatile private var monitor: kotlinx.coroutines.Job? = null
    /** How often the read-ahead is checked and topped up. It was 5 s, which is a long time to notice that a downloader has died. */
    private const val MONITOR_MS = 2_000L
    /**
     * How long a file is kept warm after the last read from a player. The read-ahead is topped up for this long, so a pause, a
     * seek that takes a while, or a player that went quiet for a moment finds the window already filled when it comes back. After
     * it, the file is left alone (its downloader stops, and the cache is trimmed as usual).
     */
    private const val IDLE_STOP_MS = 30 * 60_000L

    /**
     * Every 2 seconds: where is each player now? Files - the lowest position of the connections reading it; HLS - the last
     * segment asked for. The read-ahead window after that position is topped up (a stopped downloader is started again, the
     * download is pointed at the first missing piece after the position, the next segments are queued). This runs for
     * [IDLE_STOP_MS] after the last activity on a file.
     */
    private fun checkPlayback() {
        if (halted || (!prefs.enabled && files.values.none { PluginVideoRelay.has(it.src.url) })) return
        val now = System.currentTimeMillis()
        // Next episode: at 80 % of an episode that is being watched, the next one is searched and its best link opened ahead of time
        for (e in files.values) {
            if (e.nextPrepared || e.warmOnly || e.total <= 0 || now - e.lastAccess > 60_000L || e.readers.isEmpty()) continue
            val pos = playPos(e)
            if (!e.nearEnd.reached(pos, e.total, now)) continue
            e.nextPrepared = true
            val ref = TitleLinks.refOf(e.id) ?: continue
            if (ref.type == "movie" || ExternalIds.parse(ref.id)?.episode == null) continue
            runCatching { TitleLinks.prepareNext?.invoke(ref) }
        }
        for (e in files.values) {
            if (e.warmOnly || now - e.lastAccess > IDLE_STOP_MS || e.passthrough || !e.ready || e.complete || e.total <= 0 || !e.ranges || e.isPlaylist) continue
            // The viewer went on to another video: this one stops loading (it took the bandwidth of the one being watched, and filled
            // the cache with what nobody sees). It goes on when it is asked for again.
            if (now - e.lastAccess > 20_000L && files.values.any { it !== e && !it.warmOnly && now - it.lastAccess < 10_000L }) {
                if (!e.stop) { e.stop = true; ServerState.info("[MediaServer] ${hostOf(e.url)}: another video is playing now - no more read-ahead for this one") }
                continue
            }
            val pos = playPos(e)
            // speeds over the last check (2 s), smoothed (the player reads in bursts: its average is the video's bitrate)
            val dlNow = e.dlBytes.get(); val outNow = e.outBytes.get()
            val sec = MONITOR_MS / 1000.0
            e.dlRate = e.dlRate * 0.6 + ((dlNow - e.lastDl) / sec) * 0.4
            // (a pause says nothing about the video: the rate stays what it was, or what is ready looked like twenty minutes' worth)
            if (outNow != e.lastOut || now - e.lastAccess < 6_000L) e.outRate = e.outRate * 0.85 + ((outNow - e.lastOut) / sec) * 0.15
            e.lastDl = dlNow; e.lastOut = outNow
            // The part kept behind the player is cleaned up here too (it used to happen only when the main download wrote, which
            // a window filled by the extra connections may not do for a long time - and the window can now be bigger)
            runCatching { trimBehind(e) }
            val ahead = aheadFor(e).takeIf { it > 0 } ?: e.total
            val want = minOf(e.total, pos + ahead)
            val contiguous = e.have.contiguousEnd(pos) - pos
            logHealth(e, contiguous, now)
            considerProxies(e, contiguous, want - pos, now)
            if (e.have.firstGapFrom(maxOf(pos, e.floor)) >= want) continue // the window is full
            if (e.error != null && e.worker == null) e.error = null
            if (e.worker == null) { e.stop = false; ensureWorker(e); continue }
            if (atRest(e)) continue // enough is ready: the main connection alone goes on until it has run down
            startBoosters(e)
            // Running low (under 24 MB or ~10 s of the video ready): the first missing part goes to the main download - but only
            // when no connection is already on it, and not more often than every 15 s (each move is a new request to the host;
            // moving it every 5 s while the window refilled made it fetch the same parts as the extra connections, over and over)
            val low = maxOf(24L * 1_048_576L, (e.outRate * 10).toLong())
            val gap = e.have.firstGapFrom(maxOf(pos, e.floor))
            if (contiguous < low && gap < want && !isClaimed(e, gap) && mainSpot(e) !in (gap - 1)..(gap + NEAR_SEG) &&
                (now - e.lastFocusAt > 15_000 || contiguous < 2L * ChunkStore.CHUNK) && (!isHeavy(e) || contiguous < 16L * 1_048_576L)) {
                e.lastFocusAt = now
                e.focus = gap
            }
        }
        logWaits(now)
        leaveBehind(now)
        for ((pk, v) in hlsPlay) {
            val quiet = now - v.third
            if (quiet > PAUSE_DEEP_MS) { hlsPlay.remove(pk); continue }
            val src = sourceFor(v.first) ?: continue
            if (quiet < 20_000L) logPieces(v.first, pk, v.second, now)
            // paused (no segment asked for lately): fetch more segments ahead than while playing
            prefetch(v.first, src, pk, v.second + 1, deep = quiet >= PAUSE_QUIET_MS)
        }
    }
    @Volatile private var cleaner: kotlinx.coroutines.Job? = null

    /**
     * Every 15 s while a file plays: what is ready after the reading position, how fast the host sends and how fast the player
     * reads (its average = the video's bitrate). A warning when the player is about to run dry and the host is the reason.
     */
    private fun logHealth(e: FileEntry, contiguous: Long, now: Long) {
        if (isUnwatched(e) || now - e.lastHealthLog < 15_000) return
        e.lastHealthLog = now
        val mb = 1_048_576.0
        // the file's own rate (size / running time) where it is known: the player reads in bursts
        val rate = fileRate(e) ?: e.outRate
        val secs = if (rate > 64 * 1024) contiguous / rate else Double.NaN
        val lanes = e.crew?.let { c -> if (c.resting) 0 else (c.lanes.get() - c.joining.get()).coerceAtLeast(0) } ?: 0
        // ready as well, but only after a gap that is still being fetched
        val later = readyAfterGaps(e, maxOf(playPos(e), e.floor) + contiguous)
        // the window is full: only the main connection still works
        val rest = e.full && !e.complete
        val conns = if (rest) 1 else 1 + e.boosters.get() + lanes
        val line = "[MediaServer] ${hostOf(e.url)}: ${"%.0f".format(contiguous / mb)} MB ready ahead" +
            (if (!secs.isNaN()) " (~${"%.0f".format(secs)} s)" else "") +
            (if (later >= 4 * 1_048_576L) " and ${"%.0f".format(later / mb)} MB more behind a gap" else "") +
            ", host ${"%.1f".format(e.dlRate / mb)} MB/s on $conns connection(s)" +
            (if (rest) "" else if (lanes > 0) " ($lanes through free proxies)" else if (prefs.freeProxies) " (none through free proxies)" else "") + ", player reads ${"%.1f".format(e.outRate / mb)} MB/s"+
            (aheadFor(e).takeIf { it > 0 }?.let { w -> ", window ${"%.0f".format(w / mb)} MB" + (if (w > aheadBytes()) " while paused" else "") } ?: "") +
            (if (rest) " - full, the extra connections rest until ${"%.0f".format(refillMark(e, aheadFor(e)) / mb)} MB are left" else "")
        // (a player filling its own buffer reads as fast as it gets: that says nothing about the video)
        if (!secs.isNaN() && secs < 10 && e.outRate > 64 * 1024 && e.dlRate < rate * 1.1 && !e.complete && (fileRate(e) != null || now - e.waitSeen < 5_000L))
            ServerState.warn("$line - the host is slower than the video: it will buffer (try fewer apps on the network, more connections, or another link)")
        else ServerState.info(line)
    }

    /** Bytes per second of the video itself, when its running time is known. */
    private fun fileRate(e: FileEntry): Double? {
        if (e.total <= 0) return null
        val sec = SizeProbe.seconds(e.url) ?: SizeProbe.seconds(e.src.url) ?: MkvProbe.knownDuration(e.url) ?: MkvProbe.knownDuration(e.src.url) ?: return null
        return if (sec >= 60) e.total / sec else null
    }

    /** What lies on disk inside the window after [from], where the first gap is. */
    private fun readyAfterGaps(e: FileEntry, from: Long): Long {
        val to = minOf(e.total, maxOf(playPos(e), e.floor) + (aheadFor(e).takeIf { it > 0 } ?: e.total))
        return if (from >= to) 0L else e.have.within(from, to)
    }

    /** Playlists whose viewer went on to something else. */
    private val leftBehind = ConcurrentHashMap.newKeySet<String>()

    /**
     * A stream nobody asks for any more is either paused (its read-ahead goes on filling, see [PAUSE_DEEP_MS]) or was left. It was
     * left when something else of the same title is being asked for: another link picked from the list, or another resolution of
     * the same link. Its read-ahead ends then - it took bandwidth from the one that plays, and new links were looked for on its
     * behalf when it failed.
     */
    private fun leaveBehind(now: Long) {
        if (hlsPlay.size < 2) return
        val all = hlsPlay.entries.map { it.key to it.value }
        val title = all.associate { (pk, v) -> pk to (TitleLinks.refOf(v.first)?.let { "${it.type}:${it.id}" } ?: v.first) }
        for ((pk, v) in all) {
            val newer = all.filter { (k, o) -> k != pk && title[k] == title[pk] && o.third > v.third }
            val gone = newer.any { (_, o) -> o.third - v.third > if (o.first == v.first) 45_000L else 5_000L }
            if (gone && hlsPlay.remove(pk, v)) { if (leftBehind.size > 500) leftBehind.clear(); leftBehind.add(pk) }
        }
    }

    private val piecesTold = ConcurrentHashMap<String, Long>()

    /** The same for a stream in pieces, once a minute: where the player is and how much is ready. */
    private fun logPieces(id: String, pk: String, at: Int, now: Long) {
        if (now - (piecesTold[pk] ?: 0L) < 60_000L) return
        if (piecesTold.size > 500) piecesTold.clear()
        piecesTold[pk] = now
        val list = playlistSegs[pk] ?: return
        var ready = 0
        while (at + 1 + ready < list.size && ready < 200 && segFile(id, list[at + 1 + ready]).exists()) ready++
        val secs = shapes[pk]?.times?.drop(at + 1)?.take(ready)?.sum()?.toInt() ?: 0
        ServerState.info("[MediaServer] ${linkLabel(id, pk.substringAfter('|'))}: at piece ${at + 1} of ${list.size}, $ready ready ahead" + if (secs > 0) " (~$secs s)" else "")
    }

    /** Reloads the saved settings (after a backup import). */
    fun reload(cacheDir: String) = init(cacheDir)

    fun updatePrefs(p: MediaServerPrefs) {
        val clean = p.copy(
            mode = if (p.mode in setOf("headers", "hls", "all")) p.mode else "hls",
            prefetchSegments = p.prefetchSegments.coerceIn(0, 60),
            readAheadMb = p.readAheadMb.coerceIn(0, MAX_READ_AHEAD_MB),
            connections = p.connections.coerceIn(1, 20),
            maxCacheMb = p.maxCacheMb.coerceIn(256, HARD_MAX_MB),
            keepHours = p.keepHours.coerceIn(1, 24 * 365),
        )
        prefs = clean
        prefetchLimit = segmentLimit(clean.connections)
        runCatching { prefsFile?.writeTextAtomic(json.encodeToString(clean)) }
            .onFailure { ServerState.warn("Failed to save media_server.json: ${it.message}") }
    }

    fun shutdown() {
        // The check every 2 seconds went on after "Stop" and started the downloads again, for up to half an hour (data, battery)
        halted = true
        files.values.forEach { it.stop = true }
        hlsPlay.clear()
    }

    /** The bridge runs (again). */
    fun resume() { halted = false }
    @Volatile private var halted = false

    fun stats(): MediaServerStats {
        val dir = root
        val size = dir?.let { dirSize(it) } ?: 0L
        val entries = dir?.listFiles()?.count { it.isDirectory && it.name != SOURCES_DIR } ?: 0
        return MediaServerStats(entries, size, files.values.count { it.worker != null }, served.get())
    }

    fun clearCache(): Int {
        val dir = root ?: return 0
        files.values.forEach { it.stop = true }
        files.clear()
        var n = 0
        dir.listFiles()?.forEach { if (it.isDirectory) { it.deleteRecursively(); n++ } }
        segLocks.clear(); playlistCache.clear(); playlistSegs.clear(); shapes.clear(); segPos.clear(); sources.clear()
        return n
    }

    private fun capBytes(): Long = prefs.maxCacheMb.coerceIn(256, HARD_MAX_MB) * 1024L * 1024L

    private fun dirSize(f: File): Long =
        if (f.isFile) f.length() else (f.listFiles()?.sumOf { dirSize(it) } ?: 0L)

    private fun lastUsed(d: File): Long = files[d.name]?.lastAccess?.takeIf { it > 0 } ?: d.lastModified()

    private val evictLock = Any()
    @Volatile private var sizeCache = 0L
    @Volatile private var sizeAt = 0L

    /**
     * Keeps the cache folder under its limit by deleting previously cached items, least recently used
     * first, until [extra] more bytes fit. The entry [keepId] (the one being written) is never deleted
     * as a whole; if it is still too big, its oldest HLS segments go. [extra] > 0 means that entry is
     * about to be (re)allocated at that size, so its current size is not counted.
     * Returns true when [extra] bytes fit afterwards.
     */
    private fun makeRoom(extra: Long, keepId: String?): Boolean = synchronized(evictLock) {
        val dir = root ?: return false
        val cap = capBytes()
        val nowMs = System.currentTimeMillis()
        // (walking the whole folder is not free: the answer is reused for a few seconds, not one)
        var total = if (extra <= 0 && nowMs - sizeAt < 4_000L) sizeCache else dirSize(dir).also { sizeCache = it; sizeAt = nowMs }
        if (extra > 0 && keepId != null) total -= dirSize(File(dir, keepId))
        if (total + extra <= cap) return true
        val victims = dir.listFiles()?.filter { it.isDirectory && it.name != keepId && it.name != SOURCES_DIR }?.sortedBy { lastUsed(it) } ?: emptyList()
        for (d in victims) {
            if (total + extra <= cap) break
            // never the one somebody is watching right now
            if (files[d.name]?.let { !it.warmOnly && nowMs - it.lastAccess < 60_000L } == true) continue
            val sz = dirSize(d)
            files.remove(d.name)?.stop = true
            d.deleteRecursively()
            total -= sz
        }
        if (total + extra > cap && keepId != null && extra <= 0) {
            val segs = File(dir, "$keepId/hls").listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: emptyList()
            for (f in segs) {
                if (total <= cap) break
                total -= f.length(); f.delete()
            }
        }
        total + extra <= cap
    }

    /** Deletes expired entries, then the least recently used ones while the folder is over its limit. */
    private fun trim() {
        val dir = root ?: return
        val now = System.currentTimeMillis()
        val ttl = prefs.keepHours * 3_600_000L
        val busyMs = 3 * 60_000L
        val entries = dir.listFiles()?.filter { it.isDirectory && it.name != SOURCES_DIR } ?: return
        // link records nobody asked for in two days (or the keep time, when that is longer)
        runCatching {
            val old = now - maxOf(ttl, 48 * 3_600_000L)
            File(dir, SOURCES_DIR).listFiles()?.forEach { if (it.isFile && it.lastModified() < old) it.delete() }
        }
        entries.filter { now - lastUsed(it) > busyMs && now - lastUsed(it) > ttl }
            .forEach { files.remove(it.name)?.stop = true; it.deleteRecursively() }
        makeRoom(0, null)
    }

    // ── Rewriting streams ─────────────────────────────────────────────────────

    internal val OWN_PATH = Regex("^https?://[^/]+/(proxy/|decrypt|init_decrypt|media/|relay/)", RegexOption.IGNORE_CASE)

    /**
     * Other addresses of the same file, tried when the given one answers a range request with the whole file:
     * the fast Pixeldrain mirror (cdn.pixeldrain.eu.cc, no download limit) has Pixeldrain's own API address behind
     * it, which honours range requests.
     */
    internal fun alternatesOf(url: String): List<String> {
        val m = Regex("^https?://cdn\\.pixeldrain\\.eu\\.cc/([A-Za-z0-9_-]+)(?:[/?#].*)?$", RegexOption.IGNORE_CASE).find(url) ?: return emptyList()
        val id = m.groupValues[1]
        return listOf("pixeldrain.com", "pixeldrain.dev", "pixeldrain.net").map { "https://$it/api/file/$id" }
    }

    /** Result of [probeRanges]: [url] answers a range request with 206; [total] is the file size, -1 when unknown. */
    private class RangeProbe(val url: String, val total: Long)

    /**
     * Finds out whether a file that answered the open-ended "bytes=0-" with a plain 200 can seek after all. Tried, in order,
     * on the address itself, on the file its redirects end at ([finalUrl], e.g. a CDN node with its own address) and on the
     * known alternates: a closed range at the start ("bytes=0-1"), then a closed range in the middle of the file (some
     * servers only ignore ranges that start at 0). The first address that answers 206 with the bytes asked for wins.
     * [length] is the size the 200 response announced (-1 unknown): it places the mid-file probe.
     */
    private fun probeRanges(e: FileEntry, client: okhttp3.OkHttpClient, finalUrl: String?, length: Long): RangeProbe? {
        val candidates = (listOf(e.url) + listOfNotNull(finalUrl) + alternatesOf(e.url)).distinct()
        for (u in candidates) {
            val starts = if (length > 4_000_000L) listOf(0L, (length / 2)) else listOf(0L)
            for (start in starts) {
                val total = runCatching {
                    client.newCall(requestFor(e.src, u, "bytes=$start-${start + 1}")).execute().use { r ->
                        val cr = r.header("Content-Range")
                        if (r.code == 206 && (parseStart(cr) ?: start) == start) (parseTotal(cr) ?: length) else null
                    }
                }.getOrNull()
                if (total != null) return RangeProbe(u, total)
            }
        }
        return null
    }

    /** True while a player is reading a file that is not fully downloaded yet (read within the last 20 s): background work should wait. */
    fun isStreaming(): Boolean {
        val now = System.currentTimeMillis()
        return files.values.any { !it.stop && !it.complete && now - it.lastAccess < 20_000L }
    }

    private fun hostOf(url: String): String = LinkUrl.host(url) ?: url

    /**
     * "Heavy" sources: a request costs the origin a lot (a self-hosted add-on that pulls the file from Telegram, a NAS...).
     * Every request holds a worker of the origin for as long as it is open and takes seconds to start, so eight connections plus
     * the restarts of a seek used up its workers and the playback stalled. Such a source gets few connections, long requests that
     * end by themselves and fewer restarts. A host is heavy when it is on the local network, or when its requests take over
     * [HEAVY_TTFB_MS] to start answering.
     */
    private class Ttfb { var avg = 0L; var seen = 0; var at = 0L }
    private val hostTtfb = ConcurrentHashMap<String, Ttfb>()
    private const val HEAVY_TTFB_MS = 1_500L
    private const val HEAVY_CONNECTIONS = 3
    /** Length of one request to a heavy source, and how many 8 MB segments an extra connection takes in one request. */
    private const val HEAVY_REQUEST = 64L * 1024 * 1024
    private const val HEAVY_SEGMENTS = 4
    /** The first requests to a host include DNS, TCP and TLS set-up (eight at once on a phone): they say nothing about the host, so they are not counted. */
    private const val TTFB_WARMUP = 8
    private const val TTFB_MIN_SAMPLES = 4
    /** A host that has not been asked for this long is judged again from scratch. */
    private const val TTFB_FORGET_MS = 5 * 60_000L

    private fun noteTtfb(url: String, ms: Long) {
        if (hostTtfb.size > 2_000) hostTtfb.clear()
        val t = hostTtfb.getOrPut(hostOf(url)) { Ttfb() }
        synchronized(t) {
            val now = System.currentTimeMillis()
            if (now - t.at > TTFB_FORGET_MS) { t.avg = 0L; t.seen = 0 }
            t.at = now
            t.seen++
            if (t.seen <= TTFB_WARMUP) return
            // a single slow answer moves the average only a little (and is capped), so one hiccup cannot make a host heavy
            val m = minOf(ms, 6_000L)
            t.avg = if (t.avg == 0L) m else (t.avg * 3 + m) / 4
        }
    }

    private fun isHeavy(e: FileEntry): Boolean {
        val h = hostOf(e.url)
        if (isPrivateHost(h) && !proxiesForLocalTest) return true
        val t = hostTtfb[h] ?: return false
        return synchronized(t) {
            System.currentTimeMillis() - t.at <= TTFB_FORGET_MS && t.seen >= TTFB_WARMUP + TTFB_MIN_SAMPLES && t.avg > HEAVY_TTFB_MS
        }
    }

    /**
     * host -> [when it last refused, connections allowed now, when that was last raised, when it was last logged].
     * A host that refuses (429 / 503 / a plain 200 to a range request) gets one connection fewer than were open, never fewer than
     * [REFUSED_MIN]; while it stays quiet the allowance grows by one every [REFUSED_PROBE_MS] until the setting is reached again.
     * (It used to be a fixed 3 connections for two minutes after a single refusal, whatever the setting.)
     */
    private val hostRefused = ConcurrentHashMap<String, LongArray>()
    private const val REFUSED_MIN = 1
    /** host -> how many connections it took the last time (100 = as many as wanted), and when that was. */
    private val hostTakes = ConcurrentHashMap<String, Pair<Long, Long>>()
    private const val TAKES_MS = 12 * 60 * 60_000L
    private const val REFUSED_PROBE_MS = 15_000L
    private const val REFUSED_PROBE_MAX_MS = 120_000L
    /** A host that refused a connection this lately is asked seldom and for long stretches, see [strict]. */
    private const val STRICT_MS = 5 * 60_000L

    /**
     * The host has refused connections lately. Such a host mostly counts how many are open (a closed one for some seconds more) or
     * how often it is asked: many small requests side by side - the best way to use a host that takes them - then only make it refuse
     * more, the main connection too. Here each connection gets a long stretch of its own.
     */
    private fun strict(url: String): Boolean = hostRefused[hostOf(url)]?.let { System.currentTimeMillis() - it[0] < STRICT_MS } == true

    /** A host answered a download with something other than 206 (rate limit, too many connections, blocked, ranges ignored). */
    private fun noteRefused(url: String, code: Int, open: Int, others: Int = -1) {
        if (hostRefused.size > 500) hostRefused.clear()
        if (hostTakes.size > 1_000) hostTakes.clear()
        val h = hostOf(url)
        // last refusal, connections allowed, last change, last log line, wait until one more is tried, how many more then
        val t = hostRefused.getOrPut(h) { longArrayOf(0L, Long.MAX_VALUE, 0L, 0L, REFUSED_PROBE_MS, 1L) }
        val now = System.currentTimeMillis()
        synchronized(t) {
            // Refused again at the next try: that try comes later each time
            if (t[0] > 0 && now - t[0] > 3_000L) { t[4] = minOf(t[4] * 2, REFUSED_PROBE_MAX_MS); t[5] = 1L }
            // a burst of refusals from connections opened before the first one counts once
            if (others >= 0) {
                // the ones that were not refused are what the host takes (the last refusal of a burst leaves the right number)
                t[1] = maxOf(REFUSED_MIN.toLong(), minOf(t[1], others.toLong()))
                t[2] = now
            } else if (now - t[0] > 3_000L) {
                val base = minOf(t[1], open.toLong().coerceAtLeast(1L))
                t[1] = maxOf(REFUSED_MIN.toLong(), base - 1)
                t[2] = now
            }
            t[0] = now
            hostTakes[h] = maxOf(2L, t[1]) to now
            if (now - t[3] > 30_000L) {
                t[3] = now
                ServerState.warn("[MediaServer] $h answered HTTP $code to a download request - using ${t[1]} connections to it for now, trying more later")
            }
        }
    }

    /** Connections this host may have right now, or [limit] when it never refused (or has been quiet long enough to be trusted again). */
    private fun refusedCap(url: String, limit: Int): Int {
        val h = hostOf(url)
        // (what it took the last time is where the next film begins)
        val t = hostRefused[h] ?: hostTakes[h]?.takeIf { it.first < limit && System.currentTimeMillis() - it.second < TAKES_MS }?.let { k ->
            hostRefused.getOrPut(h) { longArrayOf(k.second, k.first, System.currentTimeMillis(), 0L, 2 * REFUSED_PROBE_MS, 1L) }
        } ?: return limit
        return synchronized(t) {
            val now = System.currentTimeMillis()
            if (t[1] < limit && now - maxOf(t[0], t[2]) >= t[4]) {
                // (it took the last one: the next ones come sooner, and more at a time)
                if (t[2] > t[0]) { t[4] = maxOf(REFUSED_PROBE_MS, t[4] / 2); t[5] = minOf(4L, t[5] * 2) }
                t[1] = minOf(limit.toLong(), t[1] + t[5]); t[2] = now
            }
            // (kept for a while after that: how it wants to be asked does not change with the number, see [strict])
            if (t[1] >= limit) { if (now - t[0] > STRICT_MS) { hostRefused.remove(h); hostTakes[h] = 100L to now }; limit } else t[1].toInt()
        }
    }

    /** Connections allowed for this file (main download included). */
    private fun connectionsFor(e: FileEntry): Int {
        // A heavy source gets fewer connections, but never fewer than half of what was asked for (3 at the floor): each connection
        // now streams for a long stretch instead of making a request per piece, so the load a heavy origin sees is a fraction of
        // what it was, and pinning the whole file to 3 connections made a 16-connection setting worth nothing on a host that was
        // merely slow to answer its first byte.
        val n = if (isHeavy(e)) minOf(prefs.connections, maxOf(HEAVY_CONNECTIONS, prefs.connections / 2)) else prefs.connections
        // Not all at once on a host nobody knows yet: a dozen connections in the same moment is what makes some refuse everything
        // for a while. The first few are at work at once, all of them after three seconds.
        val now = System.currentTimeMillis()
        val known = hostTakes[hostOf(e.url)] != null
        val ramp = if (known || e.readyAt == 0L) n else minOf(n, 5 + (3 * (now - e.readyAt) / 1000).toInt())
        return refusedCap(e.url, stalledCap(e.url, ramp))
    }

    /**
     * host -> [connections allowed, until when]. Extra connections that kept missing [SLOW_PIECE_MS] on their piece say the host
     * cannot carry them: the allowance drops (never below [REFUSED_MIN]) for a couple of minutes instead of every connection being
     * thrown at a host that cannot use them and the player waiting for a piece none of them finishes.
     */
    private val hostStalled = ConcurrentHashMap<String, LongArray>()
    private const val STALL_CAP_MS = 120_000L
    private const val STALL_MIN = 2L

    private fun noteStall(url: String) {
        if (hostStalled.size > 500) hostStalled.clear()
        val t = hostStalled.getOrPut(hostOf(url)) { longArrayOf(Long.MAX_VALUE, 0L) }
        val now = System.currentTimeMillis()
        var was = Long.MAX_VALUE
        var nowCap = 0L
        synchronized(t) {
            if (now > t[1]) t[0] = Long.MAX_VALUE
            was = t[0]
            t[0] = maxOf(STALL_MIN, minOf(t[0], prefs.connections.toLong()) - 1)
            t[1] = now + STALL_CAP_MS
            nowCap = t[0]
        }
        // once per change, not once per missed piece
        if (was != nowCap) {
            ServerState.warn("[MediaServer] ${hostOf(url)} is not delivering 512 KB in ${SLOW_PIECE_MS / 1000} s - using $nowCap connection(s) to it for a while")
        }
    }

    private fun stalledCap(url: String, limit: Int): Int {
        val t = hostStalled[hostOf(url)] ?: return limit
        return synchronized(t) {
            val now = System.currentTimeMillis()
            if (now > t[1]) { hostStalled.remove(hostOf(url)); limit } else minOf(limit, t[0].toInt())
        }
    }

    /**
     * A playlist, also when it starts with a byte-order mark: some servers write one before "#EXTM3U", and such a playlist was
     * refused as "not a playlist" (players skip the mark).
     */
    internal fun isM3u(text: String?): Boolean = text != null && text.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")

    // ── Playlists read while the list was prepared (the quality check), handed to the player's first request ──
    // A signed playlist link can be good for a single read, or for a very short time: read by the quality check, the same link
    // was refused when the player then asked for it, and the bridge answered "502". The first request of the player now gets the
    // copy that was just read (once, within 3 minutes); every later request reads the link again as before.
    private class ReadPlaylist(val at: Long, val finalUrl: String, val text: String)
    private val readPlaylists = ConcurrentHashMap<String, ReadPlaylist>()

    internal fun rememberPlaylist(url: String, finalUrl: String, text: String) {
        if (text.length > 2_000_000) return
        // a live playlist moves on every few seconds: only lists of renditions and finished videos are kept
        if (!text.contains("#EXT-X-STREAM-INF") && !text.contains("#EXT-X-ENDLIST")) return
        if (readPlaylists.size > 200) readPlaylists.clear()
        readPlaylists[url] = ReadPlaylist(System.currentTimeMillis(), finalUrl, noBom(text))
    }

    /** The copy read a moment ago (final address, text), taken once. */
    internal fun takeReadPlaylist(url: String): Pair<String, String>? =
        readPlaylists.remove(url)?.takeIf { System.currentTimeMillis() - it.at < 180_000L }?.let { it.finalUrl to it.text }

    /** The playlist text without a leading byte-order mark. */
    internal fun noBom(text: String): String = text.removePrefix("\uFEFF")

    /** A short, single-line sample of an answer for the log. */
    internal fun sample(text: String): String = text.take(120).replace(Regex("\\s+"), " ").trim()

    internal fun looksLikeHls(url: String, linkType: String?): Boolean =
        linkType.equals("M3U8", true) || url.substringBefore('?').endsWith(".m3u8", true) || url.contains(".m3u8", true)

    /**
     * An HLS link whose address does not say so: the extension marks it as a playlist (CloudStream's link type M3U8), but there
     * is no ".m3u8" anywhere in it - AniPM's signed https://media.settlar.io/v1/object/… links, for one. CloudStream's player is
     * told the type; a Stremio player is not (an answer has no field for it) and goes by the address, takes it for a video file
     * and fails. Such a link is never handed out as it is.
     */
    internal fun isHiddenHls(s: StremioStream): Boolean {
        val url = s.url ?: return false
        return s.info?.linkType.equals("M3U8", true) && url.startsWith("http", true) && !url.contains(".m3u8", true) &&
            s.externalUrl == null && s.infoHash == null && s.ytId == null && s.clearkey == null
    }

    /** The stream pointed at this bridge's media server when it qualifies; otherwise unchanged. */
    fun rewrite(s: StremioStream, base: String, forWeb: Boolean = false, runtimeMin: Int = 0): StremioStream {
        // one rendition of "List every quality separately": the master goes through the relay, which hands it out with that
        // resolution only (and its sound / subtitle groups); where the relay cannot take it, the adaptive master is played
        pinOf(s.url)?.let { h ->
            val plain = s.copy(url = stripPin(s.url!!))
            Relay.rewrite(plain, base, forWeb, runtimeMin, force = true, pinHeight = h)?.let { return it }
            return rewrite(plain, base, forWeb, runtimeMin)
        }
        val out = rewriteFor(s, base, forWeb, runtimeMin)
        // left as it was, though the player could not tell it is a playlist: it goes out through the relay, whose address
        // ends in ".m3u8" (whatever the relay / media server settings say; the relay passes it through, nothing is stored)
        if (out.url == s.url && isHiddenHls(s)) Relay.rewrite(s, base, forWeb, runtimeMin, force = true)?.let { return it }
        // The website plays in a browser, which cannot send an extension's headers and reads a playlist only from a server that allows
        // it: such a link has to come through this bridge, or it does not play there at all (whatever the two switches say)
        if (forWeb && out.url == s.url && s.url != null) {
            val headers = s.behaviorHints?.proxyHeaders?.request.orEmpty()
            if (looksLikeHls(s.url, s.info?.linkType) || (headers.isNotEmpty() && HeaderNeed.verdict(s.url, headers) != false))
                Relay.rewrite(s, base, forWeb, runtimeMin, force = true)?.let { return it }
        }
        return out
    }

    private fun rewriteFor(s: StremioStream, base: String, forWeb: Boolean, runtimeMin: Int): StremioStream {
        val p = prefs
        // Relay on: links that need headers go to it (with the media server on too, it picks one of the two when playback starts).
        // A link whose bytes come from the extension's own video interceptor has to stay with this server: the relay does not run it.
        if (p.relay && !PluginVideoRelay.has(s.url)) Relay.rewrite(s, base, forWeb, runtimeMin)?.let { return it }
        // (such a link plays nowhere else, so it is served even with the media server switched off)
        if ((!p.enabled && !PluginVideoRelay.has(s.url)) || root == null) return s
        val url = s.url ?: return s
        // "Every link": this bridge's own DASH -> HLS converter (clear-key channels) is served by the media server too: it reads the
        // playlists from this device (never through the internet tunnel) and keeps the segments it hands out
        if (p.mode == "all" && p.cacheHls && s.externalUrl == null && s.infoHash == null && s.ytId == null &&
            url.startsWith("http", true) && url.contains("/proxy/mpd/manifest.m3u8")) {
            val local = "http://127.0.0.1:${ServerState.serverPort}/proxy/mpd/manifest.m3u8" + url.substringAfter("/proxy/mpd/manifest.m3u8")
            val lid = register(local, emptyMap())
            return s.copy(url = "$base/media/$lid/pl/${token(lid, local)}.m3u8", behaviorHints = s.behaviorHints?.copy(proxyHeaders = null))
        }
        // The website's player (hls.js) reads playlists with XHR, which a browser only allows from a server that sends CORS headers:
        // every HLS link goes through this bridge for it, whatever the mode, and the upstream rule below does not apply
        val webHls = forWeb && looksLikeHls(url, s.info?.linkType)
        // An upstream addon's links are left alone - except those pointing at a private home-network address (a self-hosted addon on
        // 192.168.x.x): a phone away from home cannot open them, so this bridge (which can reach them) serves them
        val lanUpstream = s.info?.linkType == "UPSTREAM" && isPrivateHost(LinkUrl.host(s.url))
        // "Every link" mode serves the stremio add-ons' links as well; the other modes leave them alone
        if (s.info?.linkType == "UPSTREAM" && !lanUpstream && !webHls && p.mode != "all") return s
        if (s.externalUrl != null || s.infoHash != null || s.ytId != null || s.clearkey != null) return s
        if (!url.startsWith("http", true) || OWN_PATH.containsMatchIn(url)) return s
        val host = LinkUrl.host(url) ?: return s
        val loop = isLoopbackUrl(url)
        // An extension's own local server (127.0.0.1:port): only its playlists are taken over (below), and never this server itself
        if (loop && (LinkUrl.port(url) == ServerState.serverPort || !looksLikeHls(url, s.info?.linkType))) return s
        if (!loop && ServerState.isOwnUrl(url)) return s
        if (url.substringBefore('?').endsWith(".mpd", true) || url.contains(".mpd?", true)) return s // own DASH proxy
        val headers = s.behaviorHints?.proxyHeaders?.request.orEmpty()
        val hls = looksLikeHls(url, s.info?.linkType)
        // The extension's own video interceptor serves this address (the site would answer 403): always kept here, whatever the mode
        val served = PluginVideoRelay.has(url)
        // A site whose Cloudflare check was solved: only this server can send the saved cookie + browser User-Agent, so its links are taken over in every mode
        val needsCf = !loop && runCatching { com.cncverse.stremiobridge.network.CfCookieStore.get(host) }.getOrNull() != null
        // "Free proxies for slow hosts" is for files that need no headers: they can only be helped when they are served from here
        val viaProxies = p.freeProxies && !hls && !loop && url.startsWith("https://", true) && !isPrivateHost(host) && LanePlan.lanes(p.connections) > 0
        if (!loop && !lanUpstream && !webHls && !served && p.mode == "headers" && headers.isEmpty() && !needsCf && !viaProxies) return s
        if (!loop && !lanUpstream && !served && p.mode == "hls" && headers.isEmpty() && !hls && !needsCf && !viaProxies) return s
        // an extension's local link is always kept here (its server forgets links quickly), whatever the HLS-cache switch says
        if (hls && !p.cacheHls && !lanUpstream && !webHls && !loop && !served) return s
        if (!hls && !p.cacheFiles && !lanUpstream && !served) return s
        if (!hls && SeekProbe.isArchiveUrl(url)) return s
        // The extension declares headers, but the host answered a plain request (see HeaderNeed): the link needs no help from this server.
        //
        // Not for a playlist. A playlist is a tree: the master is on one host and its variants and segments can be on others (AniPM:
        // the master on media.settlar.io, the variants on fetch.nexabloom.top with their own token), and the extension's headers
        // have to reach every request in it. The verdict comes from one probe of the first branch, made without those headers - so
        // for a playlist it proves nothing about the rest, and acting on it handed the player a bare URL whose children then
        // refused it. A playlist with declared headers is always served by this bridge now.
        if (!hls && !loop && !lanUpstream && !webHls && !needsCf && !viaProxies && headers.isNotEmpty() && (p.mode == "headers" || p.mode == "hls") &&
            HeaderNeed.verdict(url, headers) == false) return s
        val id = register(url, headers)
        // The extension's server may stop at any time: its playlists (and the first segments) are fetched and kept now
        // - in the background: the list does not wait for it (nine links of three extensions on one site, one after the other, held
        // a list for thirteen seconds). Only a link that does not look like a playlist is looked at first.
        if (loop && (if (hls) !warmLater(id, url) else !warmLocal(id, url))) return s
        val newUrl = if (hls) "$base/media/$id/pl/${token(id, url)}.m3u8" else "$base/media/$id/file/${fileName(url)}"
        return s.copy(
            url = newUrl,
            behaviorHints = s.behaviorHints?.copy(proxyHeaders = null),
        )
    }

    /** True when the playlist of this extension-local link is already saved on this device (it plays without the extension). */
    fun hasLocalCopy(url: String, headers: Map<String, String>): Boolean {
        if (!prefs.enabled) return false
        val sorted = headers.entries.sortedBy { it.key.lowercase() }.joinToString("\n") { it.key.lowercase() + ":" + it.value }
        val id = sha256(url + "\n" + sorted).take(20)
        return playlistCache.containsKey("$id|$url") || File(root ?: return false, "$id/playlist.m3u8").exists()
    }

    /**
     * Saves an extension-local HLS link the moment a search finds it (not when a player first asks): the extension's server keeps
     * only its last few streams and its token lives minutes, so the copy has to be made while the link is fresh. Safe to call
     * again for the same link; runs on the caller's thread, so call it from a background one.
     */
    fun warmLocalNow(url: String, headers: Map<String, String>): Boolean {
        if (!prefs.enabled || root == null) return false
        if (!isLoopbackUrl(url) || LinkUrl.port(url) == ServerState.serverPort || !looksLikeHls(url, null)) return false
        return warmLater(register(url, headers), url)
    }

    /** Saves playlists of extension-local links, two at a time: the extensions behind them often share one site. */
    private val localWarmer by lazy {
        java.util.concurrent.Executors.newFixedThreadPool(2) { r -> Thread(r, "save-local-links").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    }
    private val warming = ConcurrentHashMap.newKeySet<String>()
    /** Links called HLS that turned out to be something else (the plain relay plays those). */
    private val notPlaylists = ConcurrentHashMap.newKeySet<String>()
    /** port of an extension's server -> its site asked for a rest until then */
    private val warmRest = ConcurrentHashMap<Int, Long>()

    /** [warmLocal] in the background; false when the link is known not to be a playlist. */
    private fun warmLater(id: String, url: String): Boolean {
        val key = "$id|$url"
        if (key in notPlaylists) return false
        if (playlistCache.containsKey(key) || !warming.add(key)) return true
        runCatching {
            localWarmer.execute {
                try {
                    if (System.currentTimeMillis() >= (warmRest[LinkUrl.port(url)] ?: 0L)) warmLocal(id, url)
                } finally { warming.remove(key) }
            }
        }.onFailure { warming.remove(key) }
        return true
    }

    internal fun isPrivateHostOf(url: String): Boolean = isPrivateHost(LinkUrl.host(url))

    /** 10.x, 172.16-31.x, 192.168.x, link-local and *.local names: reachable only from the home network. */
    private fun isPrivateHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        if (h.endsWith(".local")) return true
        val o = h.split('.').mapNotNull { it.toIntOrNull() }
        if (o.size != 4) return false
        return o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) || (o[0] == 169 && o[1] == 254)
    }

    internal fun isLoopbackUrl(url: String): Boolean =
        LinkUrl.host(url).let { it == "127.0.0.1" || it == "localhost" || it == "::1" }

    /**
     * An extension's local HLS link (http://127.0.0.1:port/…/master.m3u8): its playlist is downloaded right away, while the
     * extension's server is still running, saved on disk and cached in memory for hours, and so is the playlist of the rendition
     * that will most likely play. No video: that starts when a player opens the link. It used to be up to 30 pieces of every
     * rendition of every such link of a list - hundreds of downloads from one site before anything was chosen. The site answered
     * "too many requests", and the video that was being watched at that moment had to share its download slots with them.
     */
    private fun warmLocal(id: String, url: String): Boolean {
        val src = sourceFor(id) ?: return false
        val key = "$id|$url"
        if (playlistCache.containsKey(key)) return true
        return try {
            val fin = arrayOfNulls<String>(1)
            val raw = String(fetchRemote(id, src, url, finalUrl = fin, maxBytes = MAX_PLAYLIST_BYTES).first)
            if (!isM3u(raw)) { if (notPlaylists.size > 2_000) notPlaylists.clear(); notPlaylists.add(key); throw IOException("not a playlist") }
            runCatching { File(File(root ?: return@runCatching, id).also { it.mkdirs() }, "playlist.m3u8").writeText(raw) }
            val useRaw = shapeMaster(raw, src.headers)
            val base = fin[0] ?: url
            playlistCache[key] = CachedPlaylist(System.currentTimeMillis(), rewritePlaylist(id, base, useRaw, key))
            if (useRaw.contains("#EXT-X-STREAM-INF")) warmVariants(id, src, base, useRaw, saveOnly = true)
            true
        } catch (t: Exception) {
            if (t.message?.startsWith("too big") == true) { if (notPlaylists.size > 2_000) notPlaylists.clear(); notPlaylists.add(key) }
            if (t.message?.startsWith("HTTP 429") == true) warmRest[LinkUrl.port(url)] = System.currentTimeMillis() + 20_000L
            // the extension's server is gone but an earlier run saved the playlist: that copy is used
            val saved = runCatching { File(root ?: return@runCatching null, "$id/playlist.m3u8").takeIf { it.exists() }?.readText() }.getOrNull()
            if (saved != null && isM3u(saved)) {
                val useRaw = shapeMaster(saved, src.headers)
                playlistCache[key] = CachedPlaylist(System.currentTimeMillis(), rewritePlaylist(id, url, useRaw, key))
                return true
            }
            ServerState.info("[MediaServer] ${linkLabel(id, url)}: a link could not be saved ahead (${t.message}) - it is loaded when it is played")
            false
        }
    }

    internal fun fileName(url: String): String {
        val last = LinkUrl.lastSegment(url)
        val clean = last.filter { it.isLetterOrDigit() || it in "._-" }.takeLast(60)
        return if (clean.contains('.')) clean else "video.mp4"
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    internal fun register(url: String, headers: Map<String, String>): String {
        val sorted = headers.entries.sortedBy { it.key.lowercase() }.joinToString("\n") { it.key.lowercase() + ":" + it.value }
        val id = sha256(url + "\n" + sorted).take(20)
        // Every link of every result list is registered here (hundreds per search) and nothing ever left the map: it grew for as
        // long as the app ran. Each source is also saved as source.json and read back by sourceFor, so the map can be emptied.
        // (not while a record is still waiting to be written: it could not be read back yet)
        if (sources.size > (if (root != null) 3_000 else 30_000) && pendingSourceWrites.get() == 0) sources.clear()
        pendingSourceWrites.incrementAndGet()
        if (sources.putIfAbsent(id, MediaSource(url, headers)) != null) { pendingSourceWrites.decrementAndGet(); return id }
        val dir = root ?: run { pendingSourceWrites.decrementAndGet(); return id }
        // One small file per link in one folder, written in the background. It used to be a folder per link, made and written
        // while the list was being answered: a 500-link list meant 500 folders and 500 file writes before the player got its
        // answer, and every one of those folders was then walked again and again by the cache-size check during playback.
        val src = MediaSource(url, headers)
        runCatching {
            sourceWriter.execute {
                try {
                    val f = File(File(dir, SOURCES_DIR).also { it.mkdirs() }, "$id.json")
                    if (!f.exists()) f.writeText(json.encodeToString(src))
                } catch (_: Exception) {
                } finally { pendingSourceWrites.decrementAndGet() }
            }
        }.onFailure { pendingSourceWrites.decrementAndGet() }
        return id
    }

    private const val SOURCES_DIR = "sources"
    private val pendingSourceWrites = java.util.concurrent.atomic.AtomicInteger(0)
    private val sourceWriter by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "media-sources").apply { isDaemon = true } }
    }

    internal fun sourceFor(id: String): MediaSource? {
        if (!id.matches(Regex("[0-9a-f]{20}"))) return null
        sources[id]?.let { return it }
        val dir = root ?: return null
        // the shared folder first, then the place older versions used (a folder per link)
        val f = File(dir, "$SOURCES_DIR/$id.json").takeIf { it.exists() } ?: File(dir, "$id/source.json")
        val loaded = runCatching { if (f.exists()) json.decodeFromString<MediaSource>(f.readText()) else null }.getOrNull() ?: return null
        // in use: it stays (records nobody asked for in two days are removed)
        runCatching { f.setLastModified(System.currentTimeMillis()) }
        sources[id] = loaded
        return loaded
    }

    // ── Signed URL tokens ─────────────────────────────────────────────────────

    private fun b64(text: String): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
    private fun unb64(text: String): String? = runCatching { String(java.util.Base64.getUrlDecoder().decode(text)) }.getOrNull()

    private fun sign(id: String, url: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal((id + "\n" + url).toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }

    /** "<base64 url>.<signature>" */
    internal fun token(id: String, url: String): String = b64(url) + "." + sign(id, url)

    /** The remote URL inside [tok] ("b64.sig" with an optional extension), or null when it is forged. */
    internal fun urlOfToken(id: String, tok: String): String? {
        val parts = tok.split('.')
        if (parts.size < 2) return null
        val url = unb64(parts[0]) ?: return null
        if (!java.security.MessageDigest.isEqual(sign(id, url).toByteArray(), parts[1].toByteArray())) return null
        return url
    }

    // ── HTTP clients ──────────────────────────────────────────────────────────

    private val baseClient by lazy {
        rawClientBuilder()
            // (a signed link refused here is asked for again over the other kind of address, see FamilyRetry)
            .addInterceptor(FamilyRetry)
            .build()
    }

    private fun rawClientBuilder() = okhttp3.OkHttpClient.Builder().dns(FamilyDns(null))
        // links served by an extension's own video interceptor (e.g. M4uHD's Abyss: virtual /mp4/... address whose
        // interceptor joins the numbered pieces) are answered by that interceptor instead of the network
        .addInterceptor(PluginVideoRelay)
        // Several connections per file / many HLS segments: keep them open for the next piece instead of
        // closing all but five and paying a new TCP + TLS handshake for every segment
        .connectionPool(okhttp3.ConnectionPool(48, 5, TimeUnit.MINUTES))
        // HTTP/1.1 only: over HTTP/2 OkHttp puts all the "parallel" connections of a file on ONE TCP connection
        // (multiplexed), so 8 connections downloaded no faster than one and a slow piece held up the others
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        // The extensions' own client connects the same way (IPv6 first where the network has it). This one used to go out
        // over IPv4: on a network where the two have different public addresses (mobile networks such as Jio) a link signed
        // for the address the extension asked from was refused here ("HTTP 403") - AniPM's media.settlar.io links, for one.
        .fastFallback(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)

    /** Hosts that answered only over one kind of address: true = IPv6, false = IPv4. */
    private val hostFamily = ConcurrentHashMap<String, Boolean>()

    /** The app's DNS, limited to one kind of address when [only] is set, or when [hostFamily] knows the host. */
    private class FamilyDns(private val only: Boolean?) : okhttp3.Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            val all = com.cncverse.stremiobridge.network.AppDns.lookup(hostname)
            val want = only ?: hostFamily[hostname] ?: return all
            return all.filter { (it is java.net.Inet6Address) == want }.ifEmpty {
                if (only != null) throw java.net.UnknownHostException("$hostname has no ${if (want) "IPv6" else "IPv4"} address") else all
            }
        }
    }

    private val v6Client by lazy { rawClientBuilder().dns(FamilyDns(true)).build() }
    private val v4Client by lazy { rawClientBuilder().dns(FamilyDns(false)).build() }
    /** Speaks HTTP/2 like a browser or CloudStream's player: some Cloudflare rules refuse a browser User-Agent sent over HTTP/1.1. */
    private val h2Client by lazy { rawClientBuilder().protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1)).build() }
    private val h2V6Client by lazy { rawClientBuilder().protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1)).dns(FamilyDns(true)).build() }
    private val h2V4Client by lazy { rawClientBuilder().protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1)).dns(FamilyDns(false)).build() }
    /** Hosts that refuse HTTP/1.1 but answer over HTTP/2, with the client that worked. */
    private val hostH2 = ConcurrentHashMap<String, okhttp3.OkHttpClient>()

    /**
     * A refused request (403) is asked again over IPv6 only, then IPv4 only. A link signed for the public address of whoever
     * asked for it (the extension) works only from that same address, and on many mobile networks IPv6 and IPv4 leave from
     * different ones. The kind that worked is kept for that host, so the segments that follow go the same way at once.
     */
    private object FamilyRetry : okhttp3.Interceptor {
        private val answered: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
        override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
            val req = chain.request()
            val host = req.url.host
            hostH2[host]?.let { c -> runCatching { c.newCall(req).execute() }.getOrNull()?.let { return it } }
            val first = chain.proceed(req)
            if (first.isSuccessful && req.header("Range") != null) {
                if (answered.size > 500) answered.clear()
                answered.add(req.url.toString())
            }
            if (first.code != 403) return first
            // This very link has been answered this way before: the refusal is about something else (one connection too many, mostly).
            // Asking five more times at once made that worse, and when one of them got through by chance, every connection to the
            // host went over HTTP/2 from then on - all of them inside a single one.
            if (req.url.toString() in answered) return first
            // the same refusal over HTTP/2 (any address kind), then each kind alone
            if (!hostH2.containsKey(host)) for (c in listOf(h2Client, h2V6Client, h2V4Client)) {
                val alt = runCatching { c.newCall(req).execute() }.getOrNull() ?: continue
                if (alt.code != 403) {
                    first.close()
                    if (hostH2.size > 500) hostH2.clear()
                    hostH2[host] = c
                    ServerState.info("[Relay] $host refused the request over HTTP/1.1 and answered over HTTP/2 - using that for it from now on")
                    return alt
                }
                alt.close()
            }
            if (hostFamily.containsKey(host)) return first
            for (v6 in listOf(true, false)) {
                val alt = runCatching { (if (v6) v6Client else v4Client).newCall(req).execute() }.getOrNull() ?: continue
                if (alt.code != 403) {
                    first.close()
                    if (hostFamily.size > 500) hostFamily.clear()
                    hostFamily[host] = v6
                    ServerState.info("[Relay] $host refused the request over one kind of address and answered over ${if (v6) "IPv6" else "IPv4"} - using that for it from now on")
                    return alt
                }
                alt.close()
            }
            return first
        }
    }

    /** Remembers cookies a site sets while its playlist / file is fetched, and sends them back to it. */
    private class SessionCookies : okhttp3.CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<okhttp3.Cookie>>()
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            val list = store.getOrPut(url.host) { java.util.concurrent.CopyOnWriteArrayList() }
            cookies.forEach { c -> list.removeAll { it.name == c.name && it.path == c.path }; list.add(c) }
        }
        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
            val now = System.currentTimeMillis()
            return store[url.host].orEmpty().filter { it.expiresAt > now && it.matches(url) }
        }
    }

    private val clients = ConcurrentHashMap<String, okhttp3.OkHttpClient>()
    private val clientUsed = ConcurrentHashMap<String, Long>()

    internal fun clientFor(id: String, src: MediaSource): okhttp3.OkHttpClient {
        val hasCookie = src.headers.keys.any { it.equals("cookie", true) }
        if (hasCookie) return baseClient // the extension's own Cookie header must not be replaced
        // Each client carries the cookies its host set for this link. Emptying the whole map when it filled up also threw away
        // the cookies of the video that was playing (its next request then went out without them: refused by hosts that
        // hand out a session cookie). Only the ones unused for longest go.
        val now = System.currentTimeMillis()
        if (clients.size > 200) {
            clientUsed.entries.sortedBy { it.value }.take(100).forEach { clients.remove(it.key); clientUsed.remove(it.key) }
            clients.keys.filter { !clientUsed.containsKey(it) }.forEach { clients.remove(it) }
        }
        clientUsed[id] = now
        return clients.getOrPut(id) { baseClient.newBuilder().cookieJar(SessionCookies()).build() }
    }

    internal fun requestFor(src: MediaSource, url: String, range: String? = null): okhttp3.Request {
        val b = okhttp3.Request.Builder().url(url)
        var hasUa = false
        src.headers.forEach { (k, v) ->
            if (k.equals("user-agent", true)) hasUa = true
            if (!k.equals("host", true) && !k.equals("range", true) && !k.startsWith("X-Cnc-", true)) runCatching { b.header(k, v) }
        }
        // A site whose Cloudflare check was solved before: its cookie + the browser User-Agent it was solved with
        val cf = if (src.headers.keys.none { it.equals("cookie", true) })
            runCatching { com.cncverse.stremiobridge.network.CfCookieStore.get(LinkUrl.host(url).orEmpty()) }.getOrNull() else null
        if (cf != null) { b.header("Cookie", cf.cookie); b.header("User-Agent", cf.userAgent); hasUa = true }
        if (!hasUa) b.header("User-Agent", UA)
        // AniPM's player host answers 403 to a request that does not come from its own embed page. An extension that does not
        // send these (older builds) still plays in CloudStream's player; here the bridge fills in what the embed page sends.
        if (LinkUrl.host(url)?.let { it == "settlar.io" || it.endsWith(".settlar.io") } == true) {
            if (src.headers.keys.none { it.equals("origin", true) }) b.header("Origin", "https://embed.settlar.io")
            if (src.headers.keys.none { it.equals("referer", true) }) b.header("Referer", "https://embed.settlar.io/")
        }
        if (range != null) b.header("Range", range)
        return b.build()
    }

    /** What a refused request was asked with and what the host said, for the log: the player only shows "loading failed". */
    internal fun refusalNote(req: okhttp3.Request, r: okhttp3.Response): String {
        val names = listOf("Origin", "Referer", "X-Settlar-Key-Proof", "Cookie").filter { req.header(it) != null }
        val raw = runCatching { r.peekBody(4000).string() }.getOrDefault("")
        // a Cloudflare block page: its error code (1020 = a firewall rule, 1010 = browser signature, 1015 = rate limit...) says what refused
        val cfCode = Regex("[Ee]rror code:?\\s*(?:<[^>]*>\\s*)*(\\d{4})").find(raw)?.groupValues?.get(1)
        val body = if (cfCode != null) "Cloudflare error $cfCode: " + Regex("<title>([^<]*)</title>").find(raw)?.groupValues?.get(1).orEmpty() else raw
        val server = r.header("Server")?.let { " server=$it" }.orEmpty()
        val cf = if (r.header("cf-mitigated") != null) " cf-mitigated=${r.header("cf-mitigated")}" else ""
        return " [sent: ${names.joinToString().ifEmpty { "no Origin/Referer/Cookie" }}$server$cf; answer: \"${sample(body)}\"]"
    }

    // ── Direct files: download to disk, serve from disk ───────────────────────

    /** Sorted, merged byte intervals [start, end) that are on disk. */
    private class RangeSet {
        private val m = java.util.TreeMap<Long, Long>()
        @Synchronized fun add(start: Long, end: Long) {
            if (end <= start) return
            var ns = start
            var ne = end
            val lower = m.floorEntry(ns)
            if (lower != null && lower.value >= ns) { ns = lower.key; ne = maxOf(ne, lower.value) }
            var next = m.ceilingEntry(ns)
            while (next != null && next.key <= ne) {
                ne = maxOf(ne, next.value)
                m.remove(next.key)
                next = m.ceilingEntry(ns)
            }
            m[ns] = ne
        }
        @Synchronized fun contiguousEnd(pos: Long): Long {
            val f = m.floorEntry(pos) ?: return pos
            return if (f.value > pos) f.value else pos
        }
        @Synchronized fun firstGapFrom(pos: Long): Long {
            var p = pos
            while (true) {
                val f = m.floorEntry(p) ?: return p
                if (f.value > p) p = f.value else return p
            }
        }
        @Synchronized fun remove(start: Long, end: Long) {
            if (end <= start) return
            val hit = m.subMap(start - Long.MAX_VALUE / 2, true, end, false).entries.filter { it.value > start }.map { it.key to it.value }
            for ((s0, e0) in hit) {
                m.remove(s0)
                if (s0 < start) m[s0] = start
                if (e0 > end) m[end] = e0
            }
        }
        @Synchronized fun bytes(): Long = m.entries.sumOf { it.value - it.key }
        @Synchronized fun within(from: Long, to: Long): Long = m.entries.sumOf { (minOf(it.value, to) - maxOf(it.key, from)).coerceAtLeast(0L) }
        @Synchronized fun snapshot(): List<List<Long>> = m.entries.map { listOf(it.key, it.value) }
        @Synchronized fun restore(list: List<List<Long>>) { list.forEach { if (it.size == 2) add(it[0], it[1]) } }
    }

    /**
     * Pieces kept behind the reading position before they are deleted. TV players (Nuvio TV: up to 45 s / 200 MB) read far ahead
     * of what is on screen, so a short seek back lands up to ~200 MB behind the reading position: that part must still be here.
     */
    private const val KEEP_BEHIND = 320L * 1024 * 1024
    /**
     * The smallest read-ahead that can work at all: the setting is followed as it is. (It used to be raised to 256 MB without a word:
     * with 128 set, the log said 256, and 768 in a pause.)
     */
    private const val MIN_READ_AHEAD = 32L * 1024 * 1024
    /** Within this much of the reading position a piece is fetched the moment it is claimed (see [NEAR_SEG]). */
    private const val NEAR_BYTES = 48L * 1024 * 1024
    /** One extra connection's request covers this much of the file; it keeps extending its claim inside it instead of asking again. */
    private const val REQUEST_SPAN = 64L * 1024 * 1024
    /**
     * One piece of the file claimed by one connection: 512 KB. Small pieces are what keeps a slow connection from standing between
     * the player and its next bytes - a stalled 512 KB costs the player half a second of video, where an 8 MB piece cost it sixteen.
     * They add no requests at all: a connection keeps streaming across pieces inside one [REQUEST_SPAN] request.
     */
    private const val NEAR_SEG = 512L * 1024

    /** The read-ahead window in bytes (0 in the settings = no limit). */
    @Volatile internal var windowForTest = 0L

    internal fun aheadBytes(): Long = if (windowForTest > 0) windowForTest else if (prefs.readAheadMb > 0) maxOf(MIN_READ_AHEAD, prefs.readAheadMb * 1024L * 1024L) else 0L

    /** A player that has not read for this long is paused (or has its own buffer full): the window grows, see [aheadFor]. */
    private const val PAUSE_QUIET_MS = 15_000L
    /** The window stays grown until this long after the last read (a pause); after that the file is back to the normal window. */
    private const val PAUSE_DEEP_MS = 10 * 60_000L
    /** While paused the window is this many times the normal one... */
    private const val DEEP_FACTOR = 3
    /** ...but always leaves room in the cache for the part kept behind the player plus this margin. */
    private const val CACHE_MARGIN = 256L * 1024 * 1024

    /**
     * The read-ahead window of one file. Normally [aheadBytes]. While the player is paused - or has filled its own buffer and
     * stopped reading - for [PAUSE_QUIET_MS] the window is [DEEP_FACTOR] times as big (kept inside the cache limit), so the
     * time of a pause is used to bank much more on disk and the player does not run dry soon after it carries on. A player
     * that is waiting for data is not quiet (it is hungry, not paused): its window stays the normal one.
     */
    private fun aheadFor(e: FileEntry): Long {
        val base = aheadBytes()
        if (base <= 0) return 0L
        val quiet = System.currentTimeMillis() - e.lastAccess
        if (e.outBytes.get() == 0L || quiet < PAUSE_QUIET_MS || quiet > PAUSE_DEEP_MS) return base
        val room = capBytes() - KEEP_BEHIND - CACHE_MARGIN
        return maxOf(base, minOf(base * DEEP_FACTOR, room))
    }

    /**
     * The window is filled in one go and then left alone until this little is ready, half of it or 45 s of the video: keeping it
     * full to the last megabyte kept all the connections at work for the whole film, eleven of them for a megabyte every now and then.
     */
    private fun refillMark(e: FileEntry, ahead: Long): Long =
        minOf(ahead * 4 / 5, maxOf(ahead / 2, ((fileRate(e) ?: e.outRate) * 45).toLong()))

    /** Whether the extra connections, direct and proxied, rest: the window was full and has not run down to [refillMark] yet. */
    private fun atRest(e: FileEntry): Boolean {
        val ahead = aheadFor(e)
        if (ahead <= 0 || e.total <= 0) return false
        val pos = maxOf(playPos(e), e.floor)
        val end = e.have.contiguousEnd(pos)
        val mark = refillMark(e, ahead)
        // (nearly all of it is enough: with the player reading on there always is one last piece on its way)
        if (end >= e.total || end - pos >= minOf(mark * 5 / 4, ahead * 19 / 20) && e.have.within(pos, pos + ahead) >= ahead * 9 / 10) e.full = true
        else if (end - pos < mark) e.full = false
        return e.full
    }

    /** A downloaded file is stored as 2 MB pieces (chunks/0, chunks/1, ...) so pieces already watched can be deleted. */
    private class ChunkStore(val dir: File) {
        companion object { const val CHUNK = 2L * 1024 * 1024 }
        fun exists(): Boolean = dir.isDirectory
        fun file(i: Long) = File(dir, i.toString())
        fun deleteBefore(chunkIndex: Long) {
            dir.listFiles()?.forEach { f -> val i = f.name.toLongOrNull(); if (i != null && i < chunkIndex) f.delete() }
        }
        fun deleteAll() { dir.deleteRecursively() }
        fun rw(write: Boolean) = Rw(write)
        inner class Rw(private val write: Boolean) : java.io.Closeable {
            private var idx = -1L
            private var raf: RandomAccessFile? = null
            private fun open(i: Long): RandomAccessFile {
                if (i != idx) {
                    raf?.close()
                    if (write) dir.mkdirs()
                    raf = RandomAccessFile(file(i), if (write) "rw" else "r")
                    idx = i
                }
                return raf!!
            }
            fun write(off: Long, buf: ByteArray, len: Int) {
                var o = off; var p = 0
                while (p < len) {
                    val inChunk = o % CHUNK
                    val n = minOf((len - p).toLong(), CHUNK - inChunk).toInt()
                    val r = open(o / CHUNK)
                    r.seek(inChunk); r.write(buf, p, n)
                    o += n; p += n
                }
            }
            fun read(off: Long, buf: ByteArray, len: Int) {
                var o = off; var p = 0
                while (p < len) {
                    val inChunk = o % CHUNK
                    val n = minOf((len - p).toLong(), CHUNK - inChunk).toInt()
                    val r = open(o / CHUNK)
                    r.seek(inChunk); r.readFully(buf, p, n)
                    o += n; p += n
                }
            }
            override fun close() { runCatching { raf?.close() }; raf = null; idx = -1L }
        }
    }

    private class FileEntry(val id: String, firstSrc: MediaSource, val dir: File) {
        /** The source downloads use: the registered one, or another link of the same file after a failover ([switchSource]). */
        @Volatile var src: MediaSource = firstSrc
        /** The address downloads use: the registered one, or an alternate address of the same file that can seek. */
        @Volatile var url: String = firstSrc.url
        /** Failovers so far, and when the last attempt was (one attempt at a time, not more often than every 20 s). */
        @Volatile var switches = 0
        @Volatile var lastSwitchTry = 0L
        /** The next episode was already prepared from this one (at 80 % played). */
        @Volatile var nextPrepared = false
        val nearEnd = PlayHead.NearEnd()
        /** The read-ahead window was filled and has not run down yet, see [atRest]. */
        @Volatile var full = false
        /** The end of the film that a connection of its own is fetching (-1 = none), see [startIndex]. */
        @Volatile var indexFrom = -1L
        @Volatile var indexWaitFrom = 0L
        /** How far the index has come, and since when. */
        @Volatile var indexGot = 0L
        @Volatile var indexGotAt = 0L
        /** Extra connections that are asked to leave: the host refused one that the player waits for. */
        val yield = java.util.concurrent.atomic.AtomicInteger(0)
        /** Connections replaced because they had become slow: when, how fast the last one still was, how long until the next, see [Pace]. */
        @Volatile var renewedAt = 0L
        /** When the host first answered, and whether the file's header was looked at for the place of its index. */
        @Volatile var readyAt = 0L
        @Volatile var indexLooked = false
        @Volatile var tiredRate = 0.0
        @Volatile var renewGap = 8_000L
        /** The connections of this file that go through free proxies (null = none wanted right now), see [considerProxies]. */
        @Volatile var crew: ProxyCrew? = null
        @Volatile var noProxiesUntil = 0L
        /** How fast the file came in with proxies when they were sent away for not being faster, and when that was. */
        @Volatile var proxyRate = 0.0
        @Volatile var proxiesLeftAt = 0L
        @Volatile var lastWaitLog = 0L
        /** Where a player last waited for data, for how long by then, and when that was. */
        @Volatile var waitPos = 0L
        @Volatile var waitedMs = 0L
        @Volatile var waitSeen = 0L
        val crewLock = Any()
        /** The last time a player asked for a part far from where it was that is not on disk, and which. */
        @Volatile var jumpAt = 0L
        @Volatile var jumpTo = 0L
        @Volatile var jumpBy = ""
        val have = RangeSet()
        val store = ChunkStore(File(dir, "pieces2"))
        /** Bytes before this offset were watched and deleted (never counted as missing). */
        @Volatile var floor = 0L
        /** Parallel download threads running for this file, and the segments they are busy with. */
        val boosters = java.util.concurrent.atomic.AtomicInteger(0)
        /** Parts the extra connections are downloading right now: start -> end (exclusive). */
        val claims = java.util.TreeMap<Long, Long>()
        /** Bytes downloaded / sent to players (for the speeds in the log) and the last values the monitor saw. */
        val dlBytes = AtomicLong()
        val outBytes = AtomicLong()
        @Volatile var lastDl = 0L
        @Volatile var lastOut = 0L
        @Volatile var dlRate = 0.0
        @Volatile var outRate = 0.0
        @Volatile var lastHealthLog = 0L
        @Volatile var lastFocusAt = 0L
        val metaFile = File(dir, "meta.json")
        @Volatile var total = -1L
        /** Size of a file whose server answers the open-ended "bytes=N-" with the whole file but honours closed ranges: downloads then ask "bytes=N-(size-1)". -1 = not needed. */
        @Volatile var closedTotal = -1L
        @Volatile var ranges = false
        @Volatile var mime = "application/octet-stream"
        @Volatile var ready = false
        @Volatile var passthrough = false
        @Volatile var isPlaylist = false
        @Volatile var error: String? = null
        @Volatile var errorAt = 0L
        @Volatile var focus = -1L
        @Volatile var stop = false
        /** The connection of the player that called the main download last, and when, see [mayCall]. */
        @Volatile var callBy = 0L
        @Volatile var callAt = 0L
        /** Opened ahead of time ([prewarm]): only the first [PREWARM_BYTES] are fetched until a player asks for the file. */
        @Volatile var warmOnly = false
        @Volatile var lastAccess = System.currentTimeMillis()
        @Volatile var lastSaved = 0L
        @Volatile var lastRead = 0L
        /** Where the extra connections last waited for the player to get going, and since when (see [STARTUP_BYTES]). */
        @Volatile var gatePos = -1L
        @Volatile var gateAt = 0L
        /** Last time the read-ahead was paused because the cache folder is full (so the warning is not repeated every piece). */
        @Volatile var lastFullLog = 0L
        /**
         * Players read a file over several connections at once (a TV player: the video at the playing position, another at
         * the end of the file for the index, sometimes a third). Each response being written is a reader: [id] -> [position,
         * time of its last activity]. The playing position is the lowest of the recently active ones - a single "last read"
         * value jumped between connections, so the data behind the real position was deleted and downloaded again, over and over.
         */
        val readers = ConcurrentHashMap<Long, LongArray>()
        val lastPlayed = PlayHead.LastPlayed()
        /** Which player each of the [readers] belongs to. */
        val readerOf = ConcurrentHashMap<Long, String>()
        /** The main download's request while the host has not answered it yet. */
        @Volatile var asking: okhttp3.Call? = null
        /** What one direct connection delivers once the host has begun to answer (bytes per second), 0 = not known yet. */
        @Volatile var directSpeed = 0.0
        /** How long the host takes to begin an answer for this file (ms), 0 = not known yet. */
        @Volatile var answerMs = 0L
        fun noteAnswer(ms: Long) { answerMs = if (answerMs == 0L) ms else (answerMs * 2 + ms) / 3 }
        fun noteDirect(bytes: Long, ms: Long) {
            val r = bytes * 1000.0 / maxOf(1L, ms)
            directSpeed = if (directSpeed == 0.0) r else directSpeed * 0.7 + r * 0.3
        }
        /** Direct requests that are being answered, or wait for an answer. */
        val open = java.util.concurrent.atomic.AtomicInteger(0)
        /** Where the main download is (or is asking the host to go on from), and when it was last seen moving there: see [mainSpot]. */
        @Volatile var writePos = 0L
        @Volatile var writeAt = 0L
        @Volatile var worker: Thread? = null
        val lock = Any()
        val complete: Boolean get() = total >= 0 && have.firstGapFrom(floor) >= total
    }

    private fun fileEntry(id: String): FileEntry? {
        files[id]?.let { return it }
        val src = sourceFor(id) ?: return null
        val dir = File(root ?: return null, id).also { it.mkdirs() }
        val e = FileEntry(id, src, dir)
        // Resume what an earlier run already downloaded
        runCatching {
            // pieces of the old single-file format are dropped
            File(dir, "data.bin").takeIf { it.exists() }?.delete()
            if (e.metaFile.exists() && e.store.exists()) {
                val m = json.decodeFromString<FileMeta>(e.metaFile.readText())
                e.total = m.total; e.ranges = m.ranges; e.mime = m.mime
                e.have.restore(m.have)
                e.ready = true
            }
        }
        return files.putIfAbsent(id, e) ?: e
    }

    private fun saveMeta(e: FileEntry) {
        if (e.total < 0) return
        runCatching { e.metaFile.writeText(json.encodeToString(FileMeta(e.total, e.ranges, e.mime, e.have.snapshot()))) }
    }

    private fun ensureWorker(e: FileEntry, warm: Boolean = false) {
        if (e.passthrough || halted) return
        if (e.error != null && e.ready && e.total < 0) {
            // The source could not be opened at all. That was kept for good: one bad moment at the start (an HTTP 500, no connection
            // for a second) and the video could not be played any more until the app was restarted. Asked again after a moment.
            synchronized(e.lock) {
                if (e.worker != null || System.currentTimeMillis() - e.errorAt < REOPEN_AFTER_MS) return
                if (e.error != null && e.total < 0) { e.error = null; e.ready = false }
            }
        }
        synchronized(e.lock) {
            if (!warm) e.warmOnly = false
            if (e.worker != null || e.complete) {
                if (!e.complete && !warm) startBoosters(e)
                return
            }
            e.stop = false
            e.error = null
            val t = Thread({ runWorker(e) }, "media-dl-" + e.id.take(6))
            t.isDaemon = true
            e.worker = t
            t.start()
            if (!warm) startBoosters(e)
        }
    }

    /** A source that could not be opened is asked again for a request that comes this long after the failure. */
    private const val REOPEN_AFTER_MS = 2_000L
    /** Waits between the tries of a source that does not even answer the first request properly. */
    private val FIRST_TRIES_MS = longArrayOf(400, 1_200, 2_500)

    /** What an ahead-of-time open fetches: enough for playback to begin from disk while the real download reconnects. */
    private const val PREWARM_BYTES = 8L * 1024 * 1024
    private val PREWARM_PATH = Regex("/media/([0-9a-f]{20})/file/")

    /**
     * Opens the first [max] direct-file links of a list that was just built (best links come first), so the slow part of a start -
     * the source resolving the file (a Telegram-backed server, a cold CDN node), the redirects, the TLS handshake - is over by the
     * time one is chosen. Each one downloads its first [PREWARM_BYTES] only, then lets go of the connection. Does nothing while a
     * video is being streamed or when the file is already on disk.
     */
    fun prewarm(streams: List<StremioStream>, max: Int = 2, force: Boolean = false) {
        // (force: the next episode, opened while the current one plays - only its first piece)
        if (!prefs.enabled || !prefs.prewarm || root == null || max <= 0 || (!force && isStreaming())) return
        var n = 0
        for (s in streams) {
            if (n >= max) break
            val id = PREWARM_PATH.find(s.url ?: continue)?.groupValues?.get(1) ?: continue
            n++
            runCatching {
                val e = fileEntry(id) ?: return@runCatching
                if (e.worker != null || e.complete || e.passthrough || e.error != null) return@runCatching
                if (e.ready && e.total > 0 && e.have.contiguousEnd(e.floor) >= minOf(e.total, PREWARM_BYTES)) return@runCatching
                e.warmOnly = true
                ensureWorker(e, warm = true)
            }
        }
    }

    /**
     * Piece size further from the reading position. It used to be 8 MB because every piece was its own request, and a request
     * costs a round trip plus the server's start-up time; the request is now one long stream ([REQUEST_SPAN]) and a piece only
     * says how much one connection holds at a time, so the whole file is claimed in the same small steps.
     */
    private const val SEG = 512L * 1024
    /**
     * A connection that has not finished its 512 KB piece within this long is standing between the player and its next bytes: the
     * piece is given up (the connection stays open and takes the next free one, so its socket and its already-sent bytes are not
     * wasted) and the region ahead is left to the other connections.
     */
    private const val SLOW_PIECE_MS = 4_000L
    /** No byte at all for this long on a download connection: it is dropped and asked again (dead socket, host gone). */
    private const val STALL_READ_S = 4L
    /** The read-ahead window full this long with the player connected (a pause): the connection to the host is let go. */
    private const val RELEASE_AFTER_MS = 20_000L
    /** ...and opened again when this much of the window is free (not for every 128 KB the player reads). */
    private const val RESUME_ROOM = 16L * 1024 * 1024
    /** Drops of the host's connection in a row (nothing received in between) before the download is given up. */
    private const val MAX_DROPS = 8

    /** Playback may start with this much on disk; the read-ahead window is filled while it plays. */
    private const val STARTUP_BYTES = 6L * 1024 * 1024
    /** The extra connections wait at most this long for [STARTUP_BYTES] (a slow main connection must not hold them back). */
    private const val STARTUP_WAIT_MS = 3_000L
    /** A heavy source answers slowly: the extra connections wait longer for the main one so a cold file is not asked for by several at once. */
    private const val HEAVY_STARTUP_WAIT_MS = 10_000L
    /** How long the first request of a file may wait for the source's first byte, and how long a player is kept waiting for that. */
    private const val FIRST_ANSWER_S = 100L

    /**
     * Extra connections (besides the main one) that go to the host directly. With the proxied ones they never are more than
     * "Connections per file": a proxy takes the place of a direct one, also while the player is short of data (there used to be up
     * to 15 with 12 set, and the host refused some of them).
     */
    private fun directExtras(e: FileEntry): Int {
        val all = (connectionsFor(e) - 1).coerceIn(0, 19)
        val c = e.crew ?: return all
        if (c.resting) return all
        val free = minOf(all, (prefs.connections - 1 - c.lanes.get()).coerceAtLeast(0))
        // Several of the proxies have shown to be fast: they bring what is needed soon, and the one direct connection has all that
        // the host gives this address. Extra direct ones would only take that apart, and hold the parts closest to the player at a
        // fraction of the speed.
        if (c.fast.get() >= LanePlan.FAST_CREW) {
            val pos = maxOf(playPos(e), e.floor)
            if (e.have.contiguousEnd(pos) - pos < LanePlan.handBack(e.outRate)) return 0
        }
        // Proxies are at work for this file: a dozen direct connections on top only make the host refuse some - the main one, too
        // (not when it is the direct ones that are fast)
        return if (c.worked && (c.fast.get() > 0 || e.directSpeed < LanePlan.NEAR_LANE_RATE)) minOf(free, 2) else free
    }

    /** Whether this extra connection is one too many (a proxied one took its place): it is counted out here and has to end. */
    private fun stepsBack(e: FileEntry): Boolean {
        while (true) {
            val cur = e.boosters.get()
            if (cur <= directExtras(e)) return false
            if (e.boosters.compareAndSet(cur, cur - 1)) return true
        }
    }

    private fun startBoosters(e: FileEntry) {
        val extra = directExtras(e)
        // also replaces single extra connections that ended after an error (not only when all of them are gone)
        while (true) {
            val cur = e.boosters.get()
            if (cur >= extra) return
            if (!e.boosters.compareAndSet(cur, cur + 1)) continue
            val t = Thread({ boost(e) }, "media-dl-b$cur-" + e.id.take(6))
            t.isDaemon = true
            t.start()
        }
    }

    /**
     * An extra download connection: takes the next missing 8 MB segment inside the read-ahead window
     * (from the playing position on) that no other connection is busy with. With the main connection that
     * makes up to [MediaServerPrefs.connections] downloads at once for a source that can seek.
     */
    private fun boost(e: FileEntry) {
        var wr: ChunkStore.Rw? = null
        var idleSince = System.currentTimeMillis()
        var failures = 0
        var counted = true
        try {
            // No byte for [STALL_READ_S] and the read throws: a dead socket is noticed in seconds instead of the 45 s the shared
            // client waits, which used to hold a piece the player needed for most of a minute.
            val client = clientFor(e.id, e.src).newBuilder().readTimeout(STALL_READ_S, TimeUnit.SECONDS).build()
            val buf = ByteArray(128 * 1024)
            var slowStreak = 0
            while (!e.stop && !e.passthrough) {
                val now = System.currentTimeMillis()
                if (!e.ready) {
                    if (now - idleSince > 60_000) break
                    Thread.sleep(200); continue
                }
                if (!e.ranges || e.total <= 0 || e.isPlaylist) break
                // The source turned out to be a heavy one: surplus extra connections leave (a missing one is started again if needed)
                if (stepsBack(e)) { counted = false; break }
                val ahead = aheadFor(e)
                val from = maxOf(playPos(e), e.floor)
                // Start-up ONLY: until the player has been sent its first byte, the main connection gets the bandwidth on its own
                // so playback can begin; from then on every connection works, however thin the buffer is.
                //
                // It used to re-arm whenever the playing position had moved 8 MB - which is ordinary playback - and then park all
                // the extra connections for 3 s (10 s on a heavy source) exactly while the buffer was running dry. A file that fell
                // behind then starved itself: the connections that would have refilled it were asleep, so 16 connections behaved
                // like one and the player buffered. Now the gate cannot come back after playback has started.
                if (e.gatePos < 0 || kotlin.math.abs(from - e.gatePos) > SEG) { e.gatePos = from; e.gateAt = now }
                if (e.outBytes.get() == 0L && e.have.contiguousEnd(from) - from < STARTUP_BYTES &&
                    now - e.gateAt < (if (isHeavy(e)) HEAVY_STARTUP_WAIT_MS else STARTUP_WAIT_MS)) { Thread.sleep(100); continue }
                val to = if (ahead > 0) minOf(e.total, from + ahead) else e.total
                // The host takes long to answer and the main connection has only just begun: how much to leave it is known in a moment
                if (e.answerMs >= QUICK_ANSWER_MS && e.directSpeed <= 0 && now - e.writeAt < 1_000L) { Thread.sleep(50); continue }
                if (inTheWay(e, from)) { Thread.sleep(100); continue }
                val piece = if (atRest(e)) null else claimNext(e, from, to)
                val did = piece != null
                if (piece != null) {
                    try {
                        val w = wr ?: e.store.rw(true).also { wr = it }
                        val how = downloadSegment(e, client, piece.first, piece.second, buf, w)
                        // (it made room for a connection that is needed more: it must not take that place again at once)
                        if (how == 2) break
                        val slow = how == 1
                        failures = 0
                        if (slow) {
                            // This host cannot carry this many connections: after three missed pieces in a row this one leaves and
                            // the host is asked for fewer for a while, instead of every connection being thrown at it again.
                            slowStreak++
                            noteStall(e.url)
                            if (slowStreak >= 3) break
                        } else slowStreak = 0
                    } catch (t: IOException) {
                        // a hiccup on one piece: this connection waits a moment and goes on (gives up after ten in a row)
                        if (++failures > 10) throw t
                        Thread.sleep(500L * failures)
                    } finally { /* the piece claim is released by downloadSegment itself */ }
                    idleSince = System.currentTimeMillis()
                }
                if (!did) {
                    // nothing to fetch right now (the window is full): keep the connection alive for [IDLE_STOP_MS] after the last
                    // read, so it is still here when the player asks for more. checkPlayback (every 2 s) restarts one that left.
                    if (e.readers.isEmpty() && System.currentTimeMillis() - idleSince > IDLE_STOP_MS) break
                    Thread.sleep(300)
                }
            }
        } catch (_: Throwable) {
            // an extra connection never fails the playback; the main download and the player report real errors
        } finally {
            runCatching { wr?.close() }
            if (counted) e.boosters.decrementAndGet()
        }
    }

    /**
     * The next missing part after [from] that nobody is downloading, claimed for the caller: 2 MB pieces close to the reading
     * position (so all the connections work on what is needed next and none of them holds the player up with a big piece),
     * 8 MB further on, several 8 MB at once for a heavy source. Never overlaps another connection's part or the spot the main
     * download is writing.
     */
    private fun claimNext(e: FileEntry, from: Long, to: Long): Pair<Long, Long>? = synchronized(e.claims) {
        val mainAt = mainSpot(e)
        val part = partOf(e)
        var off = e.have.firstGapFrom(from)
        var guard = 0
        while (off < to && guard++ < 10_000) {
            // the main download is writing here: leave it what it will have fetched before another connection gets its first byte
            if (mainAt >= 0 && off >= mainAt && off < mainAt + part) { off = e.have.firstGapFrom(mainAt + part); continue }
            val covering = e.claims.floorEntry(off)
            if (covering != null && covering.value > off) { off = e.have.firstGapFrom(covering.value); continue }
            val near = off < from + NEAR_BYTES
            val unit = if (near) NEAR_SEG else SEG
            var end = minOf(to, e.total, maxOf((off / unit + 1) * unit, if (part > NEAR_SEG) off + part else 0L))
            if (!near && part <= NEAR_SEG && isHeavy(e)) end = minOf(to, e.total, (off / SEG + HEAVY_SEGMENTS) * SEG)
            e.claims.ceilingEntry(off + 1)?.let { if (it.key < end) end = it.key }
            if (mainAt > off && mainAt < end) end = mainAt
            // stop at data already on disk inside the piece (the rest of it is fetched by the next claim)
            end = minOf(end, maxOf(off + 1, nextHave(e, off, end)))
            if (end <= off) { off++; continue }
            e.claims[off] = end
            return off to end
        }
        null
    }

    /**
     * How much of the file one connection takes at a time where it is needed soon. A host that needs two seconds to begin an answer
     * gives those two seconds again for every new request: with small parts side by side the eight connections spent nearly all
     * their time waiting, the main one ran into the next one's part after half a megabyte and had to ask again, and the video
     * stood still although a single connection alone would have been fast enough. So the part grows with the wait: about twice what
     * a connection brings in while another one waits for its answer.
     */
    internal fun partSize(answerMs: Long, speed: Double): Long {
        if (answerMs < QUICK_ANSWER_MS || speed <= 0) return NEAR_SEG
        val want = (speed * minOf(answerMs, 4_000L) / 1000 * 2).toLong()
        return ((want + NEAR_SEG - 1) / NEAR_SEG * NEAR_SEG).coerceIn(NEAR_SEG, MAX_PART)
    }
    private fun partOf(e: FileEntry): Long {
        val usual = partSize(e.answerMs, e.directSpeed)
        return if (strict(e.url)) maxOf(usual, strictPart(e.directSpeed, e.outRate)) else usual
    }
    /**
     * The stretch of one connection on a host that refuses some ([strict]): long where one connection alone is quicker than the
     * video, shorter where it takes several to keep up (the player would reach the slow one's part too early).
     */
    internal fun strictPart(speed: Double, video: Double): Long {
        val mb = 1024L * 1024
        val s = if (speed <= 0) 1.0 * mb else speed
        return (if (s >= video * 1.2) (s * 12).toLong().coerceIn(12 * mb, 32 * mb) else (s * 5).toLong().coerceIn(2 * mb, 8 * mb)) / NEAR_SEG * NEAR_SEG
    }
    private const val QUICK_ANSWER_MS = 350L
    private const val MAX_PART = 16L * 1024 * 1024

    /**
     * Why an answer cannot be a part of this file, or null. A host that is busy, or whose link has run out, sends a web page with
     * "200 OK" ("please wait", "file not found"): its text was written into the video, at its very start, and stayed there. And a
     * link that leads to a file of another size now is not the one that is being put together here.
     */
    internal fun isWebPage(r: okhttp3.Response): Boolean =
        r.isSuccessful && r.header("Content-Type")?.trim()?.startsWith("text/html", true) == true &&
            // (some hosts call their videos "text/html" as well: the text decides)
            runCatching { isWebPage(r.peekBody(200).bytes()) }.getOrDefault(false)

    internal fun isWebPage(b: ByteArray): Boolean {
        val s = String(b, 0, minOf(b.size, 200), Charsets.ISO_8859_1).removePrefix("\u00EF\u00BB\u00BF").trimStart().lowercase()
        return s.startsWith("<!doctype html") || s.startsWith("<html") || s.startsWith("<head") || s.startsWith("<!--")
    }

    private fun notThisFile(e: FileEntry, r: okhttp3.Response): String? {
        val len = r.body?.contentLength() ?: -1L
        if (isWebPage(r)) return "a web page instead of the video"
        if (!e.ready || e.total <= 0) return null
        val size = if (r.code == 206) parseTotal(r.header("Content-Range")) else if (r.code == 200) len else null
        return if (size != null && size > 0 && size != e.total) "a file of another size ($size instead of ${e.total})" else null
    }

    /** First byte in [from, to) that is already on disk, or [to]. */
    private fun nextHave(e: FileEntry, from: Long, to: Long): Long {
        var p = from
        while (p < to) {
            if (e.have.contiguousEnd(p) > p) return p
            p = minOf(to, (p / ChunkStore.CHUNK + 1) * ChunkStore.CHUNK)
        }
        return to
    }

    /**
     * Where the main download is writing, or -1 when it is not writing anywhere right now. The other connections leave the next
     * part after this spot to it, so it has to be true: the position of a main download that had moved on without writing yet
     * (it waited at the end of a full window), or that hung on a silent host, kept everybody away from a part nobody was
     * fetching - the very part the player was waiting for.
     */
    private fun mainSpot(e: FileEntry): Long =
        if (e.worker != null && System.currentTimeMillis() - e.writeAt < (if (isHeavy(e)) 15_000L else 4_000L)) e.writePos else -1L

    /**
     * How far past the read-ahead limit a download at [off] is (> 0 = it has to wait). The limit counts from the reader it works
     * for: the closest one at or before it. A player that reads the end of the file (its index) while another connection of it is
     * still open at the start gets that part too - counted from the lowest reader alone, the end was always "too far ahead".
     */
    private fun beyondWindow(e: FileEntry, off: Long, ahead: Long): Long {
        val now = System.currentTimeMillis()
        val low = playPos(e)
        var mine = -1L
        for (r in liveReaders(e)) if (now - r[1] < 60_000L && r[0] in (mine + 1)..off) mine = r[0]
        return if (mine > low) off - mine - minOf(ahead, SIDE_READ_AHEAD) else off - low - ahead
    }
    private const val SIDE_READ_AHEAD = 16L * 1024 * 1024

    /**
     * The player wants [pos], and that lies in the part of a connection that is still well before it: the part ends there now, so
     * that somebody can go to [pos] at once. (With long parts the player waited until that connection had come all the way.)
     */
    private fun freeSpot(e: FileEntry, pos: Long) = synchronized(e.claims) {
        val c = e.claims.floorEntry(pos) ?: return@synchronized
        if (c.value <= pos || e.crew?.holds?.any { it.start == c.key } == true) return@synchronized
        if (pos - maxOf(c.key, e.have.contiguousEnd(c.key)) > 2L * 1024 * 1024) e.claims[c.key] = pos
    }

    private fun isClaimed(e: FileEntry, off: Long): Boolean = synchronized(e.claims) {
        val c = e.claims.floorEntry(off); c != null && c.value > off
    }

    /**
     * One extra connection's download. The request covers a long span of the file and the connection keeps streaming while it can
     * claim the piece after the one it is on, so a connection makes ONE request for up to [REQUEST_SPAN] of the file instead of
     * one per piece.
     *
     * This is how the player itself reads a file, and it is what a host with a slow first byte needs (a redirect chain, a cold CDN
     * node, a host that queues requests). At one request per 2 MB piece, a host that answers after a second spent a third of every
     * connection's life waiting to start: sixteen connections delivered less than one direct stream, and the extra requests are
     * also what makes a host start refusing (429). The claim still moves in 2 MB steps, so the pieces next to this one stay free
     * for the other connections and none of them holds a big piece while the player waits.
     */
    /**
     * The player has just jumped (to the index at the end, to where the viewer left off) and waits there for its first bytes, and
     * [off] is far from that place. A host that gives one address so much speed gives the player only a fraction of it while the
     * other connections go on loading the place it left: they let go for a moment (4 s at most).
     */
    private fun inTheWay(e: FileEntry, off: Long): Boolean {
        val now = System.currentTimeMillis()
        if (indexWanted(e) && off < e.indexFrom) return true
        return now - e.jumpAt < 4_000L && now - e.waitSeen < 500L && kotlin.math.abs(e.waitPos - e.jumpTo) < 16L * 1024 * 1024 &&
            kotlin.math.abs(off - e.jumpTo) > FAR_JUMP
    }
    /**
     * The player stands at the index that is being fetched and waits for it: the rest makes room, for six seconds at most - or
     * for as long as it keeps coming on a host that gives this address little: what the others fetch meanwhile is taken from it, and
     * nothing begins without the index (1.5 MB of it took 18 s).
     * [main]: not the main connection when another connection of the player waits for the film itself, that is needed just as much.
     */
    private fun indexWanted(e: FileEntry, main: Boolean = false): Boolean {
        val from = e.indexFrom
        if (from < 0) { e.indexWaitFrom = 0L; return false }
        val now = System.currentTimeMillis()
        fun waits(r: LongArray) = now - r[1] < 400L && e.have.contiguousEnd(r[0]) <= r[0]
        val all = e.readers.values
        if (all.none { it[0] >= from && waits(it) }) return false
        if (e.indexWaitFrom == 0L) e.indexWaitFrom = now
        val got = e.have.contiguousEnd(from)
        if (got != e.indexGot) { e.indexGot = got; e.indexGotAt = now }
        val most = if (e.dlRate < 700 * 1024 && now - e.indexGotAt < 2_500L) 25_000L else 6_000L
        return now - e.indexWaitFrom < most && !(main && all.any { it[0] < from && waits(it) })
    }

    private const val FAR_JUMP = 48L * 1024 * 1024

    /**
     * Watches one connection. Many hosts send fast at first and slower and slower the longer a connection is open: the bridge held
     * on to one that had gone from 3 MB/s to 0.2 until everything in stock was used up, and the next one began at 7 MB/s again.
     * So one that brings much less than it once did, while the file does not come in as fast as it is played, is replaced by a
     * new one early. Where that did not help it is tried less and less often.
     */
    private class Pace(val e: FileEntry) {
        private val since = System.currentTimeMillis()
        private var bytes = 0L
        private var ns = 0L
        private var best = 0.0
        private var told = false

        /** [n] bytes came after waiting [waited] ns for them. True = this connection has had its time. */
        fun tired(n: Int, waited: Long): Boolean {
            // the window is full: it only brings what the player has used up meanwhile ("slowed down from 16.9 to 1.7 MB/s")
            if (e.full) { bytes = 0L; ns = 0L; return false }
            bytes += n; ns += waited
            if (ns < 2_500_000_000L) return false
            val now = System.currentTimeMillis()
            val rate = bytes * 1e9 / ns
            bytes = 0L; ns = 0L
            if (!told) {
                told = true
                // the first seconds of the one that took over: was it worth it?
                val was = e.tiredRate
                if (was > 0) { e.tiredRate = 0.0; e.renewGap = if (rate > was * 1.5) RENEW_GAP_MS else minOf(e.renewGap * 2, 5 * 60_000L) }
            }
            if (rate > best) { best = rate; return false }
            if (now - since < 10_000L || now - e.renewedAt < e.renewGap || e.outRate <= 0) return false
            // half of what it was; less of a drop counts when it is no longer enough for the video and little is in stock
            val pos = maxOf(playPos(e), e.floor)
            val thin = rate < e.outRate * 1.2 && e.have.contiguousEnd(pos) - pos < e.outRate * 40
            if (rate > best * (if (thin) 0.75 else 0.45)) return false
            if (e.dlRate > e.outRate * 1.3) return false // it comes in fast enough as it is
            e.renewedAt = now; e.tiredRate = rate
            ServerState.info("[MediaServer] ${hostOf(e.url)}: a connection has slowed down from ${"%.1f".format(best / 1_048_576)} to ${"%.1f".format(rate / 1_048_576)} MB/s - replacing it with a new one")
            return true
        }
    }
    private const val RENEW_GAP_MS = 8_000L

    private fun downloadSegment(e: FileEntry, client: okhttp3.OkHttpClient, s0: Long, s1: Long, buf: ByteArray, wr: ChunkStore.Rw): Int {
        // the piece this connection holds right now: it moves forward as the claim is extended
        var claimStart = s0
        var claimEnd = s1
        // 1 = this connection could not finish its piece in time and gave it up (the caller counts it), 2 = it made room
        var slow = 0
        var left = false
        var opened = false
        try {
            val pos = e.have.firstGapFrom(s0)
            if (pos >= s1 || e.total <= 0) return 0
            val t0 = System.currentTimeMillis()
            // A closed range of one long span rather than an open-ended one: a host that answers 200 (not 206) to "bytes=N-" would
            // count as a refusal here, and 64 MB per request is already 32x fewer requests than one per piece. The connection may
            // extend its claim several times inside this span; when the span is used up the caller asks for the next one.
            val hardEnd = if (e.closedTotal > 0) minOf(e.total, e.closedTotal) else e.total
            // ...unless the piece after this one is already taken (another connection is on it, or it is on disk): then this
            // connection can never go past its own piece, and the request asks for exactly that piece. It used to ask for the long
            // span anyway and drop the answer after one piece - a dropped answer cannot be reused, so every piece cost a new
            // connection to the host (a new handshake each 512 KB) exactly when the buffer was thin and many connections sat side by side.
            val nextFree = s1 < e.total && e.have.contiguousEnd(s1) == s1 && synchronized(e.claims) {
                val c = e.claims.floorEntry(s1)
                val mainAt = mainSpot(e)
                !(c != null && c.value > s1) && !(mainAt >= 0 && s1 >= mainAt && s1 < mainAt + partOf(e))
            }
            val reqEnd = if (nextFree) minOf(hardEnd, pos + REQUEST_SPAN) else minOf(hardEnd, maxOf(s1, pos + 1))
            val range = "bytes=$pos-${reqEnd - 1}"
            opened = true; e.open.incrementAndGet()
            client.newCall(requestFor(e.src, e.url, range)).execute().use { r ->
                noteTtfb(e.url, System.currentTimeMillis() - t0)
                if (r.isSuccessful) e.noteAnswer(System.currentTimeMillis() - t0)
                // The whole file from its start answers 200 to a range that begins at 0 (some hosts do): that is usable as it is
                val whole = r.code == 200 && pos == 0L
                if (r.code != 206 && !whole) {
                    // Refused (429 / 503 / 403...) or ranges not honoured. This used to return silently, so the connection asked for the
                    // same piece again at once, over and over - which only made a host that limits connections or requests worse.
                    // Now it counts as a failure (the connection waits longer each time) and the host gets fewer connections for a while.
                    noteRefused(e.url, r.code, 1 + e.boosters.get(), e.open.get() - 1)
                    throw IOException("HTTP ${r.code} from the source")
                }
                notThisFile(e, r)?.let { throw IOException("the source sent $it") }
                val input = r.body?.byteStream() ?: return@use
                var off = if (whole) 0L else (parseStart(r.header("Content-Range")) ?: pos)
                var claimAt = System.currentTimeMillis()
                val pace = Pace(e)
                while (!e.stop) {
                    // (its part may have been cut short meanwhile, see [freeSpot])
                    synchronized(e.claims) { e.claims[claimStart] }?.let { if (it < claimEnd) claimEnd = it }
                    if (off >= claimEnd) {
                        if (off - claimStart >= 256 * 1024) e.noteDirect(off - claimStart, System.currentTimeMillis() - claimAt)
                        // This piece is done: stay on the same connection if the next gap can be claimed for it
                        if (claimEnd >= reqEnd) break
                        val next = extendClaim(e, claimStart, claimEnd) ?: break
                        claimStart = claimEnd
                        claimEnd = minOf(next, reqEnd)
                        claimAt = System.currentTimeMillis()
                    }
                    val want = minOf(buf.size.toLong(), claimEnd - off).toInt()
                    if (want <= 0) break
                    val asked = System.nanoTime()
                    val n = input.read(buf, 0, want)
                    if (n < 0) break
                    val tired = pace.tired(n, System.nanoTime() - asked)
                    wr.write(off, buf, n)
                    e.have.add(off, off + n)
                    e.dlBytes.addAndGet(n.toLong())
                    off += n
                    if (tired) break
                    // The host lets only so many in, the main connection is not one of them, and the player waits for its part: this
                    // place is needed more there
                    // (one of the extra ones for each time it was refused)
                    if (e.yield.get() > 0 && kotlin.math.abs(off - e.waitPos) > 4 * NEAR_SEG && System.currentTimeMillis() - e.waitSeen < 500L) {
                        if (e.yield.compareAndSet(1, 0)) { left = true; break }
                    }
                    // The part this connection is writing was deleted behind the player meanwhile (a jump ahead). Its open file is
                    // gone from the folder, so these bytes are on no disk: they must not count as stored (a later jump back here
                    // found "data" it could not read, and the stream was cut), and the connection is of no use here any more.
                    val fl = e.floor
                    if (off <= fl || off - n < fl) { synchronized(e.store) { e.have.remove(0, minOf(off, e.floor)) }; wr.close(); if (off <= fl) break }
                    // Still inside its 512 KB piece after 4 s: this connection is standing between the player and its next bytes.
                    // The piece is released (its bytes are already on disk, so nothing is lost) and the region ahead is left to
                    // the other connections. The connection itself stays open and takes the next free piece - a socket that is
                    // only slow, not dead, is still worth keeping.
                    // (a bigger part gets the time that belongs to it: it has to come in at the same pace)
                    val on = System.currentTimeMillis() - claimAt
                    // (the index at the end is not given up for being slow: a new request brings it no faster and has to wait for the
                    // host again - only a connection that hardly moves is left)
                    val least = if (e.indexFrom in 0..claimStart) SEG / 4 else SEG
                    if (off < claimEnd && on > SLOW_PIECE_MS && (off - claimStart) * SLOW_PIECE_MS / on < least) { slow = 1; break }
                    if (inTheWay(e, off)) break
                    // Enough fast proxies are at work by now: they finish this part sooner than this connection would (what it has
                    // brought in stays)
                    if (claimEnd - off > 64 * 1024 && (e.crew?.fast?.get() ?: 0) >= LanePlan.FAST_CREW && directExtras(e) == 0) break
                }
            }
        } finally {
            if (opened) e.open.decrementAndGet()
            // whatever piece this connection still holds (it may have moved several times)
            synchronized(e.claims) { e.claims.remove(claimStart) }
            afterPiece(e)
        }
        return if (left) 2 else slow
    }

    /** After each piece of an extra connection: what lies behind the player is cleaned up, the progress saved, the cache limit kept. */
    private fun afterPiece(e: FileEntry) {
        trimBehind(e)
        val nowMs = System.currentTimeMillis()
        if (nowMs - e.lastSaved > 2_000) synchronized(e.metaFile) { e.lastSaved = nowMs; saveMeta(e) }
        // A full cache means "fetch less ahead", not "give up on this file": setting [FileEntry.stop] here also stopped the main
        // download, so a file that was playing fine stalled for good the moment the cache filled. This connection now waits and
        // tries again; what is already on disk keeps serving the player.
        if (!makeRoom(0, e.id)) {
            if (nowMs - e.lastFullLog > 30_000L) {
                e.lastFullLog = nowMs
                ServerState.warn("[MediaServer] the media cache is full (limit ${prefs.maxCacheMb} MB) - pausing the read-ahead for ${hostOf(e.url)}")
            }
            Thread.sleep(1_000)
        }
    }

    /**
     * Hands the connection that just finished [from, end) the next piece after it, when it is still free: the new end, or null.
     * The old claim is replaced by the longer one, so the other connections see one continuous region and never a hole.
     */
    private fun extendClaim(e: FileEntry, from: Long, end: Long): Long? = synchronized(e.claims) {
        if (e.total <= end || atRest(e) || e.boosters.get() > directExtras(e)) return null
        val ahead = aheadFor(e)
        val pp = playPos(e)
        // The piece lies behind the player (it jumped ahead): this connection must not go on fetching what was left behind - it
        // used to carry on to the end of its 64 MB request, sixteen of them at once, while the new position waited for data.
        if (end < maxOf(pp, e.floor)) return null
        val to = if (ahead > 0) minOf(e.total, pp + ahead) else e.total
        if (to <= end) return null
        // the next bytes are already taken (another connection, the main download, or they are on disk)
        val covering = e.claims.floorEntry(end)
        if (covering != null && covering.value > end) return null
        val mainAt = mainSpot(e)
        if (mainAt >= 0 && end >= mainAt && end < mainAt + partOf(e)) return null
        if (e.have.contiguousEnd(end) > end) return null
        val near = end < playPos(e) + NEAR_BYTES
        val unit = if (near) NEAR_SEG else SEG
        var newEnd = minOf(to, e.total, (end / unit + 1) * unit)
        e.claims.ceilingEntry(end + 1)?.let { if (it.key < newEnd) newEnd = it.key }
        if (mainAt > end && mainAt < newEnd) newEnd = mainAt
        newEnd = minOf(newEnd, maxOf(end + 1, nextHave(e, end, newEnd)))
        if (newEnd <= end) return null
        e.claims.remove(from)
        e.claims[end] = newEnd
        newEnd
    }

    // ── Read-ahead through free proxies (slow hosts) ──────────────────────────

    /** Tests run their file host on this machine, which is never reached through a proxy otherwise. */
    @Volatile internal var proxiesForLocalTest = false

    /** What was learned about hosts (how slow, how many connections they take): each test starts without it, they share one address. */
    internal fun forgetHostsForTest() { hostTtfb.clear(); hostRefused.clear(); hostTakes.clear(); hostStalled.clear(); proxiesUseless.clear() }

    /** A part of the file a proxied connection is fetching. [revoked]: taken back, the player is close and the direct ones do it. */
    private class Hold(
        val start: Long, end: Long,
        /** For a part the player needs soon: when it has to be there. */
        val due: Long = Long.MAX_VALUE,
        /** false = somebody else is on this part as well (the player is waiting for it): whoever is first. */
        val claimed: Boolean = true,
        /** The first piece of a proxy nobody knows yet: wherever it is, it is worth finishing. */
        val first: Boolean = false,
    ) {
        /** It can be shortened while it is being fetched, see [hurry]. */
        @Volatile var end = end
        /** Everything before this is on disk already. */
        @Volatile var at = start
        /** When the first byte came, and the last one so far. */
        @Volatile var began = 0L
        @Volatile var movedAt = System.currentTimeMillis()
        @Volatile var call: okhttp3.Call? = null
        @Volatile var revoked = false
    }

    /** The proxied connections of one file: up to "Connections per file" minus one, each through a proxy of its own. */
    private class ProxyCrew(val url: String) {
        @Volatile var on = true
        /** What the direct connections bring in alone (bytes per second), 0 = not measured yet. */
        @Volatile var before = 0.0
        /** The proxied connections pause while the direct ones are measured again. */
        @Volatile var resting = false
        /** Connections with a proven proxy, and the ones still looking for one. */
        val lanes = java.util.concurrent.atomic.AtomicInteger(0)
        val looking = java.util.concurrent.atomic.AtomicInteger(0)
        /** Of the [lanes], those that wait for the direct connection whose place they take to finish its part. */
        val joining = java.util.concurrent.atomic.AtomicInteger(0)
        /** How many of the [lanes] have shown to be fast enough for what the player needs soon. */
        val fast = java.util.concurrent.atomic.AtomicInteger(0)
        val holds: MutableSet<Hold> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
        val bytes = AtomicLong()
        val tried = java.util.concurrent.atomic.AtomicInteger(0)
        /** The proxies at work, and those of them that end with the part they are on: a faster one takes their place. */
        val at: MutableSet<FreeProxies.Px> = ConcurrentHashMap.newKeySet()
        val leaving: MutableSet<FreeProxies.Px> = ConcurrentHashMap.newKeySet()
        val swapped = java.util.concurrent.atomic.AtomicInteger(0)
        /** The slowest one that has been measured, when it is slower than it should be. */
        fun slowest(): FreeProxies.Px? = at.filter { it.speed > 0 && it.speed < LanePlan.WANTED_RATE && it !in leaving }.minByOrNull { it.speed }
        val refused = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var worked = false
        /** A part the player waits for is being fetched a second time (one more when that takes long). */
        val hedging = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var hedgedAt = 0L
    }

    /** host -> not before: hosts whose files did not come any faster through proxies. */
    internal val proxiesUseless = ConcurrentHashMap<String, Long>()

    private const val PROXY_SCOUTS = 24
    /** So many are measured at once when all the places are taken, to replace the slow ones. */
    private const val PROXY_AUDITIONS = 4
    /** ...and more while the player is short of data. */
    private const val PROXY_AUDITIONS_SHORT = 10
    /** Working proxies the host refused this file to, without a single one it accepted: the link belongs to this device's address. */
    private const val PROXY_REFUSALS = 6
    private const val PROXY_TRIES = 250
    private const val PROXY_PAUSE_MS = 10 * 60_000L
    private const val PROXY_IDLE_MS = 60_000L
    private const val PROXY_TRIAL_MS = 20_000L
    private const val PROXY_QUICK_TRIAL_MS = 8_000L
    private const val PROXY_MEASURE_MS = 4_000L

    /** Bytes that came through proxies, all files together (for tests and the settings screen). */
    internal val proxiedBytes = AtomicLong()

    /**
     * When a player asks for a file, and every 2 s while it plays: with the option on, the proxies are called in at once when
     * there is something to read ahead. Whether they help is measured while they work (see [runCrew]), not guessed before.
     */
    private fun considerProxies(e: FileEntry, contiguous: Long, window: Long, now: Long): Unit = synchronized(e.crewLock) {
        if (!prefs.enabled || !prefs.freeProxies || e.crew != null || isUnwatched(e)) return
        // Sent away because the host was fast enough - and now it is not: not the full ten minutes then
        if (e.proxyRate > 0 && LanePlan.worthAgain(e.dlRate, e.outRate, e.proxyRate, contiguous / maxOf(1.0, e.outRate), now - e.proxiesLeftAt)) {
            ServerState.info("[Proxies] ${hostOf(e.url)}: only ${"%.1f".format(e.dlRate / 1_048_576)} MB/s without proxies now - trying them again")
            e.proxyRate = 0.0; e.noProxiesUntil = 0L; proxiesUseless.remove(hostOf(e.url))
        }
        if (now < e.noProxiesUntil) return
        // the window is filled, or so close to the end that there is no "far ahead" left for a proxy
        if (contiguous >= window * 9 / 10 || atRest(e) || window < LanePlan.guard(e.outRate) + 8L * 1024 * 1024 || LanePlan.lanes(prefs.connections) == 0) return
        if (now - e.lastFullLog < 90_000L) return // the cache limit holds the read-ahead back
        if (now < (proxiesUseless[hostOf(e.url)] ?: 0L)) return
        val c = ProxyCrew(e.url)
        e.crew = c
        Thread({ runCrew(e, c) }, "media-px-" + e.id.take(6)).apply { isDaemon = true; start() }
    }

    /**
     * How fast the file comes over the direct connections alone right now: the proxied ones hand back what they are on and rest
     * for these few seconds. null = cannot be told (the window filled up, playback ended).
     */
    private fun directSpeed(e: FileEntry, c: ProxyCrew): Double? {
        c.resting = true
        try {
            for (h in c.holds) takeBack(e, c, h)
            startBoosters(e)
            Thread.sleep(2_000)
            val t0 = System.currentTimeMillis()
            val b0 = e.dlBytes.get() - c.bytes.get()
            Thread.sleep(PROXY_MEASURE_MS)
            val rate = (e.dlBytes.get() - c.bytes.get() - b0) * 1000.0 / maxOf(1L, System.currentTimeMillis() - t0)
            return if (proxiesWanted(e, c) && !windowFull(e) && !atRest(e)) rate else null
        } finally {
            c.resting = false
        }
    }

    /** Nothing left to fetch in the read-ahead window. */
    private fun windowFull(e: FileEntry): Boolean {
        val pos = playPos(e)
        val ahead = aheadFor(e).takeIf { it > 0 } ?: e.total
        return e.have.firstGapFrom(minOf(maxOf(pos, e.floor), e.total)) >= minOf(e.total, pos + ahead)
    }

    /**
     * What the player will need in a moment and a proxy has not finished is taken back at once, and the main (direct) download is
     * sent there: a proxy must never be what the player waits for.
     */
    private fun takeBack(e: FileEntry, c: ProxyCrew, h: Hold) {
        synchronized(e.claims) {
            if (h.revoked || h !in c.holds) return // finished meanwhile: its place in the claims may already be someone else's
            h.revoked = true
            if (!h.claimed) return
            e.claims.remove(h.start)
        }
        if (e.have.firstGapFrom(maxOf(playPos(e), e.floor)) == h.at) { e.lastFocusAt = System.currentTimeMillis(); e.focus = h.at }
    }

    /**
     * The player comes close to a part a proxy is still fetching, or that part is late. One that hangs or crawls is taken back. One
     * that is coming in well goes on - somebody else would first have to wait for the host again - but only with the next two
     * seconds' worth: the rest is free for the others.
     */
    private fun hurry(e: FileEntry, c: ProxyCrew, h: Hold, now: Long, hung: Boolean = false) {
        val rate = if (h.began == 0L) 0.0 else (h.at - h.start) * 1000.0 / maxOf(1L, now - h.began)
        if (hung || h.began == 0L || now - h.movedAt > 1_500L || (now - h.began > 1_500L && rate < LanePlan.MIN_LANE_RATE)) {
            takeBack(e, c, h)
            // (it does not sit there until the read times out, either)
            runCatching { h.call?.cancel() }
            return
        }
        val keep = maxOf(256L * 1024, (rate * 2).toLong())
        synchronized(e.claims) {
            if (h.revoked || h !in c.holds || h.end - h.at <= keep + 256 * 1024) return
            h.end = h.at + keep
            if (h.claimed) e.claims[h.start] = h.end
        }
    }

    /** Why this link must not go through a proxy, or null. Blocks (it may ask the host once whether the headers are needed). */
    /** For the "[Play]" line: whether free proxies can take part in playing this link, and if not, why. */
    internal fun proxyNote(url: String, hls: Boolean, viaMedia: Boolean): String {
        val p = prefs
        val host = hostOf(url)
        val rest = ((proxiesUseless[host] ?: 0L) - System.currentTimeMillis()) / 60_000 + 1
        return "free proxies: " + when {
            !p.freeProxies -> "off (Settings > Media server)"
            hls -> "not used - this is a stream in many small pieces (m3u8), they only help with single video files"
            !viaMedia -> "not used - the relay passes this link on as it is, only the media server uses them"
            !p.enabled -> "not used - the media server is off"
            LanePlan.lanes(p.connections) == 0 -> "not used - only 1 connection is set, and one always stays direct"
            !url.startsWith("https://", true) -> "not used - the link is not encrypted (a proxy could read and change it)"
            isPrivateHost(host) && !proxiesForLocalTest -> "not used - the link is on the local network"
            rest > 1 -> "resting for this host - they were not faster there (tried again in about $rest min)"
            else -> "on for this link - what they do follows in the [Proxies] lines"
        }
    }

    private fun noProxyReason(e: FileEntry): String? {
        val url = e.url
        val host = hostOf(url)
        if (!url.startsWith("https://", true)) return "it is not encrypted (a proxy could read and change it)"
        if (isPrivateHost(host) && !proxiesForLocalTest) return "it is on the local network"
        if (host == "settlar.io" || host.endsWith(".settlar.io")) return "it needs headers"
        if (runCatching { com.cncverse.stremiobridge.network.CfCookieStore.get(host) }.getOrNull() != null) return "its Cloudflare pass is bound to this device's address"
        if (LanePlan.specialHeaders(e.src.headers)) {
            // Many extensions attach a Referer to every link, needed or not: the host is asked without them
            val needed = HeaderNeed.verdict(url, e.src.headers)
                ?: (!runCatching { HeaderNeed.plays(url) }.getOrDefault(false)).also { HeaderNeed.record(HeaderNeed.keyOf(host, e.src.headers), it) }
            if (needed) return "it needs headers"
        }
        return null
    }

    private fun proxiesWanted(e: FileEntry, c: ProxyCrew): Boolean =
        c.on && prefs.enabled && prefs.freeProxies && !e.stop && !e.passthrough && !e.isPlaylist && e.url == c.url

    /** The request a proxy carries: no header of the extension, no cookie - only what any player sends. */
    private fun proxyRequest(e: FileEntry, url: String, from: Long, to: Long): okhttp3.Request {
        val ua = e.src.headers.entries.firstOrNull { it.key.equals("user-agent", true) && it.value.isNotBlank() }?.value ?: UA
        return okhttp3.Request.Builder().url(url).header("Range", "bytes=$from-${to - 1}")
            .apply { runCatching { header("User-Agent", ua) }.onFailure { header("User-Agent", UA) } }.build()
    }

    /** Whether the file should come in faster than it does: until it is twice as fast as the video, slow proxies are replaced. */
    private fun wantsFaster(e: FileEntry): Boolean = !atRest(e) && e.dlRate < 2 * (fileRate(e) ?: maxOf(e.outRate, 1.5 * 1_048_576))

    /** Keeps the crew of one file going: finds proxies, replaces the ones that leave, and stops when they do not help. */
    private fun runCrew(e: FileEntry, c: ProxyCrew) {
        val host = hostOf(c.url)
        val mb = 1_048_576.0
        fun giveUp(why: String, forMs: Long = PROXY_PAUSE_MS) {
            e.noProxiesUntil = System.currentTimeMillis() + forMs
            ServerState.info("[Proxies] $host: $why")
        }
        try {
            noProxyReason(e)?.let { giveUp("not using free proxies for this link - $it", 6 * 3_600_000L); return }
            val most = LanePlan.lanes(prefs.connections)
            ServerState.info("[Proxies] $host: looking for free proxies for up to $most of the ${prefs.connections} connections (1 always stays direct)")
            var idleSince = System.currentTimeMillis()
            // measured while the first proxies are being looked for: the speed without them, over the last few seconds
            var soloAt = idleSince
            var soloBytes = e.dlBytes.get() - c.bytes.get()
            var trialAt = 0L
            var trialBytes = 0L
            var told = 0
            var measuredAgain = false
            FreeProxies.refreshIfDue()
            while (proxiesWanted(e, c)) {
                val target = LanePlan.room(most, c.fast.get())
                // beside the crew: a slow answer must not keep it from handing parts back to the direct connections
                val due = FreeProxies.isDue()
                if (due) Thread({ runCatching { FreeProxies.refreshIfDue() } }, "media-px-list").apply { isDaemon = true; start() }
                val now = System.currentTimeMillis()
                val pos = playPos(e)
                // The player has come close to something a proxy is still fetching: the direct connections take it over at once
                val near = pos + LanePlan.handBack(e.outRate)
                // (a small piece close to the player has its own time limit, and what lies behind the player is of no use)
                for (h in c.holds) when {
                    // it was coming in and stopped: with a part the player needs soon that is noticed quickly
                    h.began > 0L && now - h.movedAt > (if (h.due == Long.MAX_VALUE) 3_000L else 1_200L) -> hurry(e, c, h, now, hung = true)
                    h.first && now - h.movedAt < 3_000L -> {}
                    h.end <= pos || h.at > pos + aheadFor(e).coerceAtLeast(64L * 1024 * 1024) * 2 -> if (h.claimed) takeBack(e, c, h)
                    h.due == Long.MAX_VALUE -> if (h.at < near && (h.began > 0L || now - h.movedAt > 2_500L)) hurry(e, c, h, now)
                    now > h.due -> hurry(e, c, h, now)
                }
                // (until it is measured, all the direct connections are at work, whatever the proxies do)
                val direct = e.dlBytes.get() - c.bytes.get()
                if (c.lanes.get() > 0 && c.before > 0.0) { soloAt = now; soloBytes = direct }
                else if (now - soloAt >= PROXY_MEASURE_MS) {
                    c.before = maxOf(1.0, (direct - soloBytes) * 1000.0 / (now - soloAt))
                    soloAt = now; soloBytes = direct
                }
                if (windowFull(e) || atRest(e)) {
                    // nothing to do for them now; after a minute the crew leaves (it is called again when the window runs down)
                    trialAt = 0L
                    if (now - idleSince > PROXY_IDLE_MS) break
                    Thread.sleep(500); continue
                }
                idleSince = now
                val lanes = c.lanes.get()
                if (lanes < target) {
                    // nothing left to try, and nobody at work or still trying: the list has to change first
                    if (lanes == 0 && c.looking.get() == 0 && !FreeProxies.hasAny(host) && !due && !FreeProxies.isRefreshing()) {
                        giveUp("no free proxy left to try for now - looking at the list again in 5 minutes", 5 * 60_000L); break
                    }
                    // several look at once: most proxies of a free list do not work. (It used to be three after 400 tries: of a list of
                    // 5,000 the rest was never reached, and the ones at work were gone one by one until none was left.)
                    val want = minOf(PROXY_SCOUTS, (target - lanes) * 3, c.looking.get() + FreeProxies.atHand(host))
                    // (counted once: when the last proxies of the list are taken meanwhile, a new thread finds nothing and ends at once -
                    // "until enough are looking" then started thread after thread without a pause, a full processor core's worth)
                    repeat(want - c.looking.get()) {
                        c.looking.incrementAndGet()
                        Thread({ runLane(e, c, host, most) }, "media-px-l-" + e.id.take(6)).apply { isDaemon = true; start() }
                    }
                } else if (wantsFaster(e)) {
                    // every place is taken, some by slow ones: others are measured beside them
                    c.slowest()?.let { slow ->
                        val short = e.have.contiguousEnd(maxOf(pos, e.floor)) - maxOf(pos, e.floor) < LanePlan.guard(e.outRate)
                        val want = minOf(if (short) PROXY_AUDITIONS_SHORT else PROXY_AUDITIONS, c.looking.get() + FreeProxies.atHand(host, slow.speed * 1.3))
                        repeat(want - c.looking.get()) {
                            c.looking.incrementAndGet()
                            Thread({ runLane(e, c, host, most) }, "media-px-l-" + e.id.take(6)).apply { isDaemon = true; start() }
                        }
                    }
                }
                if ((lanes < target || c.slowest() != null) && FreeProxies.sweepDue())
                    Thread({ runCatching { FreeProxies.sweep { c.on } } }, "media-px-sweep").apply { isDaemon = true; start() }
                if (!c.worked && c.refused.get() >= PROXY_REFUSALS) {
                    giveUp("${c.refused.get()} working proxies were refused this file - the link only works from this device's address", 6 * 3_600_000L); break
                }
                if (!c.worked && c.tried.get() >= PROXY_TRIES) {
                    giveUp("none of ${c.tried.get()} free proxies works at the moment - trying again in ${PROXY_PAUSE_MS / 60_000} minutes"); break
                }
                // On trial: with proxies at work the file has to come in faster than it did without them
                if (lanes == 0) trialAt = 0L
                else if (trialAt == 0L) { trialAt = now; trialBytes = e.dlBytes.get() }
                else if (now - trialAt >= PROXY_QUICK_TRIAL_MS) {
                    val rate = (e.dlBytes.get() - trialBytes) * 1000.0 / (now - trialAt)
                    // much slower than without: looked into at once, everything else after the full time
                    if (now - trialAt >= PROXY_TRIAL_MS || rate < c.before * 0.7) {
                        // The first measurement can be far off: many hosts are fast for a few seconds only and throttle then, and the
                        // connections are only starting up. So unless the proxies clearly win, the direct ones are measured again.
                        // (that takes a few seconds without the proxies: not while the player is short of data)
                        val short = e.have.contiguousEnd(pos) - pos < maxOf(LanePlan.guard(e.outRate), aheadFor(e).let { if (it > 0) refillMark(e, it) else 0L })
                        if (!LanePlan.helps(c.before, rate) || (!measuredAgain && !short)) {
                            val solo = directSpeed(e, c)
                            if (solo == null) { trialAt = 0L; continue }
                            c.before = maxOf(1.0, solo); measuredAgain = true
                        }
                        val helps = LanePlan.helps(c.before, rate)
                        if (!helps) {
                            proxiesUseless[host] = System.currentTimeMillis() + PROXY_PAUSE_MS
                            e.proxyRate = rate; e.proxiesLeftAt = System.currentTimeMillis()
                            giveUp("free proxies are not faster here (${"%.1f".format(rate / mb)} MB/s with them, ${"%.1f".format(c.before / mb)} without) - direct connections only for ${PROXY_PAUSE_MS / 60_000} minutes"); break
                        }
                        FreeProxies.save()
                        if (told++ % 3 == 0) ServerState.info("[Proxies] $host: ${"%.1f".format(rate / mb)} MB/s with $lanes connection(s) through free proxies (${"%.1f".format(c.before / mb)} without)" + paceOf(c))
                        trialAt = System.currentTimeMillis(); trialBytes = e.dlBytes.get()
                    }
                }
                Thread.sleep(250)
            }
        } catch (t: Throwable) {
            ServerState.warn("[Proxies] $host: stopped (${t.javaClass.simpleName}: ${t.message})")
            e.noProxiesUntil = System.currentTimeMillis() + PROXY_PAUSE_MS
        } finally {
            c.on = false
            for (h in c.holds) takeBack(e, c, h)
            e.crew = null
            FreeProxies.save()
        }
    }

    /** How fast the single proxies are, for the log. */
    private fun paceOf(c: ProxyCrew): String {
        val known = c.at.map { it.speed * 8 / 1e6 }.filter { it > 0 }
        if (known.isEmpty()) return ""
        return " - ${known.count { it >= LanePlan.WANTED_RATE * 8 / 1e6 }} of them bring 4 Mbit/s or more, the fastest ${"%.1f".format(known.max())}, the slowest ${"%.1f".format(known.min())}; " +
            "${c.tried.get()} tested so far, ${c.swapped.get()} slow one(s) replaced"
    }

    /** One connection's life: finds a proxy that delivers this file, works through it until it stops being useful, finds the next. */
    private fun runLane(e: FileEntry, c: ProxyCrew, host: String, most: Int) {
        var looking = true
        fun room() = LanePlan.room(most, c.fast.get())
        try {
            while (proxiesWanted(e, c)) {
                val full = c.lanes.get() >= room()
                val slow = if (full) (if (wantsFaster(e)) c.slowest() else null) ?: return else null
                val px = FreeProxies.take(host, faster = (slow?.speed ?: 0.0) * 1.3) ?: return // the list is used up: the crew asks for a new one when it is due
                var verdict = FreeProxies.Verdict.DEAD
                try {
                    c.tried.incrementAndGet()
                    val known = knownPiece(e)
                    val req = proxyRequest(e, c.url, known?.first ?: 0L, (known?.first ?: 0L) + (known?.second?.size ?: 1024))
                    verdict = FreeProxies.check(px, req, e.total, known?.second)
                    if (verdict == FreeProxies.Verdict.REFUSED) c.refused.incrementAndGet()
                    if (verdict != FreeProxies.Verdict.GOOD || !proxiesWanted(e, c)) continue
                    c.worked = true
                    // a place among the working ones (several may be ready at the same moment)
                    if (c.lanes.incrementAndGet() > room()) {
                        c.lanes.decrementAndGet()
                        // no place is free: it shows on a part far ahead how fast it is, and takes the place of the slowest if it is faster
                        if (!wantsFaster(e)) return
                        if (px.speed == 0.0) { verdict = audition(e, c, px); if (verdict != FreeProxies.Verdict.GOOD || px.speed == 0.0) continue }
                        val out = synchronized(c.leaving) { c.slowest()?.takeIf { LanePlan.isBetter(px.speed, it.speed) }?.also { c.leaving.add(it) } } ?: continue
                        val until = System.currentTimeMillis() + 15_000L
                        while (out in c.at && System.currentTimeMillis() < until && proxiesWanted(e, c)) Thread.sleep(50)
                        c.leaving.remove(out)
                        if (c.lanes.incrementAndGet() > room()) { c.lanes.decrementAndGet(); continue }
                        c.swapped.incrementAndGet()
                    }
                    looking = false; c.looking.decrementAndGet()
                    // the direct connection whose place it takes ends with the part it is on
                    c.joining.incrementAndGet()
                    try {
                        val until = System.currentTimeMillis() + 5_000L
                        while (1 + e.boosters.get() + c.lanes.get() - c.joining.get() >= prefs.connections && System.currentTimeMillis() < until && proxiesWanted(e, c)) Thread.sleep(50)
                    } finally { c.joining.decrementAndGet() }
                    c.at.add(px)
                    try { verdict = work(e, c, px) } finally { c.lanes.decrementAndGet(); c.at.remove(px); c.looking.incrementAndGet(); looking = true }
                } finally {
                    FreeProxies.give(px, host, verdict)
                }
            }
        } catch (_: Throwable) {
            // a proxied connection never fails the playback
        } finally {
            if (looking) c.looking.decrementAndGet()
        }
    }

    /** One small part well ahead of the player through a proxy nobody has measured yet. Nothing is wasted: the part is kept. */
    private fun audition(e: FileEntry, c: ProxyCrew, px: FreeProxies.Px): FreeProxies.Verdict {
        val pos = maxOf(playPos(e), e.floor)
        val ahead = aheadFor(e).takeIf { it > 0 } ?: e.total
        val hold = claimFar(e, c, pos + LanePlan.guard(e.outRate), minOf(e.total, pos + ahead)) { LanePlan.pieceSize(0.0) } ?: return FreeProxies.Verdict.GOOD
        try {
            return e.store.rw(true).use { fetchHold(e, c, FreeProxies.clientFor(px), px, hold, ByteArray(64 * 1024), it) }
        } catch (_: IOException) {
            return FreeProxies.Verdict.DEAD
        } finally {
            synchronized(e.claims) { if (!hold.revoked && hold.claimed) e.claims.remove(hold.start); c.holds.remove(hold) }
            afterPiece(e)
        }
    }

    /** Fetches piece after piece through [px]: well ahead of the player, and close to it when that is short of data and [px] is fast. */
    private fun work(e: FileEntry, c: ProxyCrew, px: FreeProxies.Px): FreeProxies.Verdict {
        val client = FreeProxies.clientFor(px)
        val buf = ByteArray(64 * 1024)
        var failures = 0
        var idleSince = System.currentTimeMillis()
        var fast = false
        fun rate(isFast: Boolean) { if (isFast != fast) { fast = isFast; c.fast.addAndGet(if (isFast) 1 else -1) } }
        rate(LanePlan.isFast(px.speed, e.directSpeed))
        try { e.store.rw(true).use { wr ->
            while (proxiesWanted(e, c)) {
                if (px in c.leaving) return FreeProxies.Verdict.GOOD
                if (c.resting) { idleSince = System.currentTimeMillis(); Thread.sleep(100); continue }
                val pos = maxOf(playPos(e), e.floor)
                val ahead = aheadFor(e).takeIf { it > 0 } ?: e.total
                val guard = LanePlan.guard(e.outRate)
                var hold: Hold? = null
                if (atRest(e)) {
                    if (System.currentTimeMillis() - idleSince > PROXY_IDLE_MS) return FreeProxies.Verdict.GOOD
                    Thread.sleep(300); continue
                }
                // (one that nobody knows yet may show what it can do here: its first piece is small and has a time limit)
                // (the player has stood still for three seconds: whoever is there helps)
                if (e.waitedMs > 3_000L && System.currentTimeMillis() - e.waitSeen < 400L) hold = hedge(e, c, px)
                if (hold != null) {}
                else if (if (px.speed == 0.0) e.directSpeed < LanePlan.NEAR_LANE_RATE * 2 else LanePlan.isFast(px.speed, e.directSpeed)) {
                    hold = hedge(e, c, px)
                    if (hold == null && e.have.contiguousEnd(pos) - pos < guard) {
                        // (one that nobody knows yet leaves the very next megabytes to the direct connection: many are too slow for them)
                        val from = if (px.speed == 0.0) pos + LanePlan.UNKNOWN_FROM else pos
                        hold = claimFar(e, c, from, minOf(e.total, pos + minOf(guard, ahead)), NEAR_SEG, px) { LanePlan.nearPiece(px.speed, it - pos, e.outRate, px.wait) }
                    }
                }
                if (hold == null) hold = claimFar(e, c, pos + guard, minOf(e.total, pos + ahead)) { LanePlan.pieceSize(px.speed, px.wait) }
                // Nothing to do for the moment (the player is looking at the index at the end): one that nobody knows yet shows on the
                // start of the file how fast it is, so that it is known when the player gets going
                if (hold == null && px.speed == 0.0) hold = claimFar(e, c, e.floor, minOf(e.total, e.floor + 32L * 1024 * 1024), first = true) { LanePlan.pieceSize(0.0) }
                if (hold == null) {
                    if (System.currentTimeMillis() - idleSince > PROXY_IDLE_MS) return FreeProxies.Verdict.GOOD
                    Thread.sleep(300); continue
                }
                try {
                    val v = fetchHold(e, c, client, px, hold, buf, wr)
                    if (v != FreeProxies.Verdict.GOOD) return v
                    failures = 0
                    rate(LanePlan.isFast(px.speed, e.directSpeed))
                } catch (_: IOException) {
                    // it hung or broke off: not one for what is needed soon, for now
                    px.speed *= 0.5
                    rate(LanePlan.isFast(px.speed, e.directSpeed))
                    if (++failures >= 2) return FreeProxies.Verdict.DEAD
                } finally {
                    synchronized(e.claims) { if (!hold.revoked && hold.claimed) e.claims.remove(hold.start); c.holds.remove(hold) }
                    if (!hold.claimed) c.hedging.decrementAndGet()
                    afterPiece(e)
                }
                idleSince = System.currentTimeMillis()
            }
        } } finally { rate(false) }
        return FreeProxies.Verdict.GOOD
    }

    private fun fetchHold(
        e: FileEntry, c: ProxyCrew, client: okhttp3.OkHttpClient, px: FreeProxies.Px, hold: Hold, buf: ByteArray, wr: ChunkStore.Rw,
    ): FreeProxies.Verdict {
        val t0 = System.currentTimeMillis()
        val call = client.newCall(proxyRequest(e, c.url, hold.start, hold.end))
        hold.call = call
        call.execute().use { r ->
            // the same file, from the place asked for - anything else (an error page, a limit reached) ends this proxy's work here
            if (r.code != 206 || FreeProxies.totalOf(r.header("Content-Range")) != e.total || parseStart(r.header("Content-Range")) != hold.start)
                return FreeProxies.Verdict.REFUSED
            val input = r.body?.byteStream() ?: return FreeProxies.Verdict.DEAD
            // How long it takes to begin and how fast it is then are two things: taken together, a fast proxy looked slow on small pieces
            val began = System.currentTimeMillis()
            hold.began = began; hold.movedAt = began
            px.wait = if (px.wait == 0L) began - t0 else (px.wait * 3 + (began - t0) * 2) / 5
            var off = hold.start
            var halfAt = 0L; var halfOff = 0L
            while (off < hold.end && !hold.revoked && proxiesWanted(e, c)) {
                if (halfAt == 0L && off - hold.start >= (hold.end - hold.start) / 2) { halfAt = System.currentTimeMillis(); halfOff = off }
                val n = input.read(buf, 0, minOf(buf.size.toLong(), hold.end - off).toInt())
                if (n < 0) throw IOException("cut off")
                wr.write(off, buf, n)
                e.have.add(off, off + n)
                e.dlBytes.addAndGet(n.toLong()); c.bytes.addAndGet(n.toLong()); proxiedBytes.addAndGet(n.toLong())
                off += n
                hold.at = off; hold.movedAt = System.currentTimeMillis()
                if (!hold.claimed && e.have.contiguousEnd(off) >= hold.end) return FreeProxies.Verdict.GOOD // the other one was first
                // deleted behind the player meanwhile (it jumped ahead): these bytes are on no disk (see downloadSegment)
                val fl = e.floor
                if (off - n < fl) { synchronized(e.store) { e.have.remove(0, minOf(off, e.floor)) }; wr.close(); if (off <= fl) return FreeProxies.Verdict.GOOD }
                val ms = System.currentTimeMillis() - t0
                if (ms > 8_000 && (off - hold.start) * 1000.0 / ms < LanePlan.MIN_LANE_RATE) return FreeProxies.Verdict.SLOW
            }
            val done = System.currentTimeMillis()
            // a new connection starts slowly, the more so the further away it is: the second half says how fast it is
            val rate = maxOf((off - hold.start) * 1000.0 / maxOf(1L, done - began), if (halfAt > 0 && done - halfAt >= 200) (off - halfOff) * 1000.0 / (done - halfAt) else 0.0)
            if (off - hold.start >= 128 * 1024) px.speed = if (px.speed == 0.0) rate else px.speed * 0.6 + rate * 0.4
            return if (off >= hold.end && rate < LanePlan.MIN_LANE_RATE) FreeProxies.Verdict.SLOW else FreeProxies.Verdict.GOOD
        }
    }

    /**
     * The player has been waiting for a part for more than a second (the direct connection that is on it is slow, or its host takes
     * its time): it is asked for a second time through a proxy, and whoever is first delivers it.
     */
    private fun hedge(e: FileEntry, c: ProxyCrew, px: FreeProxies.Px): Hold? {
        val now = System.currentTimeMillis()
        val at = e.waitPos
        // (right after a jump at once, when this one is known to be fast: that part decides how soon the picture is back)
        val patience = if (now - e.jumpAt < 3_000L && px.speed > 0) 0L else 1_200L
        if (now - e.waitSeen > 400L || e.waitedMs < patience || e.have.contiguousEnd(at) > at) return null
        synchronized(c) {
            if (c.hedging.get() >= 3 || c.hedging.get() > 0 && now - c.hedgedAt < 2_000L) return null
            c.hedging.incrementAndGet(); c.hedgedAt = now
        }
        val end = minOf(e.total, at + NEAR_SEG).let { minOf(it, maxOf(at + 1, nextHave(e, at, it))) }
        return Hold(at, end, now + LanePlan.nearTime(end - at, px.speed, px.wait), claimed = false).also { c.holds.add(it) }
    }

    /**
     * The next missing part from [from] on that nobody is fetching, at most [sizeAt] (its place) long; the [room] in front of the
     * main download stays free for it. [soonBy]: the player needs it soon, so this proxy gets only so much time for it.
     */
    private fun claimFar(
        e: FileEntry, c: ProxyCrew, from: Long, to: Long, room: Long = 8L * 1024 * 1024, soonBy: FreeProxies.Px? = null, first: Boolean = false, sizeAt: (Long) -> Long,
    ): Hold? = synchronized(e.claims) {
        val mainAt = mainSpot(e)
        var off = e.have.firstGapFrom(from)
        var guard = 0
        while (off < to && guard++ < 10_000) {
            if (mainAt >= 0 && off >= mainAt && off < mainAt + room) { off = e.have.firstGapFrom(mainAt + room); continue }
            val covering = e.claims.floorEntry(off)
            if (covering != null && covering.value > off) { off = e.have.firstGapFrom(covering.value); continue }
            var end = minOf(to, e.total, off + sizeAt(off))
            e.claims.ceilingEntry(off + 1)?.let { if (it.key < end) end = it.key }
            if (mainAt > off && mainAt < end) end = mainAt
            end = minOf(end, maxOf(off + 1, nextHave(e, off, end)))
            if (end <= off) { off++; continue }
            e.claims[off] = end
            val due = if (soonBy == null) Long.MAX_VALUE else System.currentTimeMillis() + LanePlan.nearTime(end - off, soonBy.speed, soonBy.wait)
            return Hold(off, end, due, first = first).also { c.holds.add(it) }
        }
        null
    }

    private fun parseTotal(contentRange: String?): Long? =
        contentRange?.substringAfter('/', "")?.trim()?.toLongOrNull()

    private fun parseStart(contentRange: String?): Long? =
        contentRange?.substringAfter("bytes ", "")?.substringBefore('-')?.trim()?.toLongOrNull()

    private val readerSeq = java.util.concurrent.atomic.AtomicLong()

    /** The position being played: the lowest position among the readers active in the last minute, else the last one read. */
    private fun playPos(e: FileEntry): Long =
        PlayHead.position(e.readers.values, e.outBytes.get(), System.currentTimeMillis(), e.lastPlayed.at, e.lastRead)

    /** Like [playPos], for deleting what was watched: a connection the player may still come back to counts as well. */
    private fun keepPos(e: FileEntry): Long =
        PlayHead.position(e.readers.values, e.outBytes.get(), System.currentTimeMillis(), e.lastPlayed.at, e.lastRead, countAside = true)

    /** The connections of the player that count, see [PlayHead]. */
    private fun liveReaders(e: FileEntry): List<LongArray> { val out = e.outBytes.get(); return e.readers.values.filter { !PlayHead.isLeft(it, out) } }

    /** Nobody is reading this file: no connection that counts, and no request lately (some players make a new one for every few MB). */
    private fun isUnwatched(e: FileEntry): Boolean = System.currentTimeMillis() - e.lastAccess > 30_000L && liveReaders(e).isEmpty()

    /** Deletes the 2 MB pieces that lie more than KEEP_BEHIND behind the playing position (only for sources that can seek). */
    private fun trimBehind(e: FileEntry) = synchronized(e.store) {
        val pp = keepPos(e)
        if (!e.ranges || e.total < 0 || pp <= 0) return@synchronized
        if (!PlayHead.isPlaying(e.readers.values, pp, e.lastPlayed.played)) return@synchronized
        val keepFrom = pp - KEEP_BEHIND
        val firstKept = keepFrom / ChunkStore.CHUNK
        if (keepFrom <= 0 || firstKept <= e.floor / ChunkStore.CHUNK) return@synchronized
        e.store.deleteBefore(firstKept)
        e.have.remove(0, firstKept * ChunkStore.CHUNK)
        e.floor = firstKept * ChunkStore.CHUNK
    }

    /** The size of the file at [src] when it answers a range request (206), else null. */
    private fun rangedTotal(client: okhttp3.OkHttpClient, src: MediaSource): Long? = runCatching {
        client.newCall(requestFor(src, src.url, "bytes=0-1")).execute().use { r ->
            if (r.code == 206) parseTotal(r.header("Content-Range")) else null
        }
    }.getOrNull()

    /**
     * Whether [src] carries exactly the file of [e]: same size, and 64 KB that are already on disk here (just behind the playing
     * position) are the same bytes there. A file without such a piece on disk is taken on its size alone (a multi-megabyte
     * video of exactly the same size is the same upload).
     */
    private fun sameFile(e: FileEntry, client: okhttp3.OkHttpClient, src: MediaSource): Boolean {
        val total = rangedTotal(client, src) ?: return false
        if (total != e.total) return false
        val (at, mine) = knownPiece(e) ?: return true
        val len = mine.size
        return runCatching {
            client.newCall(requestFor(src, src.url, "bytes=$at-${at + len - 1}")).execute().use { r ->
                if (r.code != 206) return@use false
                val theirs = r.body?.bytes() ?: return@use false
                theirs.size == len && theirs.contentEquals(mine)
            }
        }.getOrDefault(false)
    }

    /** 64 KB of the file that are on disk (just behind the playing position when there are any there), with where they are. */
    private fun knownPiece(e: FileEntry): Pair<Long, ByteArray>? {
        val len = 64 * 1024
        val near = maxOf(e.floor, playPos(e).coerceAtMost(e.total) - 4L * 1024 * 1024)
        val at = listOf(near, e.floor, 0L).firstOrNull { p -> p >= e.floor && p + len <= e.total && e.have.contiguousEnd(p) >= p + len }
            ?: return null
        val mine = ByteArray(len)
        return runCatching { e.store.rw(false).use { it.read(at, mine, len) }; at to mine }.getOrNull()
    }

    private const val MAX_SWITCHES = 4

    /**
     * Failover: another link of the same title that carries this very file takes over the download, from the byte reached, so
     * the player never notices. The other links of the answer are tried first; when none is the same file, the extension that
     * found this link is asked for the title again (a link that ran out during a long pause comes back fresh). Returns true
     * when the source was switched.
     */
    private fun switchSource(e: FileEntry, why: String): Boolean {
        val now = System.currentTimeMillis()
        if (e.switches >= MAX_SWITCHES || now - e.lastSwitchTry < 20_000L || e.total <= 0 || !e.ranges) return false
        e.lastSwitchTry = now
        val ref = TitleLinks.refOf(e.id) ?: return false
        val client = clientFor(e.id, e.src).newBuilder().readTimeout(15, TimeUnit.SECONDS).build()
        fun take(src: MediaSource, how: String): Boolean {
            val from = hostOf(e.url)
            e.src = src
            e.url = src.url
            // closed ranges ("bytes=N-<end>") from now on: they work on every host that answered the checks above with 206
            e.closedTotal = e.total
            e.switches++
            ServerState.info("[MediaServer] failover: $from $why - carrying on from ${playPos(e) / 1_048_576} MB on ${hostOf(src.url)} ($how, same file)")
            return true
        }
        // 1. the other links of the answer, best first (a few: each costs a request or two)
        val sibs = TitleLinks.siblings(ref, e.url).take(10)
        for (l in sibs) {
            if (e.stop) return false
            if (sameFile(e, client, l.src)) return take(l.src, "another link" + (l.provider?.let { " from $it" } ?: ""))
        }
        // 2. a fresh link from the extension that found this one
        val fresh = TitleLinks.freshLinks ?: return false
        if (ref.provider == null) return false
        ServerState.info("[MediaServer] ${hostOf(e.url)} $why - no other link is the same file, asking ${ref.provider} for a fresh one")
        val links = runCatching {
            kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(45_000L) { fresh(ref) } }
        }.getOrNull().orEmpty().map { it.src }.filter { it.url != e.url }.distinctBy { it.url }.take(12)
        for (src in links) {
            if (e.stop) return false
            if (sameFile(e, client, src)) return take(src, "fresh link from ${ref.provider}")
        }
        ServerState.warn("[MediaServer] failover: none of ${sibs.size + links.size} other link(s) of ${ref.type}/${ref.id} is the same file")
        return false
    }

    /**
     * The end of a file that was opened ahead of time: players look there for the index (.mkv, .mp4) before they start, which costs
     * them another round to a slow host.
     */
    private fun fetchIndex(e: FileEntry) {
        val from = e.total - NEAR_SEG
        if (from < 64L * 1024 * 1024 || e.have.contiguousEnd(from) >= e.total) return
        synchronized(e.claims) { if (isClaimed(e, from)) return; e.claims[from] = e.total }
        val client = clientFor(e.id, e.src).newBuilder().readTimeout(STALL_READ_S, TimeUnit.SECONDS).build()
        e.store.rw(true).use { downloadSegment(e, client, from, e.total, ByteArray(128 * 1024), it) }
    }

    /** Where a request of the main connection from [pos] on ends on a [strict] host: before the next part that is on disk or taken. */
    private fun strictEnd(e: FileEntry, pos: Long): Long {
        val most = minOf(e.total, pos + REQUEST_SPAN)
        val taken = synchronized(e.claims) { e.claims.ceilingKey(pos + 1) } ?: Long.MAX_VALUE
        return maxOf(pos + 1, minOf(most, taken, nextHave(e, pos, most)))
    }

    /** The end of a film holds its index: players look at it before they begin, and only for a moment. */
    private const val INDEX_SPAN = 24L * 1024 * 1024

    /**
     * The player asks for the end of the film from [from] on. A connection of its own fetches that, and the main one stays where
     * it is: sent there and back it needed two new requests, which a host that counts them refused - the player waited more than a
     * minute for one small piece. Only when this one is refused too does the main one go there.
     */
    private fun startIndex(e: FileEntry, from: Long, early: Boolean = false) {
        synchronized(e.claims) {
            if (e.indexFrom >= 0 || isClaimed(e, from)) return
            e.indexFrom = from
        }
        val t = Thread({
            var refused = 0
            try {
                val client = clientFor(e.id, e.src).newBuilder().readTimeout(STALL_READ_S, TimeUnit.SECONDS).build()
                e.store.rw(true).use { wr ->
                    val buf = ByteArray(128 * 1024)
                    while (!e.stop) {
                        val at = e.have.firstGapFrom(from)
                        // done, or the player has what it wanted and went back to the film
                        if (at >= e.total || (!early && at > from && e.readers.values.none { it[0] >= from })) break
                        val end = synchronized(e.claims) {
                            if (isClaimed(e, at)) return@synchronized -1L
                            minOf(e.total, at + INDEX_PIECE).let { m -> minOf(m, e.claims.ceilingKey(at + 1) ?: m) }.also { e.claims[at] = it }
                        }
                        if (end < 0) { Thread.sleep(100); continue }
                        try { downloadSegment(e, client, at, end, buf, wr) } catch (x: IOException) {
                            // the main one is asked to go: it gives up its place for this
                            if (e.readers.values.any { it[0] >= from }) e.yield.set(1)
                            if (++refused >= 3) { if (e.readers.values.any { it[0] >= from } && e.focus < 0 && e.have.contiguousEnd(at) == at) e.focus = at; break }
                            Thread.sleep(if (refused == 1) 150L else 600L)
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally { e.indexFrom = -1L }
        }, "media-ix-" + e.id.take(6))
        t.isDaemon = true; t.start()
    }
    private const val INDEX_PIECE = 4L * 1024 * 1024

    /** A list of links is about to be shown: the proxy list is downloaded now, so that nothing waits for it when one is played. */
    fun readyProxies() {
        if (prefs.enabled && prefs.freeProxies && FreeProxies.isDue()) scope.launch(Dispatchers.IO) { runCatching { FreeProxies.refreshIfDue(); FreeProxies.sweep() } }
    }

    private fun runWorker(e: FileEntry) {
        var raf: ChunkStore.Rw? = null
        var asked = false
        try {
            val client = clientFor(e.id, e.src).let { c ->
                // The first answer of a source that resolves the file first (a Telegram-backed server) can take longer than 45 s on a cold file
                if (e.ready) c else c.newBuilder().readTimeout(FIRST_ANSWER_S, TimeUnit.SECONDS).build()
            }
            raf = e.store.rw(true)
            var warmDone = false
            var cursor = 0L
            var sinceSave = 0L
            var probed = false
            // drops of the host's connection in a row without a byte in between (see the catch below)
            var drops = 0
            // "busy" answers (429 / 503) in a row: waited out instead of ending the download (see the catch below)
            var busyTries = 0
            // "refused" answers (403...) in a row
            var refusals = 0
            // tries of the very first request
            var firstTries = 0
            var dropBytes = 0L
            // the connection was let go during a pause: wait (without one) until the window has room again
            var released = false
            while (!e.stop) {
                if (released) {
                    val ahead = aheadFor(e)
                    val gap = e.have.firstGapFrom(maxOf(cursor, e.floor))
                    if (e.focus < 0 && ahead > 0 && e.total > 0 && gap < e.total && beyondWindow(e, gap, ahead) > -RESUME_ROOM) {
                        if (isUnwatched(e)) { e.stop = true; break }
                        Thread.sleep(400)
                        continue
                    }
                    released = false
                }
                val want = e.focus
                if (want >= 0) e.focus = -1
                // A seek back into a part that was already deleted: it is fetched again
                if (want >= 0 && want < e.floor) e.floor = (want / ChunkStore.CHUNK) * ChunkStore.CHUNK
                var pos = if (want >= 0) want else cursor
                if (e.total >= 0) {
                    pos = e.have.firstGapFrom(pos)
                    // With enough fast proxies at work this is the slowest connection of all: it begins where the player jumped to,
                    // and after that it works further ahead, where it holds nobody up (a part nobody is on still calls it, see [focus])
                    // (also when the place it was sent to is taken already: not to the next one, which is needed just as soon)
                    if (e.ranges && (want < 0 || isClaimed(e, pos)) && (e.crew?.fast?.get() ?: 0) >= LanePlan.FAST_CREW) {
                        val ahead = maxOf(pos, minOf(e.total, maxOf(playPos(e), e.floor) + LanePlan.guard(e.outRate)))
                        val gap = e.have.firstGapFrom(ahead)
                        if (gap < e.total && beyondWindow(e, gap, aheadFor(e).takeIf { it > 0 } ?: e.total) < 0) pos = gap
                    }
                    // not where an extra connection is already busy
                    if (e.ranges) {
                        var g = 0
                        while (pos < e.total && g++ < 64) {
                            val c = synchronized(e.claims) { e.claims.floorEntry(pos)?.takeIf { it.value > pos } } ?: break
                            pos = e.have.firstGapFrom(c.value)
                        }
                    }
                    if (pos >= e.total) pos = e.have.firstGapFrom(e.floor)
                    if (pos >= e.total) break // everything that is still needed is on disk
                }
                val heavyEnd = if (e.ready && e.ranges && e.total > 0 && isHeavy(e)) minOf(e.total, pos + HEAVY_REQUEST) - 1 else -1L
                val range = if (!e.ready || e.ranges) (when {
                    heavyEnd >= pos -> "bytes=$pos-$heavyEnd"
                    // up to where the next connection's part begins: an answer that is read to its end is over for the host, too
                    e.ready && e.ranges && e.total > 0 && strict(e.url) -> "bytes=$pos-${strictEnd(e, pos) - 1}"
                    e.closedTotal > 0 -> "bytes=$pos-${e.closedTotal - 1}"
                    else -> "bytes=$pos-"
                }) else null
                if (e.ready && !e.ranges && pos != 0L) { pos = 0L } // origin cannot seek: only a straight download works
                val t0 = System.currentTimeMillis()
                val wroteBefore = e.dlBytes.get()
                // from here on this is its place, not where it wrote last
                e.writePos = pos; e.writeAt = t0
                val question = client.newCall(requestFor(e.src, e.url, range))
                try {
                if (e.ready) e.asking = question
                e.open.incrementAndGet(); asked = true
                question.execute().use { r ->
                    e.asking = null
                    noteTtfb(e.url, System.currentTimeMillis() - t0)
                    if (r.isSuccessful) e.noteAnswer(System.currentTimeMillis() - t0)
                    if (r.code != 200 && r.code != 206) { noteRefused(e.url, r.code, 1 + e.boosters.get(), e.open.get() - 1); throw IOException("HTTP ${r.code} from the source") }
                    notThisFile(e, r)?.let { throw IOException("the source sent $it") }
                    // The whole file from its start, though a later part was asked for: from now on the range names its end, which many
                    // of these hosts do honour. (It was read from the start instead, while the player waited for the later part.)
                    if (e.ready && e.ranges && r.code == 200 && pos > 0 && e.closedTotal <= 0 && e.total > 0) { e.closedTotal = e.total; cursor = pos; return@use }
                    if (!e.ready) {
                        // A 200 to a range request: the origin may still seek (it only answered "bytes=0-" with the whole
                        // file), or another address of the same file may. Only when neither does is it downloaded in order.
                        var probeTotal = -1L
                        var seeks = r.code == 206
                        if (r.code == 200 && !probed) {
                            probed = true
                            val hit = probeRanges(e, client, r.request.url.toString(), r.body?.contentLength() ?: -1L)
                            if (hit != null && hit.total > 0) e.closedTotal = hit.total
                            if (hit != null && hit.url != e.url) {
                                ServerState.info("[MediaServer] ${hostOf(e.url)} cannot seek - using ${hostOf(hit.url)} instead")
                                e.url = hit.url
                                return@use // start again on the address that can seek
                            }
                            if (hit != null) { seeks = true; probeTotal = hit.total }
                        }
                        if (seeks) {
                            e.ranges = true
                            e.total = (if (r.code == 206) parseTotal(r.header("Content-Range")) else null)
                                ?: probeTotal.takeIf { it > 0 }
                                ?: r.body?.contentLength()
                                ?: -1L
                        } else {
                            e.ranges = false
                            e.total = r.body?.contentLength() ?: -1L
                            ServerState.warn("[MediaServer] NOT SEEKABLE: ${e.url} ignores range requests (also tried its redirect target and mid-file ranges), so the file is downloaded in order and jumping ahead waits for the download")
                        }
                        r.header("Content-Type")?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let { e.mime = it }
                        // The link is really an HLS playlist: hand over to the playlist route
                        if (e.mime.contains("mpegurl", true)) {
                            e.isPlaylist = true
                            e.ready = true
                            e.stop = true
                            return@use
                        }
                        // Bigger than the whole cache, or no room even after deleting old entries: relay live instead
                        // A source that can seek is only kept as a moving window, so its size does not have to fit; one that
                        // cannot seek is downloaded completely and must fit
                        val tooBig = !e.ranges && (e.total > capBytes() || (e.total > 0 && !makeRoom(e.total, e.id)))
                        if (e.total <= 0 || tooBig) {
                            // Unknown length (live / chunked) or bigger than the whole cache: relay it live instead
                            e.passthrough = true
                            e.ready = true
                            e.stop = true
                            return@use
                        }
                        e.readyAt = System.currentTimeMillis()
                        e.ready = true
                        ServerState.info("[MediaServer] ${hostOf(e.url)} answered HTTP ${r.code} after ${(System.currentTimeMillis() - t0) / 1000.0} s: " +
                            "${e.total / 1_048_576} MB, ${if (e.ranges) "seekable" else "not seekable"}${if (isHeavy(e)) ", heavy source" else ""}")
                    }
                    val body = r.body ?: throw IOException("empty response")
                    val startAt = if (r.code == 206) (parseStart(r.header("Content-Range")) ?: pos) else 0L
                    val input = body.byteStream()
                    val buf = ByteArray(128 * 1024)
                    var off = startAt
                    val answeredAt = System.currentTimeMillis()
                    val pace = Pace(e)
                    var measured = false
                    var fullSince = 0L
                    while (!e.stop) {
                        val f = e.focus
                        if (f >= 0 && e.ranges) {
                            if (f != off && e.have.contiguousEnd(f) == f) break // a seek: reconnect there
                            e.focus = -1 // it is there already, or the part has come in meanwhile: done (a leftover would block the next wish)
                        }
                        // A heavy source's request ends by itself after HEAVY_REQUEST (the first one is open-ended: it is cut here)
                        if (e.ranges && off - startAt >= HEAVY_REQUEST && isHeavy(e)) break
                        // Do not run far past what is being watched
                        val ahead = aheadFor(e)
                        // An origin that cannot seek is downloaded completely, at full speed: stopping would mean starting over
                        if (ahead > 0 && e.ranges && beyondWindow(e, off, ahead) > 0) {
                            // The window is full. With a player reading, keep the connection and wait for room (a player whose own
                            // buffer is full stops reading for a while but still has its connection open: that is not idle).
                            // With nobody reading, stop the download instead of holding a socket to the host open for up to
                            // [IDLE_STOP_MS]: checkPlayback (every 2 s) starts it again the moment the window needs more.
                            // (stop = true is what ends this worker; without it the outer loop would open a new request at once,
                            // hit the same full window and open another, over and over.)
                            if (isUnwatched(e)) { e.stop = true; break }
                            // Full for a while = the player is paused (or its own buffer is full). The connection to the host is let
                            // go: a host closes a connection that sends nothing for a minute or two, and the dead socket used to be
                            // found only when the player carried on - the download failed right where the buffered part ended, and
                            // the video stopped there. It is opened again (from the first missing byte) once the window has room.
                            if (fullSince == 0L) fullSince = System.currentTimeMillis()
                            else if (System.currentTimeMillis() - fullSince > RELEASE_AFTER_MS) { released = true; break }
                            e.writeAt = System.currentTimeMillis() // still its place: it goes on here as soon as there is room
                            Thread.sleep(400)
                            continue
                        }
                        fullSince = 0L
                        // the index at the end is being fetched beside this one: the host's speed goes there for a moment (this
                        // connection stays open - closing it and asking again is what such hosts refuse)
                        while (!e.stop && e.focus < 0 && indexWanted(e, main = true)) { e.writeAt = System.currentTimeMillis(); Thread.sleep(30) }
                        val readAt = System.nanoTime()
                        val n = input.read(buf)
                        if (n < 0) break
                        val tired = pace.tired(n, System.nanoTime() - readAt)
                        raf.write(off, buf, n)
                        e.have.add(off, off + n)
                        e.dlBytes.addAndGet(n.toLong())
                        off += n
                        // (called elsewhere meanwhile: its place is there already, see serveFile)
                        if (e.focus < 0) e.writePos = off
                        e.writeAt = System.currentTimeMillis()
                        if (!measured && (off - startAt >= 384 * 1024 || e.writeAt - answeredAt > 1_500L)) { measured = true; e.noteDirect(off - startAt, e.writeAt - answeredAt) }
                        sinceSave += n
                        if (sinceSave > 32L * 1024 * 1024) {
                            sinceSave = 0; trimBehind(e); saveMeta(e)
                            // Hard limit: never let the folder pass the cap
                            if (!makeRoom(0, e.id)) throw IOException("the media cache is full (limit ${prefs.maxCacheMb} MB)")
                        }
                        // The header says where the index is: fetched now, before the player asks for it (nearly all of them do, and
                        // begin only when they have it)
                        if (!e.indexLooked && !e.warmOnly && e.ranges && startAt == 0L && off >= 64 * 1024) {
                            e.indexLooked = true
                            runCatching {
                                val head = ByteArray(64 * 1024).also { b -> e.store.rw(false).use { it.read(0, b, b.size) } }
                                FileFacts.indexAt(head, e.total)?.takeIf { it > maxOf(FAR_JUMP, e.total - INDEX_SPAN) && e.have.contiguousEnd(it) == it }?.let { startIndex(e, it, early = true) }
                            }
                        }
                        if (tired && e.ranges) break // (goes on from here with a new connection)
                        if (e.have.contiguousEnd(off) > off) break // ran into data that is already on disk
                        if (e.ranges && isClaimed(e, off)) break // ran into a part an extra connection is fetching: go to the next free one
                        // Opened ahead of time and nobody is playing it: stop after the first piece (a seekable source reconnects when asked for)
                        if (e.warmOnly && e.ranges && e.readers.isEmpty() && off - startAt >= PREWARM_BYTES) { warmDone = true; break }
                    }
                    cursor = off
                }
                e.open.decrementAndGet(); asked = false
                } catch (t: IOException) {
                    e.asking = null
                    if (asked) { e.open.decrementAndGet(); asked = false }
                    // the player jumped elsewhere before the host had answered (see serveFile)
                    if (question.isCanceled() && !e.stop) { cursor = pos; continue }
                    // A busy host (429 Too Many Requests / 503) - also on the very first request, which used to end the download
                    // at once ("download failed: HTTP 429") so the video never started. It gets fewer connections (noteRefused) and
                    // a pause that grows (1.5, 3, 6, 10 s...), up to 6 times in a row, before it counts as failed.
                    val busy = t.message == "HTTP 429 from the source" || t.message == "HTTP 503 from the source"
                    if (busy && !e.stop && busyTries < 6) {
                        if (System.currentTimeMillis() - e.waitSeen < 500L) e.yield.set(1)
                        busyTries++
                        // (the first time only for a moment: with others of this file open it is most likely one of those that was in
                        // the way, and the surplus ones leave now)
                        val wait = if (busyTries == 1 && e.open.get() > 0) 400L else minOf(1_500L shl (busyTries - 1), 10_000L)
                        ServerState.info("[MediaServer] ${hostOf(e.url)} is busy (${t.message?.substringBefore(" from")}) - trying again in ${wait / 1000.0} s ($busyTries/6)")
                        Thread.sleep(wait)
                        if (e.ready) cursor = pos
                        continue
                    }
                    // Once playing, a dropped connection (the host or the network hiccupped, a link that answered 5xx once) is asked
                    // for again from the byte reached instead of ending the download - that used to stop the video wherever the
                    // player's buffer ran out. Gives up after [MAX_DROPS] drops in a row with nothing received in between.
                    // (the first request too, unless the host clearly says no: a server error or a lost connection is often gone a moment later)
                    if (!e.ready && !e.stop && firstTries < FIRST_TRIES_MS.size && t.message?.startsWith("HTTP 4") != true) {
                        val wait = FIRST_TRIES_MS[firstTries++]
                        ServerState.info("[MediaServer] ${hostOf(e.url)} did not open (${t.message}) - trying again in ${wait / 1000.0} s ($firstTries/${FIRST_TRIES_MS.size})")
                        Thread.sleep(wait)
                        continue
                    }
                    if (!e.ready || !e.ranges || e.total <= 0 || e.stop) throw t
                    // (counted from the last drop on: what the other connections brought in while this one waited counts too)
                    val got = e.dlBytes.get()
                    if (got > (if (drops > 0) dropBytes else wroteBefore)) drops = 0
                    dropBytes = got
                    drops++
                    // The host refuses the file (a link that ran out during a pause: 403 / 404 / 410) or keeps dropping it: another
                    // link of the same title that carries the very same file takes over from the byte reached (failover), or the
                    // extension is asked for a fresh link of it. Only when neither works does the download give up.
                    // One refusal does not mean the link is dead: many hosts answer 403 to one connection too many while the others go
                    // on. Each of those used to set off the whole failover - ten links checked, the title searched again - while this
                    // connection, the main one, stood still. Now it has to be refused three times in a row with nothing coming in
                    // over the others either ([drops] starts again when something does).
                    val refused = t.message?.startsWith("HTTP 4") == true && !busy
                    val gone = t.message == "HTTP 404 from the source" || t.message == "HTTP 410 from the source"
                    if (refused) { refusals++; if (System.currentTimeMillis() - e.waitSeen < 500L) e.yield.set(1) }
                    if ((refused && (gone || drops >= 3)) || drops > MAX_DROPS) {
                        if (switchSource(e, t.message ?: "connection lost")) { drops = 0; cursor = pos; continue }
                        if (drops > MAX_DROPS) throw t
                    }
                    // from where this request started: the parts it did write are skipped (the next request starts at the first gap)
                    cursor = pos
                    if (refused) {
                        // (an extra one has just been asked to make room)
                        val wait = if (refusals == 1 && e.boosters.get() > 0) 250L else minOf(1_000L * refusals, 5_000L)
                        if (refusals == 1) ServerState.info("[MediaServer] ${hostOf(e.url)} refused a connection (${t.message?.substringBefore(" from")}) - asking again in a moment, the others carry on")
                        Thread.sleep(wait)
                    } else {
                        ServerState.info("[MediaServer] ${hostOf(e.url)}: connection lost (${t.message}) - asking again (try $drops)")
                        Thread.sleep(minOf(500L * drops, 4_000L))
                    }
                    continue
                }
                if (e.dlBytes.get() > wroteBefore) { drops = 0; busyTries = 0; refusals = 0 }
                if (warmDone && e.warmOnly) {
                    // (beside this download, which ends here: a player that comes now must not wait for it)
                    Thread({ runCatching { fetchIndex(e) } }, "media-ix-" + e.id.take(6)).apply { isDaemon = true; start() }
                    break
                }
                if (e.passthrough) break
                if (!e.stop && e.total >= 0 && !e.ranges && e.have.firstGapFrom(0) < e.total) {
                    throw IOException("the source closed the connection early")
                }
            }
            saveMeta(e)
            if (e.complete) scope.launch { runCatching { trim() } }
        } catch (t: Throwable) {
            e.errorAt = System.currentTimeMillis()
            e.error = t.message ?: t.javaClass.simpleName
            e.ready = true
            ServerState.warn("[MediaServer] download failed: ${e.error}")
            saveMeta(e)
        } finally {
            if (asked) e.open.decrementAndGet()
            runCatching { raf?.close() }
            e.worker = null
        }
    }

    private val CT_BY_EXT = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "avi" to "video/x-msvideo", "mov" to "video/quicktime", "ts" to "video/mp2t",
    )

    private fun contentTypeOf(mime: String, name: String): ContentType {
        val m = if (mime.startsWith("video/") || mime.startsWith("audio/")) mime
        else CT_BY_EXT[name.substringAfterLast('.', "").lowercase()] ?: "video/mp4"
        return runCatching { ContentType.parse(m) }.getOrDefault(ContentType.Video.MP4)
    }

    /** "bytes=a-b" / "a-" / "-n" -> inclusive (start, end); null = no/unsatisfiable range header. */
    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        val spec = header?.trim()?.removePrefix("bytes=")?.substringBefore(',')?.trim() ?: return null
        val a = spec.substringBefore('-').trim()
        val b = spec.substringAfter('-', "").trim()
        val start: Long
        val end: Long
        if (a.isEmpty()) {
            val n = b.toLongOrNull() ?: return null
            start = (total - n).coerceAtLeast(0); end = total - 1
        } else {
            start = a.toLongOrNull() ?: return null
            end = b.toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
        }
        return if (start in 0 until total && end >= start) start to end else null
    }

    suspend fun serveFile(call: ApplicationCall, id: String, name: String) {
        val e = fileEntry(id) ?: return call.respondText("Not found", status = HttpStatusCode.NotFound)
        Relay.logPlay(id, e.src.url, "media server")
        e.lastAccess = System.currentTimeMillis()
        monitorWake.trySend(Unit)
        served.incrementAndGet()
        ensureWorker(e)
        withTimeoutOrNull((FIRST_ANSWER_S + 10) * 1_000) { while (!e.ready) delay(10) }
        if (!e.ready) return call.respondText("The source did not answer in time", status = HttpStatusCode.GatewayTimeout)
        if (e.isPlaylist) return call.respondRedirect("../pl/${token(id, e.url)}.m3u8")
        if (e.passthrough) return passthrough(call, e)
        if (e.total <= 0) {
            return call.respondText("Source error: ${e.error ?: "unknown"}", status = HttpStatusCode.BadGateway)
        }
        val total = e.total
        val rangeHeader = call.request.header("Range")
        val range = parseRange(rangeHeader, total)
        if (rangeHeader != null && range == null) {
            call.response.header("Content-Range", "bytes */$total")
            return call.respondText("", status = HttpStatusCode.RequestedRangeNotSatisfiable)
        }
        val start = range?.first ?: 0L
        val end = range?.second ?: (total - 1)
        val len = end - start + 1
        val httpStatus = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK
        val ct = contentTypeOf(e.mime, name)
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (range != null) call.response.header("Content-Range", "bytes $start-$end/$total")

        if (call.request.httpMethod == HttpMethod.Head) {
            call.respond(object : OutgoingContent.NoContent() {
                override val contentLength: Long = len
                override val contentType: ContentType = ct
                override val status: HttpStatusCode = httpStatus
            })
            return
        }

        // a second connection further on (a probe of the end of the file) must not pull the download away from the playing part
        val t0 = System.currentTimeMillis()
        val player = (call.request.header("CF-Connecting-IP") ?: call.request.local.remoteAddress) + "|" + call.request.header("User-Agent")
        val playingBefore = liveReaders(e).any { t0 - it[1] < 20_000L && it[0] < start }
        val me = readerSeq.incrementAndGet()
        if (e.ranges && e.have.contiguousEnd(start) == start) freeSpot(e, start)
        // The index at the end, while the main download is at work elsewhere: a connection of its own gets it
        val index = e.ranges && e.total > 0 && start >= e.total - INDEX_SPAN && start > INDEX_SPAN && e.worker != null && e.have.contiguousEnd(start) == start &&
            kotlin.math.abs(e.writePos - start) > FAR_JUMP && e.lastPlayed.played < e.total - 2 * INDEX_SPAN
        if (index) startIndex(e, start)
        if (e.ranges && !index && !playingBefore && e.have.contiguousEnd(start) == start) { e.focus = start; e.callBy = me; e.callAt = t0 }
        // (not over and over: two players in different places of one file would take turns stopping each other's download)
        if (e.ranges && e.have.contiguousEnd(start) == start && kotlin.math.abs(start - playPos(e)) > FAR_JUMP &&
            (e.jumpBy == player || t0 - e.jumpAt > 10_000L)) {
            e.jumpTo = start; e.jumpAt = t0; e.jumpBy = player
            // This player's connections elsewhere are looked after later: it mostly has closed them already
            for ((k, r) in e.readers) if (e.readerOf[k] == player && kotlin.math.abs(r[0] - start) > FAR_JUMP) r[3] = 1L
            // The main download goes there at once. A question to the host about another place that it has not answered yet is
            // dropped: waiting for that answer cost as much as the next one
            if (!index && kotlin.math.abs(e.writePos - start) > FAR_JUMP) {
                e.focus = start; e.callBy = me; e.callAt = t0; runCatching { e.asking?.cancel() }
                // (its place already: the others would take the first part before it gets there, and send it on to the next free one)
                if (e.worker != null) { e.writePos = start; e.writeAt = t0 }
            }
        }
        // the proxies are called in with the request, not at the next look at the playback
        if (prefs.freeProxies && e.ranges && e.crew == null) scope.launch(Dispatchers.IO) {
            runCatching {
                val ahead = aheadFor(e).takeIf { it > 0 } ?: total
                considerProxies(e, e.have.contiguousEnd(start) - start, minOf(total, start + ahead) - start, System.currentTimeMillis())
            }
        }
        call.respondBytesWriter(ct, httpStatus, len) {
            val reader = e.store.rw(false)
            val slot = PlayHead.reader(start, System.currentTimeMillis(), e.outBytes.get())
            e.readerOf[me] = player
            e.readers[me] = slot
            var pos = start
            try {
                val buf = ByteArray(512 * 1024)
                var lastProgress = System.currentTimeMillis()
                var lastEnsure = 0L
                var failures = 0
                var sentAside = 0
                var lastPlenty = System.currentTimeMillis()
                while (pos <= end) {
                    e.lastAccess = System.currentTimeMillis()
                    e.lastRead = pos
                    slot[0] = pos; slot[1] = e.lastAccess; slot[2] = e.outBytes.get()
                    val avail = e.have.contiguousEnd(pos)
                    if (avail <= pos) {
                        // The player has closed this connection (noticed when the last part was sent): nobody waits here
                        if (isClosedForWrite) throw IOException("the player has gone")
                        // Not on disk yet: make sure the downloader is heading here, then wait
                        // (also when the main download is alive: the extra connections may have left while the window was full)
                        if (e.worker == null || System.currentTimeMillis() - lastEnsure > 1_000L) { lastEnsure = System.currentTimeMillis(); ensureWorker(e) }
                        // nobody is fetching this spot (the main download is elsewhere and no extra connection has it): send the main one here
                        val waited = System.currentTimeMillis() - lastProgress
                        // (one that was set aside, see [PlayHead], calls nobody while there is another one)
                        val aside = slot[3] != 0L && e.readers.values.any { it[3] == 0L }
                        // (a trickle does not count as being served: what matters is how long there has been next to nothing in stock)
                        if (!aside) { e.waitPos = pos; e.waitedMs = System.currentTimeMillis() - lastPlenty; e.waitSeen = System.currentTimeMillis() }
                        // The main connection is on it, or will be in a moment. One that is a little further on is not: it does not
                        // come back by itself.
                        if (e.ranges && !aside && waited > 700L) freeSpot(e, pos)
                        val main = mainSpot(e)
                        val near = main in (pos - 2L * 1024 * 1024)..pos
                        // The extra connections are quicker than moving the main one when this is the reader furthest back (they
                        // look after that one first) or the main one just went past: they get a second to pick it up.
                        val now = System.currentTimeMillis()
                        val theirs = e.boosters.get() > 0 && (main in pos..(pos + 8L * 1024 * 1024) ||
                            liveReaders(e).let { l -> l.size > 1 && l.none { now - it[1] < 20_000L && it[0] < pos } })
                        if (e.ranges && !aside && !near && e.focus < 0 && (!theirs || waited > 1_000L) && !isClaimed(e, pos) && mayCall(e, me, now)) {
                            e.focus = pos; e.callBy = me; e.callAt = now
                        }
                        if (!aside && waited > 8_000L && now - e.lastWaitLog > 15_000L) {
                            e.lastWaitLog = now
                            val claim = synchronized(e.claims) { e.claims.floorEntry(pos)?.takeIf { it.value > pos } }
                            ServerState.warn("[MediaServer] ${hostOf(e.url)}: the player has been waiting ${waited / 1000} s at ${pos / 1_048_576} MB " +
                                "(${if (claim != null) "an extra connection is on it" else if (near) "the main connection is on it" else "nobody is on it"}, main at ${e.writePos / 1_048_576} MB, " +
                                "${e.boosters.get()} extra, ${e.crew?.lanes?.get() ?: 0} through proxies, ${e.readers.size} reader(s))")
                        }
                        // A failed download is started again (ensureWorker, above); only one that keeps failing ends the answer.
                        // It used to end at the first failure, which after a pause - the host had dropped the idle connection -
                        // left the player stuck where its buffer ended.
                        if (e.error != null && e.worker == null) {
                            if (++failures >= 3) throw IOException(e.error)
                            lastEnsure = System.currentTimeMillis(); ensureWorker(e)
                        }
                        if (System.currentTimeMillis() - lastProgress > 90_000) throw IOException("download stalled")
                        // Short poll: the download writes in 128 KB steps, and 15 ms of sleep per step capped what one response could
                        // hand a player at about 8 MB/s however fast the host and the disk were - a ceiling a direct link never has.
                        // ...but only while data is flowing: when nothing has arrived for a moment (the host is slow, the player is
                        // buffering) checking 330 times a second per connection just burns CPU and battery
                        delay(if (System.currentTimeMillis() - lastProgress > 300L) 25 else 3)
                        continue
                    }
                    if (avail - pos >= NEAR_SEG) lastPlenty = System.currentTimeMillis()
                    val n = minOf(avail - pos, end - pos + 1, buf.size.toLong()).toInt()
                    reader.read(pos, buf, n)
                    writeFully(buf, 0, n)
                    // On its way now: without this the server collects about 1 MB before it sends anything. Nobody notices with a
                    // fast host; with a slow one the player got its first byte many seconds after it was here, on every start and seek
                    flush()
                    // (set aside after a jump, but it does go on: a closed connection takes one more part at most)
                    if (slot[3] != 0L && ++sentAside >= 4) { slot[3] = 0L; sentAside = 0 }
                    e.outBytes.addAndGet(n.toLong())
                    pos += n
                    lastProgress = System.currentTimeMillis()
                }
            } catch (t: Throwable) {
                // Player closed the connection (seek / stop) or the source failed: end this response
                if (t is kotlinx.coroutines.CancellationException) throw t
            } finally {
                e.lastPlayed.ended(start, pos)
                e.readers.remove(me); e.readerOf.remove(me)
                runCatching { reader.close() }
            }
        }
    }

    /**
     * Whether this connection of the player may send the main download to its place now. After a skip the connection from before
     * is often still open here (it is noticed only when something is sent to it) and waits as well: the two called the main
     * download back and forth, it dropped each answer of the host for the other one's question, and neither got a byte - on a host
     * that takes only two connections the video stood still for many seconds. The newer one is served first, then they take turns
     * long enough for something to arrive.
     */
    private fun mayCall(e: FileEntry, me: Long, now: Long): Boolean {
        val by = e.callBy
        if (me >= by || now - e.callAt > 1_000L + 2 * e.answerMs) return true
        val at = e.readers[by]?.get(0) ?: return true
        return e.have.contiguousEnd(at) > at
    }

    /** Streams the source straight through (no cache): unknown length or bigger than the cache limit. */
    private suspend fun passthrough(call: ApplicationCall, e: FileEntry) {
        val rangeHeader = call.request.header("Range")
        val resp = try {
            clientFor(e.id, e.src).newCall(requestFor(e.src, e.url, rangeHeader)).answer()
        } catch (t: Exception) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            return call.respondText("Upstream unavailable", status = HttpStatusCode.BadGateway)
        }
        resp.use { r ->
            r.header("Content-Range")?.let { call.response.header("Content-Range", it) }
            r.header("Accept-Ranges")?.let { call.response.header("Accept-Ranges", it) }
            val body = r.body ?: return call.respondText("", status = HttpStatusCode.fromValue(r.code))
            val ct = runCatching { ContentType.parse(r.header("Content-Type") ?: "video/mp4") }.getOrDefault(ContentType.Video.MP4)
            // (with its length: without it the player cannot tell how long the file is, or skip in it)
            call.respondOutputStream(ct, HttpStatusCode.fromValue(r.code), body.contentLength().takeIf { it >= 0 }) { body.byteStream().use { it.sendTo(this) } }
        }
    }

    // ── HLS: playlists and segments ───────────────────────────────────────────

    private class CachedPlaylist(val at: Long, val text: String)
    private val playlistCache = ConcurrentHashMap<String, CachedPlaylist>()
    /** playlist key -> its segment urls, in order (for read-ahead) */
    private val playlistSegs = ConcurrentHashMap<String, List<String>>()
    /** What a playlist looks like apart from its links: how long each piece is, its key, and whether it is complete. */
    private class Shape(val times: List<Float>, val key: String?, val complete: Boolean)
    private val shapes = ConcurrentHashMap<String, Shape>()
    internal fun timesOf(text: String): List<Float> = text.lineSequence().filter { it.startsWith("#EXTINF:") }
        .map { it.substring(8).substringBefore(',').trim().toFloatOrNull() ?: 0f }.toList()
    private fun shapeOf(playlistUrl: String, text: String): Shape = Shape(
        timesOf(text),
        text.lineSequence().firstOrNull { it.startsWith("#EXT-X-KEY") && !it.contains("METHOD=NONE") }?.let { l ->
            URI_ATTR.find(l)?.let { resolve(playlistUrl, it.groupValues[1]) } ?: l },
        text.contains("#EXT-X-ENDLIST"))
    /** "id|segment url" -> (playlist key, index) */
    private val segPos = ConcurrentHashMap<String, Pair<String, Int>>()
    private val segLocks = ConcurrentHashMap<String, Any>()
    /**
     * playlist key -> (source id, index of the segment the player asked for last, when). Per playlist, not per link: a link with
     * separate audio and video playlists plays both at once, and each needs its own read-ahead.
     */
    private val hlsPlay = ConcurrentHashMap<String, Triple<String, Int, Long>>()
    private val segWrites = AtomicLong(0)

    private fun segFile(id: String, url: String): File =
        File(File(root!!, "$id/hls").also { it.mkdirs() }, sha256(url).take(32))

    /** Downloads one playlist / segment, trying up to three times (hosts that hiccup must not stall the player). */
    private fun fetchRemote(id: String, src: MediaSource, url: String, stallS: Int = 0, attempts: Int = 3, finalUrl: Array<String?>? = null, maxBytes: Long = MAX_SEGMENT_BYTES, progress: AtomicLong? = null): Pair<ByteArray, String?> {
        // stallS > 0: a connection that sends nothing for that long is dropped and retried on a new one (video segments)
        val client = clientFor(id, src).let { if (stallS > 0) it.newBuilder().readTimeout(stallS.toLong(), TimeUnit.SECONDS).build() else it }
        var last: Exception? = null
        for (attempt in 1..attempts) {
            var pause = 250L * attempt
            try {
                client.newCall(requestFor(src, url)).execute().use { r ->
                    if (!r.isSuccessful) {
                        // "too many requests": asked again a quarter of a second later it only counted the next one
                        if (r.code == 429) pause = maxOf(1_500L * attempt, (r.header("Retry-After")?.trim()?.toLongOrNull() ?: 0L).coerceAtMost(10L) * 1000)
                        if (r.code in 400..499 && r.code != 408 && r.code != 429) throw IOException("HTTP ${r.code}" + if (r.code == 403 || r.code == 401) refusalNote(r.request, r) else "")
                        throw IllegalStateException("HTTP ${r.code}")
                    }
                    // where the answer really came from (after redirects): relative links inside a playlist start there
                    finalUrl?.set(0, r.request.url.toString())
                    progress?.set(0)
                    val got = r.body?.let { readCapped(it, maxBytes, progress) } ?: ByteArray(0)
                    // "200 OK" with a web page ("too many requests") or with nothing in it: such a segment was stored and played (a
                    // hole in the video that stayed there), now the host is asked again
                    if (isWebPage(got)) throw IllegalStateException("the host sent a web page instead")
                    if (got.isEmpty() && attempt < attempts) throw IllegalStateException("an empty answer")
                    return got to r.header("Content-Type")?.substringBefore(';')?.trim()
                }
            } catch (e: IOException) {
                if (e.message?.startsWith("HTTP 4") == true || e.message?.startsWith("too big") == true) throw e
                last = e
            } catch (e: IllegalStateException) {
                last = IOException(e.message)
            }
            if (attempt < attempts) Thread.sleep(pause)
        }
        throw last ?: IOException("download failed")
    }

    /**
     * A whole answer in memory, but never more than [max] bytes of it. A link labelled HLS that is really a video file (or a
     * "segment" that is the whole film) used to be read into memory completely - gigabytes - and the app died out of memory.
     */
    internal fun readCapped(body: okhttp3.ResponseBody, max: Long, progress: AtomicLong? = null): ByteArray {
        val len = body.contentLength()
        if (len > max) throw IOException("too big (${len / 1_048_576} MB)")
        val source = body.source()
        if (progress != null) while (source.buffer.size <= max && source.request(source.buffer.size + 1)) progress.set(source.buffer.size)
        source.request(max + 1)
        if (source.buffer.size > max) throw IOException("too big (over ${max / 1_048_576} MB)")
        return source.readByteArray()
    }
    /** A playlist is text: a few MB at the very most. */
    internal const val MAX_PLAYLIST_BYTES = 16L * 1024 * 1024
    private const val MAX_SEGMENT_BYTES = 128L * 1024 * 1024

    /** One byte range of a file (a segment of a playlist that cuts one big file into #EXT-X-BYTERANGE pieces). */
    private fun fetchRange(id: String, src: MediaSource, url: String, range: String, crFile: File): Pair<ByteArray, String?> {
        val client = clientFor(id, src).newBuilder().readTimeout(SEG_STALL_S.toLong(), TimeUnit.SECONDS).build()
        var last: IOException? = null
        for (attempt in 1..3) {
            var fatal = false
            try {
                client.newCall(requestFor(src, url, range)).execute().use { r ->
                    if (r.code != 206) {
                        // 200 = the host ignores ranges and would send the whole file: never read that into memory
                        fatal = r.code == 200 || (r.code in 400..499 && r.code != 408 && r.code != 429)
                        throw IOException(if (r.code == 200) "range ignored" else "HTTP ${r.code}")
                    }
                    if ((r.body?.contentLength() ?: -1L) > MAX_RANGE_BYTES) { fatal = true; throw IOException("range too big") }
                    // (capped also when the host does not say how long the answer is)
                    val bytes = r.body?.let { b -> runCatching { readCapped(b, MAX_RANGE_BYTES) }.getOrElse { fatal = true; throw it } } ?: ByteArray(0)
                    r.header("Content-Range")?.let { cr -> runCatching { crFile.writeText(cr) } }
                    return bytes to r.header("Content-Type")?.substringBefore(';')?.trim()
                }
            } catch (e: IOException) {
                if (fatal) throw e
                last = e
            }
            if (attempt < 3) Thread.sleep(250L * attempt)
        }
        throw last ?: IOException("download failed")
    }

    /** A byte-range piece bigger than this is passed through instead of being kept in memory and on disk. */
    private const val MAX_RANGE_BYTES = 64L * 1024 * 1024
    /** Separates a segment's url from its byte range in a segment reference ("url" or "url<SEP>bytes=a-b"). */
    private const val SEP = '\u0000'
    private val RANGE_EXACT = Regex("bytes=\\d+-\\d+")
    /** "id|url" of files that playlists cut into byte ranges */
    private val rangedUrls = ConcurrentHashMap.newKeySet<String>()
    /** "id|segment reference" -> the reference that replaced it when its signed link expired and the playlist was loaded again */
    private val segSwap = ConcurrentHashMap<String, String>()
    private val refreshedAt = ConcurrentHashMap<String, Long>()

    private val URI_ATTR = Regex("URI=\"([^\"]*)\"")

    private fun isPlaylistUrl(u: String) = u.substringBefore('?').endsWith(".m3u8", true)
    internal fun isPlaylistName(u: String) = isPlaylistUrl(u)

    /**
     * A link inside a playlist, made absolute. java.net.URI alone refused signed links with characters like | { } ^ or a space
     * in them (the relative link was then left as it was and the player asked this bridge for it: 404), and it resolved "?token=…"
     * and hosts without a path wrongly. OkHttp's resolver (the one the download uses anyway) takes all of those.
     */
    internal fun resolve(base: String, ref: String): String {
        val r = ref.trim()
        if (r.startsWith("http://", true) || r.startsWith("https://", true)) return r
        runCatching { base.toHttpUrlOrNull()?.resolve(r)?.toString() }.getOrNull()?.let { return it }
        return runCatching { java.net.URI(base).resolve(r).toString() }.getOrDefault(r)
    }

    private fun relTarget(id: String, url: String, playlist: Boolean): String =
        if (playlist) "../pl/${token(id, url)}.m3u8" else "../seg/${token(id, url)}"

    private val ATTRS = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

    /**
     * A master playlist cut down to its highest rendition (tallest, then highest bitrate); audio / subtitle groups stay.
     * The same picture is often listed once per audio group (AAC stereo, Dolby 5.1…): one entry per group is kept, so the player
     * can still take the audio its device can decode - keeping a single entry could leave only a group it cannot play.
     */
    internal fun keepBestVariant(text: String, pinHeight: Int? = null): String {
        if (!text.contains("#EXT-X-STREAM-INF")) return text
        val lines = text.lines()
        class V(val infoIdx: Int, val urlIdx: Int, val w: Int, val height: Int, val bw: Long, val audio: String?, val ease: Int) { var tier = 0 }
        val vs = ArrayList<V>()
        var i = 0
        while (i < lines.size) {
            val l = lines[i].trim()
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                val a = ATTRS.findAll(l.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }
                val res = a["RESOLUTION"]?.lowercase()?.split('x')
                val w = res?.getOrNull(0)?.toIntOrNull() ?: 0
                val h = res?.getOrNull(1)?.toIntOrNull() ?: 0
                val bw = a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: a["BANDWIDTH"]?.toLongOrNull() ?: 0L
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith("#"))) j++
                if (j < lines.size) vs += V(i, j, w, h, bw, a["AUDIO"], QualityProbe.easeOf(a["CODECS"]))
                i = j
            }
            i++
        }
        if (vs.size < 2) return text
        // the same tiers the quality probe gave the renditions (a "720p" entry of "List every quality separately")
        val noRes = vs.all { it.height == 0 }
        vs.forEach { it.tier = if (noRes) QualityProbe.tierFromBandwidth(it.bw) else if (it.height > 0) QualityProbe.tierOf(it.w, it.height) else 0 }
        val pool = pinHeight?.let { p -> vs.filter { it.tier == p }.ifEmpty { null } } ?: vs
        val top = pool.maxWithOrNull(compareBy<V>({ it.height }, { it.ease }, { it.bw })) ?: return text
        val drop = HashSet<Int>()
        val keep = ArrayList<V>()
        keep += top
        // the same picture with another sound track (another AUDIO group) stays, so every language can still be picked
        if (top.height > 0 || pinHeight != null) pool.filter { it.tier == top.tier && it.height == top.height && it.audio != top.audio }
            .groupBy { it.audio }.values.forEach { g -> g.maxWithOrNull(compareBy<V>({ it.ease }, { it.bw }))?.let { keep += it } }
        for (v in vs) if (keep.none { it === v }) { drop += v.infoIdx; for (k in v.infoIdx..v.urlIdx) drop += k }
        // (the #EXT-X-MEDIA audio / subtitle groups are never dropped: a rendition without its group plays without sound)
        return lines.filterIndexed { idx, _ -> idx !in drop }.joinToString("\n")
    }

    /** A rendition entry of "List every quality separately": the master's address plus this mark (see [withPin]). */
    private const val PIN_MARK = "#cnc-h="
    /** Registered with a link whose master playlist is served with one resolution only (never sent to the host: X-Cnc-). */
    internal const val PIN_HEADER = "X-Cnc-Pin-Height"

    /** The master playlist [url] played at [height] only: its audio / subtitle groups stay (a bare rendition has no sound). */
    internal fun withPin(url: String, height: Int): String = url.substringBefore(PIN_MARK) + PIN_MARK + height
    internal fun pinOf(url: String?): Int? = url?.takeIf { it.contains(PIN_MARK) }?.substringAfterLast(PIN_MARK)?.toIntOrNull()
    internal fun stripPin(url: String): String = url.substringBefore(PIN_MARK)

    /** A master playlist as it is handed out: one resolution for a pinned link, the best one with "Always play the highest". */
    internal fun shapeMaster(text: String, headers: Map<String, String>): String {
        val pin = headers[PIN_HEADER]?.toIntOrNull()
        return when {
            pin != null -> keepBestVariant(text, pin)
            StremioServer.streamPrefs.bestHls -> keepBestVariant(text)
            else -> text
        }
    }

    /**
     * Rewrites every URI of a playlist to this server (relative links, so any host/port works).
     * Audio / subtitle groups (#EXT-X-MEDIA) and I-frame lists are playlists whatever their name ends in; keys given as data: or
     * skd: stay as they are; a file cut into #EXT-X-BYTERANGE pieces is fetched piece by piece, never as a whole.
     */
    private fun rewritePlaylist(id: String, playlistUrl: String, text: String, playlistKey: String): String {
        val out = StringBuilder()
        val segments = ArrayList<String>()
        var nextIsVariant = false
        var pendingRange: String? = null
        val lastEnd = HashMap<String, Long>()
        fun rangeOf(spec: String, abs: String): String? {
            val n = spec.substringBefore('@').trim().toLongOrNull() ?: return null
            val o = spec.substringAfter('@', "").trim().toLongOrNull() ?: lastEnd[abs] ?: 0L
            lastEnd[abs] = o + n
            return "bytes=$o-${o + n - 1}"
        }
        fun markRanged(abs: String) { if (rangedUrls.size > 20_000) rangedUrls.clear(); rangedUrls.add("$id|$abs") }
        for (raw in text.lines()) {
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> out.append(line).append('\n')
                line.startsWith("#") -> {
                    if (line.startsWith("#EXT-X-STREAM-INF")) nextIsVariant = true
                    if (line.startsWith("#EXT-X-BYTERANGE:")) pendingRange = line.substringAfter(':').trim()
                    val isPlTag = line.startsWith("#EXT-X-MEDIA") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF")
                    val hasRange = line.contains("BYTERANGE=")
                    val fixed = if (line.contains("URI=\"")) URI_ATTR.replace(line) { m ->
                        val abs = resolve(playlistUrl, m.groupValues[1])
                        if (!abs.startsWith("http", true)) m.value else {
                            if (hasRange) markRanged(abs)
                            "URI=\"" + relTarget(id, abs, isPlTag || isPlaylistUrl(abs)) + "\""
                        }
                    } else line
                    out.append(fixed).append('\n')
                }
                else -> {
                    val abs = resolve(playlistUrl, line)
                    val isPl = nextIsVariant || isPlaylistUrl(abs)
                    if (!isPl) {
                        val range = pendingRange?.let { rangeOf(it, abs) }
                        if (range != null) { markRanged(abs); segments += abs + SEP + range } else segments += abs
                    }
                    pendingRange = null
                    nextIsVariant = false
                    out.append(if (abs.startsWith("http", true)) relTarget(id, abs, isPl) else line).append('\n')
                }
            }
        }
        if (segments.isNotEmpty()) {
            if (segPos.size > 60_000) segPos.clear()
            if (playlistSegs.size > 2_000) { playlistSegs.clear(); shapes.clear() }
            playlistSegs[playlistKey] = segments
            shapes[playlistKey] = shapeOf(playlistUrl, text)
            segments.forEachIndexed { i, s -> segPos["$id|$s"] = playlistKey to i }
        }
        return out.toString()
    }

    suspend fun servePlaylist(call: ApplicationCall, id: String, tok: String) {
        val src = sourceFor(id) ?: return call.respondText("Not found", status = HttpStatusCode.NotFound)
        val url = urlOfToken(id, tok) ?: return call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        served.incrementAndGet()
        Relay.logPlay(id, url, "media server", hls = true)
        touchDir(id)
        val key = "$id|$url"
        val cached = playlistCache[key]
        val local = isLoopbackUrl(url)
        val ttl = { t: String -> if (local && (t.contains("#EXT-X-ENDLIST") || t.contains("#EXT-X-STREAM-INF"))) 6 * 3_600_000L else playlistTtl(t) }
        val text = if (cached != null && System.currentTimeMillis() - cached.at < ttl(cached.text)) cached.text else {
            val fin = arrayOfNulls<String>(1)
            val early = takeReadPlaylist(url)?.also { fin[0] = it.first }?.second
            val raw = noBom(early ?: try {
                withContext(Dispatchers.IO) { String(fetchRemote(id, src, url, finalUrl = fin, maxBytes = MAX_PLAYLIST_BYTES).first) }
            } catch (t: Exception) {
                // the extension's server is gone: the copy saved on disk still works
                val saved = if (url == src.url) withContext(Dispatchers.IO) {
                    runCatching { File(root ?: return@runCatching null, "$id/playlist.m3u8").takeIf { it.exists() }?.readText() }.getOrNull()
                } else null
                saved ?: run {
                    ServerState.warn("[MediaServer] ${linkLabel(id, url)}: the playlist could not be loaded: ${t.message}")
                    return call.respondText("Source error: ${t.message}", status = HttpStatusCode.BadGateway)
                }
            })
            if (!isM3u(raw)) {
                // an extension's link that is no playlist after all: its own server sends it as it is
                if (local && url == src.url) { notPlaylists.add(key); LocalRelay.rewrite(url)?.takeIf { "/proxy/local/" in it }?.let { return call.respondRedirect("/proxy/local/" + it.substringAfter("/proxy/local/")) } }
                ServerState.warn("[Media] ${LinkUrl.host(url)} did not answer with a playlist: \"${sample(raw)}\"")
                return call.respondText("Source did not return a playlist", status = HttpStatusCode.BadGateway)
            }
            val useRaw = shapeMaster(raw, src.headers)
            // relative links start at the address the playlist really came from (a signed link often redirects)
            val base = fin[0] ?: url
            val rewritten = rewritePlaylist(id, base, useRaw, key)
            if (playlistCache.size > 500) playlistCache.clear()
            playlistCache[key] = CachedPlaylist(System.currentTimeMillis(), rewritten)
            // Start fetching the first segments right away
            if (raw.contains("#EXTINF")) prefetch(id, src, key, firstWanted(key, raw))
            if (useRaw.contains("#EXT-X-STREAM-INF")) warmVariants(id, src, base, useRaw)
            rewritten
        }
        // saved when the list was made: the first pieces are fetched from now on (a player that comes back to it is further on)
        if (cached != null && text === cached.text && text.contains("#EXT-X-ENDLIST") && text.contains("#EXTINF") && !hlsPlay.containsKey(key)) prefetch(id, src, key, 0)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(text, ContentType.parse("application/vnd.apple.mpegurl"))
    }

    /**
     * A master playlist was opened: load its rendition playlists now, so the player's next request is instant.
     * [saveOnly]: nobody has opened it yet, only the best rendition and its sound are saved (see [warmLocal]).
     */
    private fun warmVariants(id: String, src: MediaSource, masterUrl: String, raw: String, saveOnly: Boolean = false) {
        val lines = raw.lines().map { it.trim() }
        val urls = ArrayList<String>()
        val audio = ArrayList<Pair<String, Boolean>>()
        for ((i, l) in lines.withIndex()) {
            if (l.startsWith("#EXT-X-STREAM-INF")) {
                var j = i + 1
                while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                if (j < lines.size) urls += resolve(masterUrl, lines[j])
            } else if (l.startsWith("#EXT-X-MEDIA") && l.contains("TYPE=AUDIO")) {
                // separate audio: the player opens it together with the video, so it is loaded ahead as well (default language first)
                URI_ATTR.find(l)?.let { audio += resolve(masterUrl, it.groupValues[1]) to l.contains("DEFAULT=YES") }
            }
        }
        val best = if (!saveOnly) null else keepBestVariant(raw).lineSequence().map { it.trim() }
            .dropWhile { !it.startsWith("#EXT-X-STREAM-INF") }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }?.let { resolve(masterUrl, it) }
        val all = (if (saveOnly) listOfNotNull(best) else urls.distinct().take(6)) + audio.sortedByDescending { it.second }.map { it.first }.distinct().take(if (saveOnly) 1 else 3)
        for (u in all.distinct().filter { it.startsWith("http", true) }) {
            val key = "$id|$u"
            if (playlistCache.containsKey(key)) continue
            scope.launch {
                prefetchLimit.withPermit {
                    runCatching {
                        val fin = arrayOfNulls<String>(1)
                        val text = String(fetchRemote(id, src, u, finalUrl = fin, maxBytes = MAX_PLAYLIST_BYTES).first)
                        if (isM3u(text)) {
                            val rewritten = rewritePlaylist(id, fin[0] ?: u, text, key)
                            playlistCache[key] = CachedPlaylist(System.currentTimeMillis(), rewritten)
                        }
                    }
                }
            }
        }
    }

    /**
     * Where fetching ahead starts when a playlist is opened: the first segment of a finished video, the live edge of a live one.
     * A live playlist lists what was already broadcast, oldest first, and a player starts three segments from its end. Fetching
     * from the top downloaded up to 30 old segments nobody would ask for - at the moment the channel was starting, in front of
     * the segments the player wanted - and on a channel with a long rewind window one more old segment for every new one.
     */
    private fun firstWanted(key: String, text: String): Int =
        if (text.contains("#EXT-X-ENDLIST")) 0 else maxOf(0, (playlistSegs[key]?.size ?: 0) - 4)

    /** Finished (VOD) playlists keep for ten minutes, live ones for two seconds. */
    private fun playlistTtl(text: String): Long = if (text.contains("#EXT-X-ENDLIST") || text.contains("#EXT-X-STREAM-INF")) 600_000L else 2_000L

    private fun touchDir(id: String) {
        runCatching { File(root ?: return, id).setLastModified(System.currentTimeMillis()) }
    }

    /**
     * How many pieces are fetched ahead from one place at the same time. All of them at once was right for a fast host only: a slow
     * one, or one that counts requests, answered none of them in time, and every one was then asked for again. Halved when a piece
     * does not come (not more than once in five seconds, they fail together), one more after a few in a row that did.
     */
    internal class Gate(private val most: Int, start: Int) {
        var limit = start.coerceIn(1, most); private set
        var active = 0; private set
        private var good = 0
        private var cutAt = 0L
        @Synchronized fun enter(): Boolean = (active < limit).also { if (it) active++ }
        @Synchronized fun leave(ok: Boolean?, now: Long = System.currentTimeMillis()) {
            active--
            when (ok) {
                true -> if (++good >= limit) { good = 0; if (limit < most) limit++ }
                false -> { good = 0; if (now - cutAt >= 5_000L) { cutAt = now; limit = maxOf(1, limit / 2) } }
                null -> {}
            }
        }
    }
    private val gates = ConcurrentHashMap<String, Gate>()
    /** One per host, and per extension's own server (which has one site behind it, and holds each piece in memory whole). */
    private fun gateOf(url: String): Gate {
        val local = isLoopbackUrl(url)
        val most = prefs.connections.coerceIn(4, 20)
        if (gates.size > 500) gates.clear()
        return gates.getOrPut((if (local) "local:" + LinkUrl.port(url) else LinkUrl.host(url) ?: "?") + "|" + most) { Gate(most, if (local) 4 else most) }
    }

    private fun prefetch(id: String, src: MediaSource, playlistKey: String, fromIndex: Int, deep: Boolean = false) {
        if (halted) return
        val n = prefs.prefetchSegments.let { if (deep) minOf(it * DEEP_FACTOR, 120) else it }
        if (n <= 0) return
        val list = playlistSegs[playlistKey] ?: return
        // the host refuses the pieces: asking for the next thirty every two seconds only made it refuse for longer
        if (System.currentTimeMillis() < (segRest[playlistKey] ?: 0L)) return
        for (i in fromIndex until minOf(list.size, fromIndex + n)) {
            val url = list[i]
            val f = segFile(id, url)
            if (f.exists()) continue
            val key = "$id|$url"
            if (prefetching.contains(key)) continue
            val gate = gateOf(url)
            if (!gate.enter()) return // the next ones follow when one of these is done, see below
            if (!prefetching.add(key)) { gate.leave(null); continue }
            scope.launch {
                var ok: Boolean? = null
                var began = System.currentTimeMillis()
                try {
                    prefetchLimit.withPermit {
                        if (!halted && System.currentTimeMillis() >= (segRest[playlistKey] ?: 0L) && !segSwap.containsKey(key) && playlistKey !in leftBehind) try {
                            began = System.currentTimeMillis()
                            ensureSegment(id, src, url)
                            ok = true
                            troubleAt.remove(playlistKey)
                        } catch (t: Exception) {
                            ok = if (hard(t, url)) null else false
                            if (t is kotlinx.coroutines.CancellationException) throw t
                            segFailed(id, playlistKey, i, t, ahead = true, began)
                            // found out before the player gets there: the new link is ready when it does
                            if (hlsPlay.containsKey(playlistKey) && !tooBig(t)) mend(id, src, url, t)
                        }
                    }
                } finally {
                    prefetching.remove(key)
                    gate.leave(ok)
                    if (ok == true && playlistKey !in leftBehind) prefetch(id, src, playlistKey, hlsPlay[playlistKey]?.second?.plus(1) ?: fromIndex, deep)
                }
            }
        }
    }

    /** Segment bytes on disk (downloaded once, even when several requests ask at the same time). */
    private fun ensureSegment(id: String, src: MediaSource, url: String): File {
        val f = segFile(id, url)
        if (f.exists()) return f
        val lock = segLocks.getOrPut("$id|$url") { Any() }
        try {
            synchronized(lock) {
                if (f.exists()) return f
                // "url<SEP>bytes=a-b": one piece of a file that the playlist cuts into byte ranges
                val range = url.substringAfter(SEP, "")
                // An extension's own server fetches the whole piece from its site before it sends the first byte: "nothing for eight
                // seconds" then only means that the site is slow, and giving up threw away what it had by then - five times over.
                val local = isLoopbackUrl(url)
                val (bytes, mime) = if (range.isEmpty()) fetchRemote(id, src, url, stallS = if (local) LOCAL_STALL_S else SEG_STALL_S, attempts = if (local) 2 else 5, progress = progressOf("$id|$url"))
                    else fetchRange(id, src, url.substringBefore(SEP), range, File(f.parentFile, f.name + ".cr"))
                // its own temporary file: after a failed download a waiting request and a new one could both be here at once
                // (the lock is dropped on failure), and two writers on one ".tmp" left a mixed-up segment on disk
                val tmp = File(f.parentFile, f.name + "." + System.nanoTime() + ".tmp")
                tmp.writeBytes(bytes)
                mime?.let { runCatching { File(f.parentFile, f.name + ".ct").writeText(it) } }
                if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
                if (segWrites.incrementAndGet() % 20L == 0L) makeRoom(0, id)
            }
        } finally {
            // also when the download failed or the file was already there: the lock map must not grow for ever
            segLocks.remove("$id|$url")
            arriving.remove("$id|$url")
        }
        return f
    }

    private const val LOCAL_STALL_S = 30

    // ── A player that waits ──────────────────────────────────────────────────

    /** "id|url" of a piece on its way -> how much of it has arrived */
    private val arriving = ConcurrentHashMap<String, AtomicLong>()
    private fun progressOf(key: String): AtomicLong { if (arriving.size > 2_000) arriving.clear(); return arriving.getOrPut(key) { AtomicLong(0) } }

    /** A player's request for a piece that is not there yet. */
    private class Wait(val id: String, val ref: String, val since: Long) { @Volatile var toldAt = 0L }
    private val waits = ConcurrentHashMap<Any, Wait>()
    private const val WAIT_TOLD_MS = 8_000L
    /** How long a player's request for one piece of a finished video is kept, while its host is slow. */
    private const val PATIENCE_MS = 25_000L

    /** [ensureSegment] for a player: noted in [waits] while it lasts. */
    private suspend fun waitedFor(id: String, src: MediaSource, ref: String): File {
        if (segFile(id, ref).exists()) return withContext(Dispatchers.IO) { ensureSegment(id, src, ref) }
        val token = Any()
        waits[token] = Wait(id, ref, System.currentTimeMillis())
        monitorWake.trySend(Unit)
        return try { withContext(Dispatchers.IO) { ensureSegment(id, src, ref) } } finally { waits.remove(token) }
    }

    /** Said in the log while it lasts: a stream that stood still used to leave nothing there until the last attempt had failed. */
    private fun logWaits(now: Long) {
        for (w in waits.values.sortedBy { it.since }.distinctBy { it.id }) {
            val secs = (now - w.since) / 1000
            if (now - w.since < WAIT_TOLD_MS || now - w.toldAt < 20_000L) continue
            w.toldAt = now
            val pos = segPos["${w.id}|${w.ref}"]
            val pl = pos?.first?.substringAfter('|') ?: w.ref
            val n = pos?.let { playlistSegs[it.first]?.size } ?: 0
            val got = arriving["${w.id}|${w.ref}"]?.get() ?: 0L
            ServerState.warn("[MediaServer] ${linkLabel(w.id, pl)}: the player has been waiting $secs s for piece ${(pos?.second ?: 0) + 1}" + (if (n > 0) " of $n" else "") + " - " +
                (if (got > 0) "the host is slow (${got / 1024} KB so far, ${got / 1024 / maxOf(1L, secs)} KB/s)" else if (isLoopbackUrl(pl)) "the extension has not got it from its site yet" else "the host has not sent anything yet"))
        }
    }

    /**
     * A segment answered 403 / 404 / 410: on a signed link that is what an expired signature looks like. The player keeps the
     * playlist it got at the start (a finished video's playlist is never asked for again), so every later segment would fail the
     * same way. The playlist is loaded again and the segment at the same place in it is used instead - for this one and, through
     * [segSwap], for all that follow. Only for finished (VOD) playlists whose segment count did not change.
     */
    private fun refreshed(id: String, src: MediaSource, ref: String): String? {
        val (pk, i) = segPos["$id|$ref"] ?: return null
        return synchronized(refreshedAt) {
            val old = playlistSegs[pk] ?: return null
            // another request already loaded it again
            if (old.getOrNull(i) != ref) return segSwap["$id|$ref"]
            val now = System.currentTimeMillis()
            if (now - (refreshedAt[pk] ?: 0L) < 10_000L) return null
            if (refreshedAt.size > 2_000) refreshedAt.clear()
            refreshedAt[pk] = now
            val plUrl = pk.substringAfter('|')
            val fin = arrayOfNulls<String>(1)
            val text = String(fetchRemote(id, src, plUrl, attempts = 1, finalUrl = fin, maxBytes = MAX_PLAYLIST_BYTES).first)
            if (!isM3u(text) || !text.contains("#EXT-X-ENDLIST") || !text.contains("#EXTINF")) return null
            val rewritten = rewritePlaylist(id, fin[0] ?: plUrl, text, pk)
            val fresh = playlistSegs[pk] ?: return null
            if (fresh.size != old.size) return null
            playlistCache[pk] = CachedPlaylist(now, rewritten)
            if (segSwap.size > 60_000) segSwap.clear()
            var changed = 0
            old.forEachIndexed { k, o -> if (o != fresh[k]) { segSwap["$id|$o"] = fresh[k]; changed++ } }
            if (changed > 0) { segRest.remove(pk); ServerState.info("[MediaServer] ${linkLabel(id, plUrl)}: the segment links had expired - the playlist was loaded again ($changed new links)") }
            fresh[i].takeIf { it != ref }
        }
    }

    // ── A stream whose link has died while it is watched ──────────────────────

    /** playlist key -> no read-ahead for it before this moment: its host refuses the pieces */
    private val segRest = ConcurrentHashMap<String, Long>()
    private val segTold = ConcurrentHashMap<String, Long>()
    private const val SEG_REST_MS = 6_000L

    /** "Pahenime (127.0.0.1)": an extension's own local server says nothing about where a stream comes from, its name does. */
    internal fun linkLabel(id: String, url: String): String {
        val host = LinkUrl.host(url) ?: "?"
        return TitleLinks.refOf(id)?.provider?.let { "$it ($host)" } ?: host
    }

    private fun tooBig(t: Throwable) = t.message?.startsWith("too big") == true

    /** A piece did not come: said in the log (at most every 15 s for one stream - a dead link fails for every piece). */
    private fun segFailed(id: String, pk: String, i: Int, t: Throwable, ahead: Boolean, began: Long = System.currentTimeMillis()) {
        val now = System.currentTimeMillis()
        if (!tooBig(t)) {
            if (segRest.size > 500) segRest.clear()
            segRest[pk] = now + SEG_REST_MS
            if (troubleAt.size > 500) troubleAt.clear()
            troubleAt.putIfAbsent(pk, began)
        }
        if (segTold.size > 500) segTold.clear()
        if (now - (segTold[pk] ?: 0L) < 15_000L) return
        segTold[pk] = now
        val n = playlistSegs[pk]?.size ?: 0
        ServerState.warn("[MediaServer] ${linkLabel(id, pk.substringAfter('|'))}: piece ${i + 1}" + (if (n > 0) " of $n" else "") +
            (if (ahead) " (read ahead)" else "") + " could not be loaded: ${t.message ?: t.javaClass.simpleName}")
    }

    /** The extensions whose link of this title delivered a piece in the last minute, and are not in trouble. */
    internal fun watchedProviders(type: String, id: String): Set<String> {
        if (hlsPlay.isEmpty()) return emptySet()
        val now = System.currentTimeMillis()
        val out = HashSet<String>()
        for ((pk, v) in hlsPlay) {
            if (now - v.third > 60_000L || now < (segRest[pk] ?: 0L)) continue
            val r = TitleLinks.refOf(v.first) ?: continue
            if (r.type == type && r.id == id) r.provider?.let { out += it }
        }
        return out
    }

    private class Renewal(val at: Long, val count: Int, val job: kotlinx.coroutines.Deferred<Boolean>)
    private val renewals = ConcurrentHashMap<String, Renewal>()
    private const val STREAM_RENEW_GAP_MS = 15_000L
    private const val STREAM_RENEW_SPAN_MS = 10 * 60_000L
    private const val STREAM_RENEWALS = 4

    /** playlist key -> since when no piece of it has come */
    private val troubleAt = ConcurrentHashMap<String, Long>()

    /**
     * The link is gone, as opposed to slow: the host refuses it, or nothing listens at its address any more. An extension's own
     * server says 404 for everything that went wrong on its site ("too many requests" too), so there it proves nothing.
     */
    private fun hard(t: Throwable, url: String): Boolean {
        val m = t.message.orEmpty()
        val local = isLoopbackUrl(url)
        return m.startsWith("HTTP 401") || m.startsWith("HTTP 403") || m.startsWith("HTTP 410") || (m.startsWith("HTTP 404") && !local) ||
            (local && t is java.net.ConnectException)
    }
    /** A stream that is only slow gets this long without a single piece before its extension is asked for another link. */
    private const val SOFT_DEAD_MS = 45_000L
    private const val LOCAL_404_MS = 12_000L

    /**
     * The link that replaces [ref], whose host does not send it any more; null when there is none. First the playlist is loaded again
     * (signed links that ran out). When that does not help either - the whole link is dead: its session ended, the extension's
     * local server was restarted - the extension that found it is asked for a new one, see [renew]. The player notices nothing:
     * it goes on asking for the pieces it knows.
     */
    private suspend fun mend(id: String, src: MediaSource, ref: String, t: Throwable): String? {
        val (pk, i) = segPos["$id|$ref"] ?: return null
        if (t.message?.startsWith("HTTP 4") == true)
            withContext(Dispatchers.IO) { runCatching { refreshed(id, src, ref) }.getOrNull() }?.let { return it }
        // another request has put a new link in its place meanwhile
        segSwap["$id|$ref"]?.takeIf { it != ref }?.let { return it }
        // Slow, or asked too much: a search for new links on the same site only made that worse, and the new one was just as slow
        if (!hard(t, ref)) {
            val since = troubleAt[pk] ?: return null
            if (System.currentTimeMillis() - since < if (t.message?.startsWith("HTTP 404") == true) LOCAL_404_MS else SOFT_DEAD_MS) return null
        }
        val job = renewal(id, pk) ?: return null
        withTimeoutOrNull(40_000L) { job.await() } ?: return null
        return playlistSegs[pk]?.getOrNull(i)?.takeIf { it != ref }
    }

    /** One look-up for all the pieces that fail at the same time, and not again and again when it does not help. */
    private fun renewal(id: String, pk: String): kotlinx.coroutines.Deferred<Boolean>? = synchronized(renewals) {
        val ref = TitleLinks.refOf(id) ?: return null
        if (ref.provider == null || TitleLinks.freshLinks == null || shapes[pk]?.complete != true) return null
        val now = System.currentTimeMillis()
        val last = renewals[pk]
        if (last != null && last.job.isActive) return last.job
        val count = if (last != null && now - last.at < STREAM_RENEW_SPAN_MS) last.count else 0
        // (soon again only when the last one helped)
        val gap = if (last != null && runCatching { @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) last.job.getCompleted() }.getOrDefault(false)) 4_000L else STREAM_RENEW_GAP_MS
        if (last != null && now - last.at < gap || count >= STREAM_RENEWALS) return null
        if (renewals.size > 500) renewals.clear()
        val job = scope.async(Dispatchers.IO) { runCatching { renew(id, pk, ref) }.getOrDefault(false) }
        renewals[pk] = Renewal(now, count + 1, job)
        return job
    }

    /**
     * Asks the extension for the title again and puts the pieces of its new link in the place of the old ones. Only a link with the
     * same name and resolution whose pieces are exactly as many and as long as before is taken: anything else would jump, or play
     * another film.
     */
    private suspend fun renew(id: String, pk: String, ref: TitleLinks.Ref): Boolean {
        val old = playlistSegs[pk] ?: return false
        val shape = shapes[pk] ?: return false
        val plUrl = pk.substringAfter('|')
        val name = linkLabel(id, plUrl)
        ServerState.info("[MediaServer] $name: nothing comes from this link any more - asking ${ref.provider} for a new one")
        val all = withTimeoutOrNull(30_000L) { TitleLinks.freshLinks?.invoke(ref) }.orEmpty().distinctBy { it.src.url }
        val same = all.filter { it.label != null && it.label == ref.label && looksLikeHls(it.src.url, "M3U8") }.take(4)
        for (f in same) {
            val hit = runCatching { sameStream(f.src, shape) }.getOrNull() ?: continue
            val (url, text) = hit
            val fresh = synchronized(refreshedAt) {
                playlistCache[pk] = CachedPlaylist(System.currentTimeMillis(), rewritePlaylist(id, url, text, pk))
                playlistSegs[pk]
            } ?: return false
            if (fresh.size != old.size || fresh == old) continue // (the very same pieces again: nothing new)
            if (segSwap.size > 60_000) segSwap.clear()
            old.forEachIndexed { k, o -> if (o != fresh[k]) segSwap["$id|$o"] = fresh[k] }
            segRest.remove(pk)
            ServerState.info("[MediaServer] $name: carrying on with the new link")
            return true
        }
        ServerState.warn("[MediaServer] $name: " + when {
            all.isEmpty() -> "${ref.provider} gave no new link"
            same.isEmpty() -> "none of the ${all.size} new link(s) is the same one (${ref.label?.replace('|', ' ')})"
            else -> "the new link is not the same video, or does not open either"
        } + " - pick another link")
        return false
    }

    /** The media playlist of [src] that has exactly the pieces of [shape]: its address (after redirects) and text. */
    private fun sameStream(src: MediaSource, shape: Shape): Pair<String, String>? {
        val id = register(src.url, src.headers)
        fun load(u: String): Pair<String, String>? {
            val fin = arrayOfNulls<String>(1)
            val text = noBom(String(fetchRemote(id, src, u, attempts = 2, finalUrl = fin, maxBytes = MAX_PLAYLIST_BYTES).first))
            return if (isM3u(text)) (fin[0] ?: u) to text else null
        }
        fun fits(p: Pair<String, String>): Boolean {
            val s = shapeOf(p.first, p.second)
            // (pieces encrypted with another key: the player keeps the key it has)
            return s.complete && s.key == shape.key && s.times.size == shape.times.size &&
                s.times.indices.all { kotlin.math.abs(s.times[it] - shape.times[it]) < 0.05f }
        }
        val top = load(src.url) ?: return null
        if (top.second.contains("#EXTINF")) return top.takeIf { fits(it) }
        // a master playlist: the one rendition it would be played in (several of the same length cannot be told apart)
        val lines = shapeMaster(top.second, src.headers).lines().map { it.trim() }
        val subs = lines.filterIndexed { k, l -> l.isNotEmpty() && !l.startsWith("#") && lines.subList(0, k).lastOrNull { it.isNotEmpty() }?.startsWith("#EXT-X-STREAM-INF") == true }
        return if (subs.size == 1) load(resolve(top.first, subs[0]))?.takeIf { fits(it) } else null
    }

    suspend fun serveSegment(call: ApplicationCall, id: String, tok: String) {
        val src = sourceFor(id) ?: return call.respondText("Not found", status = HttpStatusCode.NotFound)
        val url = urlOfToken(id, tok) ?: return call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
        served.incrementAndGet()
        touchDir(id)
        // a file the playlist cuts into byte ranges: only the piece asked for is fetched (the whole file could be gigabytes)
        val reqRange = call.request.header("Range")?.replace(" ", "")
        val ranged = reqRange != null && rangedUrls.contains("$id|$url") && RANGE_EXACT.matches(reqRange)
        var ref = if (ranged) url + SEP + reqRange else url
        // its signed link expired earlier and the playlist was loaded again: the new link for the same segment
        var hops = 0
        while (hops++ < 60 && !segFile(id, ref).exists()) ref = segSwap["$id|$ref"] ?: break
        segPos["$id|$ref"]?.let { leftBehind.remove(it.first) }
        val began = System.currentTimeMillis()
        val file = try {
            waitedFor(id, src, ref)
        } catch (t: Exception) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            var why: Exception = t
            var got: File? = null
            var pause = 1_000L
            while (true) {
                val at = segPos["$id|$ref"]
                at?.let { (pk, i) -> segFailed(id, pk, i, why, ahead = false, began) }
                    ?: ServerState.warn("[MediaServer] ${linkLabel(id, url)}: ${LinkUrl.lastSegment(url).take(40)} could not be loaded: ${why.message}")
                if (tooBig(why) || ranged && why.message?.startsWith("HTTP 4") != true) break
                val alt = mend(id, src, ref, why)
                if (alt == null) {
                    // Slow, or "not so many requests": the piece is asked for again after a pause, before the player is told that it
                    // failed - it gives up after three of those. Not on a live channel, which has to go on with the next piece.
                    if (hard(why, ref) || at == null || shapes[at.first]?.complete != true || System.currentTimeMillis() + pause - began > PATIENCE_MS) break
                    kotlinx.coroutines.delay(pause)
                    pause = minOf(pause * 2, 4_000L)
                } else ref = alt
                try { got = waitedFor(id, src, ref); break }
                catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; why = e; if (alt != null) break }
            }
            got ?: run {
                // a piece too big to keep, or a host that ignores the range: passed straight through instead
                if (ranged && why.message?.startsWith("HTTP 4") != true || tooBig(why)) return Relay.serveStream(call, id, tok)
                return call.respondText("Source error: ${why.message}", status = HttpStatusCode.BadGateway)
            }
        }
        segPos["$id|$ref"]?.let { segRest.remove(it.first); troubleAt.remove(it.first) }
        segPos["$id|$ref"]?.let { (pk, i) ->
            if (hlsPlay.size > 2_000) hlsPlay.clear()
            hlsPlay[pk] = Triple(id, i, System.currentTimeMillis())
            monitorWake.trySend(Unit)
            prefetch(id, src, pk, i + 1)
        }
        if (ranged) {
            val piece = withContext(Dispatchers.IO) { file.readBytes() }
            val cr = runCatching { File(file.parentFile, file.name + ".cr").takeIf { it.exists() }?.readText()?.trim() }.getOrNull()
                ?: ("bytes " + reqRange!!.removePrefix("bytes=") + "/*")
            val pct = runCatching { ContentType.parse(guessSegmentType(url)) }.getOrDefault(ContentType.Application.OctetStream)
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            call.response.header("Content-Range", cr)
            return call.respondBytes(piece, pct, HttpStatusCode.PartialContent)
        }
        // Only the first bytes are looked at to tell a playlist from a segment. The whole segment used to be read into memory for
        // that - and again for every request of it (tens of MB for a 4K segment, several at a time) - before being sent.
        val size = file.length()
        val isPlaylist = size in 8..2_000_000 && withContext(Dispatchers.IO) {
            runCatching { file.inputStream().use { ins -> val h = ByteArray(7); ins.read(h) == 7 && String(h) == "#EXTM3U" } }.getOrDefault(false)
        }
        // Some hosts hand out playlists under names without ".m3u8": recognise them by content and rewrite them too
        if (isPlaylist) {
            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            val key = "$id|$url"
            // a playlist must not stay on disk as if it were a segment: a live one would never move on, a signed one never renew
            runCatching { file.delete() }
            val rewritten = rewritePlaylist(id, url, shapeMaster(String(bytes), src.headers), key)
            playlistCache[key] = CachedPlaylist(System.currentTimeMillis(), rewritten)
            if (rewritten.contains("#EXTINF")) prefetch(id, src, key, firstWanted(key, rewritten))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            return call.respondText(rewritten, ContentType.parse("application/vnd.apple.mpegurl"))
        }
        val mime = runCatching { File(file.parentFile, file.name + ".ct").takeIf { it.exists() }?.readText() }.getOrNull()
            ?: guessSegmentType(url)
        val ct = runCatching { ContentType.parse(mime) }.getOrDefault(ContentType.Application.OctetStream)
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        val range = parseRange(call.request.header("Range"), size)
        val start = range?.first ?: 0L
        val len = if (range != null) range.second - range.first + 1 else size
        if (range != null) call.response.header("Content-Range", "bytes ${range.first}-${range.second}/$size")
        // sent from the file in steps, never held in memory whole
        call.respondBytesWriter(ct, if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK, len) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(256 * 1024)
                var left = len
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    writeFully(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    private fun guessSegmentType(url: String): String =
        when (url.substringBefore('?').substringAfterLast('.', "").lowercase()) {
            "ts" -> "video/mp2t"
            "m4s", "mp4", "m4v" -> "video/mp4"
            "aac" -> "audio/aac"
            "mp3" -> "audio/mpeg"
            "vtt" -> "text/vtt"
            "m4a" -> "audio/mp4"
            else -> "application/octet-stream"
        }
}
