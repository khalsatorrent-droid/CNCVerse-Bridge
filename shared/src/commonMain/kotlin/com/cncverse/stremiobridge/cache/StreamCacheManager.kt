package com.cncverse.stremiobridge.cache

import com.cncverse.stremiobridge.state.replaceWith
import com.cncverse.stremiobridge.state.writeTextAtomic
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.model.StreamInfo
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private val cacheJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

// ────────────────────────────────────────────────────────────────────────────
//  Configuration Models
// ────────────────────────────────────────────────────────────────────────────

@Serializable
data class ProviderCacheOverride(
    val enabled: Boolean = true,
    val customTtlMinutes: Long? = null
)

@Serializable
data class StreamCacheConfig(
    val enabled: Boolean = true,
    val singleFlightEnabled: Boolean = true,
    val defaultTtlMinutes: Long = 60L,            // 1 hour: many links carry undetectable short-lived tokens
    val signedSafetyBufferSeconds: Long = 60L,    // 60-second safety buffer for signed URLs
    val minCacheableTtlMinutes: Long = 5L,        // Below 5 min = ephemeral (bypass or short TTL)
    val maxRamEntries: Int = 3_000,               // entries hold whole stream lists (often 50–150 KB each) — keep RAM bounded
    val diskPersistenceEnabled: Boolean = true,   // keep cached links across restarts/deploys (expired links are dropped on load/read)
    val providerOverrides: Map<String, ProviderCacheOverride> = emptyMap()
)

// ────────────────────────────────────────────────────────────────────────────
//  Cache Storage Models & Telemetry
// ────────────────────────────────────────────────────────────────────────────

@Serializable
data class CachedStreamEntry(
    val key: String,
    val streams: List<StremioStream>,
    val cachedAt: Long,
    val expiresAt: Long,
    val providerKey: String? = null,
    val hitCount: Long = 0L,
    /** Per stream (same order): when that link dies (signed URLs); empty = all live until [expiresAt]. */
    val streamExpiresAt: List<Long> = emptyList(),
    /**
     * Per stream (same order): StreamInfo (quality, release name, provider, source). It is not part
     * of the Stremio JSON, so without this a restart brought cached lists back as "Auto" quality with
     * no release name, and provider order / size sort / size filter could not see them.
     */
    val infos: List<StreamInfo?> = emptyList(),
)

@Serializable
data class StreamCacheStats(
    val enabled: Boolean,
    val singleFlightEnabled: Boolean,
    val hits: Long,
    val misses: Long,
    val requestsSaved: Long,
    val hitRate: Double,
    val activeRamEntries: Int,
    val totalEvicted: Long,
    val defaultTtlMinutes: Long,
    val maxRamEntries: Int,
    val lastPurgeTime: Long = 0L
)

@Serializable
data class LinkClassificationResult(
    val url: String,
    val host: String,
    val category: String,
    val isSigned: Boolean,
    val detectedExpiryTime: Long? = null,
    val remainingValidityMs: Long? = null,
    val computedTtlMs: Long,
    val isCacheable: Boolean,
    val reason: String
)

// ────────────────────────────────────────────────────────────────────────────
//  Stream Link Classifier (On-The-Fly Expiration & Security Inspector)
// ────────────────────────────────────────────────────────────────────────────

object StreamLinkClassifier {

    // Only parameters whose semantic meaning is strictly EXPIRATION TIME
    private val EXPLICIT_EXPIRY_PARAM_NAMES = setOf(
        "expires", "expire", "exp", "expiry", "validuntil", "valid_until",
        "deadline", "endtime", "e", "expiration", "expires_at", "expiresat", "expiretime", "expire_time", "x-expires"
    )

    // Security / session tokens that do NOT declare an expiration timestamp directly
    private val AUTH_TOKEN_PARAM_NAMES = setOf(
        "token", "st", "wssecret", "auth_token", "auth", "sign", "sig",
        "signature", "md5", "key", "v"
    )

    private val STATIC_HOST_KEYWORDS = listOf(
        "pixeldrain.com", "gofile.io", "archive.org", "1fichier.com",
        "mediafire.com", "mega.nz", "dropbox.com", "github.com",
        "raw.githubusercontent.com", "fastly.net", "jsdelivr.net",
        "r2.dev"
        // (googleusercontent.com and workers.dev were listed here: Google's download links and the throwaway workers.dev
        // hosts of HubCloud expire within the hour, and as "static" they were kept for 12 hours)
    )

    /**
     * A link to a server an extension started inside this app (http://127.0.0.1:PORT/...): the port and its session die with
     * the app or the extension, so a cached copy is a dead link (shown as "doesn't play at all" after a restart).
     */
    fun isLoopbackUrl(url: String?): Boolean {
        // (java.net.URI refuses a link with a space in its file name: such a local link was then taken for one of a website)
        val host = com.cncverse.stremiobridge.server.LinkUrl.host(url) ?: return false
        return host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1"
    }

    /**
     * This bridge's own DASH converter ("http://192.168.1.5:8080/proxy/mpd/manifest.m3u8?d=<the site's link>"): what lives or dies is
     * the site's link inside. Seen from outside it was a link to a home address (kept for 3 minutes, never saved) or "HLS" (5 minutes).
     */
    fun sourceOf(url: String?): String? {
        if (url == null || "/proxy/mpd/manifest.m3u8?" !in url) return url
        val d = url.substringAfter('?').split('&').firstOrNull { it.startsWith("d=") }?.substring(2) ?: return url
        return runCatching { java.net.URLDecoder.decode(d, "UTF-8") }.getOrNull()?.takeIf { it.startsWith("http", true) } ?: url
    }

    private val UNIX_SECONDS_RX = Regex("""^1[6-9]\d{8}$|^2\d{9}$""")
    private val UNIX_MILLIS_RX = Regex("""^1[6-9]\d{11}$|^2\d{12}$""")
    private val TOKEN_EXP_RX = Regex("(?:~|%7E|=|%3D|/)exp(?:=|%3D)(1[6-9]\\d{8}|2\\d{9})(?=~|%7E|&|/|$)", RegexOption.IGNORE_CASE)
    private val HEX8_RX = Regex("""^[0-9a-fA-F]{8}$""")
    private val HOST_RX = Regex("https?://([^/:]+)")
    private val AMZ_DATE_FORMAT = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
        .withZone(java.time.ZoneOffset.UTC)

    private val TOKENIZED_HOST_KEYWORDS = listOf(
        "hubcloud", "gdflix", "fastdl", "streamtape", "doodstream", "dood",
        "filemoon", "streamwish", "vidhide", "mixdrop", "streamhub",
        "vidsrc", "superembed", "embed", "dropload", "streamvid"
    )

    fun classify(
        url: String?,
        customProviderTtlMinutes: Long? = null,
        defaultTtlMinutes: Long = 60L,
        signedSafetyBufferSeconds: Long = 60L,
        minCacheableTtlMinutes: Long = 5L
    ): LinkClassificationResult {
        if (url.isNullOrBlank()) {
            return LinkClassificationResult(
                url = "",
                host = "",
                category = "EMPTY_OR_TORRENT",
                isSigned = false,
                computedTtlMs = 24 * 3600 * 1000L,
                isCacheable = true,
                reason = "Non-URL media (e.g. Torrent infoHash or YouTube ID)"
            )
        }

        val trimmed = sourceOf(url.trim())!!

        if (trimmed.startsWith("magnet:", ignoreCase = true) || trimmed.startsWith("acestream:", ignoreCase = true)) {
            return LinkClassificationResult(
                url = trimmed,
                host = "p2p",
                category = "P2P_STREAM",
                isSigned = false,
                computedTtlMs = 24 * 3600 * 1000L,
                isCacheable = true,
                reason = "P2P / Magnet hash (permanent link)"
            )
        }

        val host = try {
            URI(trimmed).host?.lowercase() ?: ""
        } catch (_: Throwable) {
            HOST_RX.find(trimmed)?.groupValues?.getOrNull(1)?.lowercase() ?: ""
        }

        val now = System.currentTimeMillis()
        val queryStr = trimmed.substringAfter('?', "")

        // Check for signed query parameters
        var detectedExpiryMs: Long? = null
        var matchedParam: String? = null
        var hasAuthToken = false
        var expiredParam: String? = null // explicit expiry already in the past → link is dead

        if (queryStr.isNotBlank()) {
            val pairs = queryStr.split("&")
            val queryMap = mutableMapOf<String, String>()
            for (pair in pairs) {
                val parts = pair.split("=", limit = 2)
                val key = parts[0].lowercase().trim()
                val value = parts.getOrNull(1)?.trim() ?: ""
                queryMap[key] = value

                if (AUTH_TOKEN_PARAM_NAMES.contains(key)) {
                    hasAuthToken = true
                }
            }

            // 1. Check for AWS S3 / Cloudflare R2 Presigned parameters: X-Amz-Date + X-Amz-Expires
            val amzDate = queryMap["x-amz-date"]
            val amzExpires = queryMap["x-amz-expires"]
            if (!amzDate.isNullOrBlank() && !amzExpires.isNullOrBlank()) {
                val expSec = amzExpires.toLongOrNull()
                if (expSec != null) {
                    try {
                        val dateMs = java.time.Instant.from(AMZ_DATE_FORMAT.parse(amzDate)).toEpochMilli()
                        val expiryEpochMs = dateMs + (expSec * 1000L)
                        if (expiryEpochMs > now) {
                            detectedExpiryMs = expiryEpochMs
                            matchedParam = "X-Amz-Date=$amzDate, X-Amz-Expires=$amzExpires"
                        } else {
                            expiredParam = "X-Amz-Date=$amzDate, X-Amz-Expires=$amzExpires"
                        }
                    } catch (_: Throwable) {}
                }
            }

            // (the file hosts FileMoon, StreamWish, VidHide, Voe: "s" = when it was made, "e" = for how many seconds it works)
            if (detectedExpiryMs == null) {
                val from = queryMap["s"]?.takeIf { it.matches(UNIX_SECONDS_RX) }?.toLongOrNull()
                val lasts = queryMap["e"]?.takeIf { it.length in 3..7 }?.toLongOrNull()
                if (from != null && lasts != null) {
                    val ms = (from + lasts) * 1000L
                    if (ms > now) { detectedExpiryMs = ms; matchedParam = "s=$from, e=$lasts" } else expiredParam = "s=$from, e=$lasts"
                }
            }

            // 2. Check for explicit expiration timestamp parameters (strictly expiration keys only!)
            if (detectedExpiryMs == null) {
                for ((key, value) in queryMap) {
                    if (EXPLICIT_EXPIRY_PARAM_NAMES.contains(key)) {
                        // 1) 10-digit unix timestamp in seconds
                        if (value.matches(UNIX_SECONDS_RX)) {
                            val parsed = value.toLongOrNull()
                            if (parsed != null) {
                                val ms = parsed * 1000L
                                // These keys strictly mean "expires at", so a past value is a dead link
                                if (ms > now) {
                                    detectedExpiryMs = ms
                                    matchedParam = "$key=$value"
                                    break
                                } else expiredParam = "$key=$value"
                            }
                        }
                        // 2) 13-digit unix timestamp in milliseconds
                        if (value.matches(UNIX_MILLIS_RX)) {
                            val parsed = value.toLongOrNull()
                            if (parsed != null && parsed > now) {
                                detectedExpiryMs = parsed
                                matchedParam = "$key=$value"
                                break
                            } else if (parsed != null) expiredParam = "$key=$value"
                        }
                        // 3) Hex 8-character timestamp
                        if (value.length == 8 && value.matches(HEX8_RX)) {
                            val parsed = value.toLongOrNull(16)?.times(1000L)
                            if (parsed != null && parsed in (1_600_000_000_000L..2_500_000_000_000L) && parsed > now) {
                                detectedExpiryMs = parsed
                                matchedParam = "$key=$value (hex timestamp)"
                                break
                            }
                        }
                    }
                }
            }
        }

        // 3. Akamai and similar tokens carry the time inside one value or in the path: "hdnea=st=171..~exp=1712345678~acl=..."
        if (detectedExpiryMs == null && expiredParam == null) {
            TOKEN_EXP_RX.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()?.times(1000L)?.let { ms ->
                if (ms > now) { detectedExpiryMs = ms; matchedParam = "exp in the token" } else expiredParam = "exp in the token"
            }
        }

        val safetyBufferMs = signedSafetyBufferSeconds * 1000L
        val minCacheableMs = minCacheableTtlMinutes * 60_000L

        if (detectedExpiryMs == null && expiredParam != null) {
            return LinkClassificationResult(
                url = trimmed,
                host = host,
                category = "EXPIRED_SIGNED",
                isSigned = true,
                computedTtlMs = 0L,
                isCacheable = false,
                reason = "Signed URL already expired ($expiredParam) — never cached"
            )
        }

        // If an explicit expiration timestamp was detected:
        if (detectedExpiryMs != null) {
            val remainingMs = detectedExpiryMs - now
            val safeTtlMs = maxOf(0L, remainingMs - safetyBufferMs)
            val boundedTtlMs = if (customProviderTtlMinutes != null) {
                minOf(safeTtlMs, customProviderTtlMinutes * 60_000L)
            } else safeTtlMs

            val isCacheable = boundedTtlMs >= minCacheableMs
            val reason = if (isCacheable) {
                "Valid signed URL with $matchedParam. Safe TTL: ${boundedTtlMs / 60_000}m (buffer: ${signedSafetyBufferSeconds}s)"
            } else {
                "Signed URL remaining time (${safeTtlMs / 1000}s) is below min cache threshold (${minCacheableTtlMinutes}m)"
            }

            return LinkClassificationResult(
                url = trimmed,
                host = host,
                category = "SIGNED_URL",
                isSigned = true,
                detectedExpiryTime = detectedExpiryMs,
                remainingValidityMs = remainingMs,
                computedTtlMs = boundedTtlMs,
                isCacheable = isCacheable,
                reason = reason
            )
        }

        // Host-based heuristic classification
        // (a link that carries a token is not a permanent one, whatever its host)
        if (!hasAuthToken && STATIC_HOST_KEYWORDS.any { host.contains(it) }) {
            val ttl = (customProviderTtlMinutes ?: (defaultTtlMinutes * 2).coerceAtLeast(720L)) * 60_000L
            return LinkClassificationResult(
                url = trimmed,
                host = host,
                category = "STATIC_CDN",
                isSigned = false,
                computedTtlMs = ttl,
                isCacheable = true,
                reason = "Verified static host / persistent storage ($host). Long TTL applied."
            )
        }

        // A playlist address that says "live" changes by the minute
        if (trimmed.contains("/live/", ignoreCase = true)) {
            return LinkClassificationResult(
                url = trimmed,
                host = host,
                category = "LIVE_STREAM",
                isSigned = false,
                computedTtlMs = 5 * 60_000L,
                isCacheable = true,
                reason = "Live stream. Short 5m TTL."
            )
        }

        if (TOKENIZED_HOST_KEYWORDS.any { host.contains(it) } || hasAuthToken) {
            val tokenTtlMinutes = customProviderTtlMinutes ?: 45L
            return LinkClassificationResult(
                url = trimmed,
                host = host,
                category = "TOKENIZED_HOST",
                isSigned = true,
                computedTtlMs = tokenTtlMinutes * 60_000L,
                isCacheable = true,
                reason = "Known tokenized host or auth token present ($host). Ephemeral TTL: ${tokenTtlMinutes}m."
            )
        }

        // The playlist of a movie or an episode. It used to count as a live stream and was kept for 5 minutes only: opened again a
        // little later, the saved list came without any of its HLS links (channels are never saved, see StremioServer)
        if (trimmed.contains(".m3u8", ignoreCase = true) || trimmed.contains("/hls/", ignoreCase = true)) {
            val minutes = customProviderTtlMinutes ?: minOf(45L, defaultTtlMinutes)
            return LinkClassificationResult(
                url = trimmed,
                host = host,
                category = "HLS_PLAYLIST",
                isSigned = false,
                computedTtlMs = minutes * 60_000L,
                isCacheable = true,
                reason = "HLS playlist without a detectable end time. TTL: ${minutes}m."
            )
        }

        // Default Direct Stream
        val baseTtl = (customProviderTtlMinutes ?: defaultTtlMinutes) * 60_000L
        return LinkClassificationResult(
            url = trimmed,
            host = host,
            category = "DIRECT_STREAM",
            isSigned = false,
            computedTtlMs = baseTtl,
            isCacheable = true,
            reason = "Standard stream link without detectable signature. TTL: ${baseTtl / 60_000}m."
        )
    }
}

// ────────────────────────────────────────────────────────────────────────────
//  StreamCacheManager: High Concurrency LRU Memory + L2 Disk Persistence
// ────────────────────────────────────────────────────────────────────────────

object StreamCacheManager {

    /**
     * Shared fetches run plugin code, so they use the server's bounded plugin
     * pool (never Dispatchers.Default, which only has one thread per core).
     * Lazy: StremioServer owns the dispatcher.
     */
    private val fetchScope by lazy {
        CoroutineScope(com.cncverse.stremiobridge.server.StremioServer.pluginDispatcher + SupervisorJob())
    }
    /** Housekeeping (purge / disk flush) — cheap, kept off the plugin pool. */
    private val maintenanceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val memoryCache = ConcurrentHashMap<String, CachedStreamEntry>()

    /** An in-flight shared fetch plus how many requests are currently waiting on it. */
    private class Flight(val deferred: Deferred<List<StremioStream>>) {
        val waiters = java.util.concurrent.atomic.AtomicInteger(0)
    }
    private val inFlight = ConcurrentHashMap<String, Flight>()

    /**
     * Hard cap for one shared fetch; it is also cancelled once no request is waiting for it. Above the search's own limits
     * (each extension 150 s, the whole search 250 s): at 120 s it used to kill slow extensions that were still within their
     * time ("Timed out waiting for 120000 ms", counted against them on the report card) and the full list was never cached.
     */
    private const val MAX_FETCH_MS = 270_000L

    private val isDirty = AtomicBoolean(false)
    @Volatile private var cacheDirFile: File? = null
    @Volatile private var configFile: File? = null
    @Volatile private var dataFile: File? = null
    private val diskLock = Any()

    // High performance atomic telemetry counters
    val hits = AtomicLong(0L)
    val misses = AtomicLong(0L)
    val requestsSaved = AtomicLong(0L)
    val totalEvicted = AtomicLong(0L)
    private val lastPurgeTimestamp = AtomicLong(0L)

    @Volatile var config: StreamCacheConfig = StreamCacheConfig()
        private set

    private var cleanupJob: Job? = null
    private var persistenceJob: Job? = null

    @Volatile private var shutdownHookInstalled = false

    fun init(cacheDir: String) {
        val dir = File(cacheDir)
        if (!dir.exists()) dir.mkdirs()
        cacheDirFile = dir
        configFile = File(dir, "stream_cache_config.json")
        dataFile = File(dir, "stream_cache.json")

        loadConfig()
        loadDiskCache()

        startJobs()

        // Restarts and deploys used to empty the cache: save it on the way down
        if (!shutdownHookInstalled) {
            shutdownHookInstalled = true
            Runtime.getRuntime().addShutdownHook(Thread {
                runCatching { if (config.diskPersistenceEnabled) saveToDiskNow() }
            })
        }

        ServerState.info("StreamCacheManager initialized: ${memoryCache.size} active entries in RAM.")
    }

    /**
     * The server was stopped and started again (the Stop / Start button, or the watchdog bringing a stuck server back): stopping
     * ends the two background jobs, and nothing started them again - init only runs once per app start. From then on expired
     * results were never removed and nothing was saved to disk until the app itself was restarted.
     */
    fun ensureRunning() {
        if (dataFile == null) return
        if (cleanupJob?.isActive != true || persistenceJob?.isActive != true) startJobs()
    }

    private fun startJobs() {
        // Background periodic purge and flush jobs
        cleanupJob?.cancel()
        cleanupJob = maintenanceScope.launch {
            while (isActive) {
                delay(5 * 60 * 1000L) // Purge expired every 5 minutes
                purgeExpired()
            }
        }

        persistenceJob?.cancel()
        persistenceJob = maintenanceScope.launch {
            while (isActive) {
                // Every 30 min (a shutdown save covers restarts): each save re-encodes the whole cache,
                // which at 2-min intervals with 25k entries (a 2.2 GB file) pinned the CPU and the heap
                delay(30 * 60 * 1000L)
                if (isDirty.getAndSet(false) && config.diskPersistenceEnabled) {
                    saveToDiskNow()
                }
            }
        }
    }

    private fun loadConfig() {
        val file = configFile ?: return
        if (file.exists()) {
            try {
                val json = file.readText()
                config = cacheJson.decodeFromString<StreamCacheConfig>(json)
                ServerState.info("Loaded StreamCacheConfig from disk.")
            } catch (e: Throwable) {
                ServerState.warn("Failed to load StreamCacheConfig: ${e.message}")
            }
        }
    }

    /** Re-reads the saved cache settings (after a backup import); cached links stay as they are. */
    fun reloadConfigFromDisk() {
        config = StreamCacheConfig()
        loadConfig()
    }

    fun updateConfig(newConfig: StreamCacheConfig) {
        config = newConfig
        val file = configFile ?: return
        try {
            file.writeTextAtomic(cacheJson.encodeToString(newConfig))
            ServerState.info("Updated and saved StreamCacheConfig.")
        } catch (e: Throwable) {
            ServerState.warn("Failed to save StreamCacheConfig: ${e.message}")
        }
    }

    private fun loadDiskCache() {
        if (!config.diskPersistenceEnabled) return
        val file = dataFile ?: return
        if (!file.exists()) return
        // The file is read into memory as one list. One written by an older version (no size limit then) can be far bigger than
        // the app's memory: the app then died while starting, and again at every start. Such a file is dropped instead.
        val maxFile = (Runtime.getRuntime().maxMemory() / 6).coerceIn(16L * 1024 * 1024, 96L * 1024 * 1024)
        if (file.length() > maxFile) {
            ServerState.warn("StreamCacheManager: saved results are too big to load (${file.length() / 1_048_576} MB) - starting empty")
            runCatching { file.delete() }
            return
        }

        try {
            // Streamed decode: never materialise the whole file as one String
            @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
            val list = file.inputStream().buffered().use {
                cacheJson.decodeFromStream<List<CachedStreamEntry>>(it)
            }
            val now = System.currentTimeMillis()
            var loaded = 0
            list.asSequence().filter { it.expiresAt > now }
                // Saved by an older build without stream info: those would come back as "Auto"
                // with no release names, so they are refetched instead
                .filter { it.streams.isEmpty() || it.infos.size == it.streams.size }
                // Links into an extension's local server (dead since the app restarted) are left out of the restored lists;
                // the other links of those lists stay
                .map { e -> withoutLoopback(e) }
                .sortedByDescending { it.cachedAt }.take(config.maxRamEntries)
                // newest first, until the memory budget is used up (the count alone let a few thousand big lists back in)
                .let { seq -> var w = 0L; seq.takeWhile { e -> w += weightOf(e); w <= maxWeight || loaded == 0 } }
                .forEach { entry ->
                    // Re-attach each stream's info (saved alongside, same order)
                    val restored = if (entry.infos.size == entry.streams.size)
                        entry.copy(streams = entry.streams.zip(entry.infos) { s, i -> if (i != null) s.copy(info = i) else s }, infos = emptyList())
                    else entry
                    memoryCache[entry.key] = restored
                    loaded++
                }
            ServerState.info("StreamCacheManager: Restored $loaded valid stream entries from disk.")
        } catch (e: Throwable) {
            ServerState.warn("Failed to restore stream_cache.json: ${e.message}")
        }
    }

    /** [e] without its links into an extension's local server (those streams, their infos and expiry times are removed together). */
    private fun withoutLoopback(e: CachedStreamEntry): CachedStreamEntry {
        fun local(s: StremioStream) = StreamLinkClassifier.isLoopbackUrl(StreamLinkClassifier.sourceOf(s.url))
        if (e.streams.none(::local)) return e
        val keep = e.streams.indices.filter { !local(e.streams[it]) }
        return e.copy(
            streams = keep.map { e.streams[it] },
            infos = if (e.infos.size == e.streams.size) keep.map { e.infos[it] } else e.infos,
            streamExpiresAt = if (e.streamExpiresAt.size == e.streams.size) keep.map { e.streamExpiresAt[it] } else e.streamExpiresAt,
        )
    }

    /**
     * Streams the live entries straight to disk (no whole-cache String in
     * memory), then atomically replaces the file. Serialized so the periodic
     * flush and shutdown can't write the same temp file concurrently.
     */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun saveToDiskNow() = synchronized(diskLock) {
        val file = dataFile ?: return@synchronized
        try {
            val now = System.currentTimeMillis()
            val active = memoryCache.values.filter { it.expiresAt > now }
                .map { e -> if (e.streams.any { it.info != null }) e.copy(infos = e.streams.map { it.info }) else e }
                // links into an extension's local server die with the app: never saved
                .map { e -> withoutLoopback(e) }.filter { it.streams.isNotEmpty() }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().buffered().use { cacheJson.encodeToStream(active, it) }
            file.replaceWith(tmp)
        } catch (e: Throwable) {
            ServerState.warn("Failed to save stream_cache.json: ${e.message}")
        }
    }

    /**
     * Retrieves cached streams if present and unexpired (O(1) non-blocking).
     */
    fun get(key: String): List<StremioStream>? {
        if (!config.enabled) return null
        val entry = memoryCache[key] ?: return null
        val now = System.currentTimeMillis()

        if (now > entry.expiresAt) {
            memoryCache.remove(key)
            totalEvicted.incrementAndGet()
            isDirty.set(true)
            return null
        }

        // Signed links carry their own expiry: drop only those that have died (noted for the search report)
        val live = if (entry.streamExpiresAt.size != entry.streams.size) entry.streams
        else entry.streams.filterIndexed { i, st ->
            (entry.streamExpiresAt[i] > now).also { ok -> if (!ok) noteDropped(key, st, EXPIRED_SINCE, replace = false) }
        }
        if (live.isEmpty()) {
            memoryCache.remove(key)
            totalEvicted.incrementAndGet()
            return null
        }
        hits.incrementAndGet()
        return live
    }

    /**
     * Inspects, filters, and puts streams into the cache with safe expiration.
     */
    fun put(key: String, streams: List<StremioStream>, providerKey: String? = null) {
        if (!config.enabled || streams.isEmpty()) return

        val now = System.currentTimeMillis()
        val drops = ArrayList<Pair<StremioStream, String>>()
        val (validStreams, computedTtlMs, linkExpiry) = classifyForCache(streams, providerKey, now, drops)
        // (each put holds the whole list again: what it left out replaces what the last one left out)
        droppedLinks.remove(key)
        drops.forEach { (st, why) -> noteDropped(key, st, why, replace = false) }
        if (validStreams.isEmpty() || computedTtlMs <= 0L) return

        val expiresAt = now + computedTtlMs

        // Evict if exceeding max RAM capacity (by number of entries, or by how much they hold)
        if (memoryCache.size >= config.maxRamEntries || totalWeight() > maxWeight) {
            evictExcessEntries()
        }

        val entry = CachedStreamEntry(
            key = key,
            streams = validStreams,
            cachedAt = now,
            expiresAt = expiresAt,
            providerKey = providerKey,
            hitCount = 0L,
            streamExpiresAt = linkExpiry,
        )

        memoryCache[key] = entry
        isDirty.set(true)
    }

    /**
     * High-concurrency Single-Flight Request Deduplication:
     * If 1,000+ users request the same stream at the same second, only 1 scrape job
     * is executed. The other 999 wait and share the exact same result.
     */
    suspend fun getOrFetch(
        key: String,
        providerKey: String? = null,
        fetcher: suspend () -> List<StremioStream>
    ): List<StremioStream> = getOrFetchResult(key, providerKey) { FetchResult(fetcher()) }

    /** A fetch outcome; [cacheable] = false serves the streams without caching them (e.g. partial results). */
    class FetchResult(val streams: List<StremioStream>, val cacheable: Boolean = true)

    suspend fun getOrFetchResult(
        key: String,
        providerKey: String? = null,
        fetcher: suspend () -> FetchResult
    ): List<StremioStream> {
        if (!config.enabled) return fetcher().streams

        // 1. Fast L1 Memory lookup
        val cached = get(key)
        if (cached != null) return cached

        // 2. If single-flight is disabled, scrape directly
        if (!config.singleFlightEnabled) {
            misses.incrementAndGet()
            val fetched = fetcher()
            if (fetched.cacheable) put(key, fetched.streams, providerKey)
            return fetched.streams
        }

        // 3. Single-flight request coalescing. The shared job is time-limited on
        //    its own (callers' timeouts only stop *their* wait) and is cancelled
        //    when the last waiting request goes away. The stream aggregation keeps
        //    its providers waiting until its own hard deadline (45 s), so slow
        //    providers still finish into the cache, and nothing outlives it.
        var retried = false
        while (true) {
            var isLeader = false
            val flight = inFlight.compute(key) { _, existing ->
                if (existing != null && existing.deferred.isActive) {
                    existing
                } else {
                    isLeader = true
                    lateinit var self: Flight
                    val deferred = fetchScope.async(start = CoroutineStart.LAZY) {
                        try {
                            val result = withTimeout(MAX_FETCH_MS) { fetcher() }
                            if (result.cacheable) put(key, result.streams, providerKey)
                            result.streams
                        } finally {
                            inFlight.remove(key, self) // only our own entry, never a newer leader's
                        }
                    }
                    self = Flight(deferred)
                    self
                }
            }!!
            flight.waiters.incrementAndGet()
            flight.deferred.start()

            if (!isLeader) requestsSaved.incrementAndGet() else misses.incrementAndGet()

            try {
                return flight.deferred.await()
            } catch (e: CancellationException) {
                // Our own request was cancelled: nothing to do. Otherwise the shared search was stopped under us - the last other
                // request left in the instant between finding the search and joining it - and this request, which is still
                // waiting for an answer, used to end with that cancellation and no list. It searches once more instead.
                currentCoroutineContext().ensureActive()
                if (retried || isLeader || e is TimeoutCancellationException) throw e
                retried = true
            } finally {
                if (flight.waiters.decrementAndGet() == 0 && flight.deferred.isActive) {
                    flight.deferred.cancel()
                    inFlight.remove(key, flight)
                }
            }
        }
    }

    /**
     * Inspects every stream, strips dead/expired URLs, and calculates safe TTL.
     */
    /**
     * What to store for a fresh stream list: the list lives for the configured TTL and each
     * signed link keeps its own expiry (dropped on read once dead). A link already expired or
     * about to is left out of the cached copy (it was still served to this request).
     *
     * It used to give the WHOLE list the shortest link's lifetime — and skip caching entirely
     * when any one link was near expiry — so lists of 50–200 links from many providers (some
     * always with short tokens) expired within minutes and the next open scraped again.
     */
    private fun classifyForCache(
        streams: List<StremioStream>,
        providerKey: String?,
        now: Long,
        dropped: MutableList<Pair<StremioStream, String>>? = null,
    ): Triple<List<StremioStream>, Long, List<Long>> {
        val override = providerKey?.let { config.providerOverrides[it] }
        if (override != null && !override.enabled) return Triple(emptyList(), 0L, emptyList())
        val customTtl = override?.customTtlMinutes
        val listTtlMs = (customTtl ?: config.defaultTtlMinutes) * 60_000L
        val kept = ArrayList<StremioStream>(streams.size)
        val expiry = ArrayList<Long>(streams.size)
        for (stream in streams) {
            val url = stream.url
            // A link into an extension's own local server (127.0.0.1:port) lives only as long as this app run: it is kept in
            // memory for a while (the rest of the list is cached as usual, so a reload does not search again), is never saved
            // to disk, and is dropped when it no longer answers (see LocalRelay.isDeadLink)
            // (3 minutes at most: ReAnime / GoTaku keep only their last 10-20 streams; a list served from the cache gets fresh ones)
            if (StreamLinkClassifier.isLoopbackUrl(StreamLinkClassifier.sourceOf(url))) {
                // a link the media server already saved plays from that copy: it stays as long as the extension's token (10 minutes)
                val saved = runCatching { com.cncverse.stremiobridge.server.MediaServer.hasLocalCopy(url.orEmpty(), stream.behaviorHints?.proxyHeaders?.request.orEmpty()) }.getOrDefault(false)
                kept += stream; expiry += now + minOf(listTtlMs, if (saved) 10 * 60_000L else 3 * 60_000L); continue
            }
            if (url.isNullOrBlank()) { // infoHash / YouTube id: no link to expire
                kept += stream; expiry += now + listTtlMs; continue
            }
            val c = StreamLinkClassifier.classify(
                url = url,
                customProviderTtlMinutes = customTtl,
                defaultTtlMinutes = config.defaultTtlMinutes,
                signedSafetyBufferSeconds = config.signedSafetyBufferSeconds,
                minCacheableTtlMinutes = config.minCacheableTtlMinutes
            )
            // A signed link that runs out soon is still kept - with its own end time, and get() drops it once that has passed.
            // It used to be left out of the saved list altogether: the search had found it (the "Refresh" entry counted it),
            // but every list read from the cache came without it and no report said why.
            if (c.category == "EXPIRED_SIGNED" || c.computedTtlMs <= 0L) {
                dropped?.add(stream to (if (c.category == "EXPIRED_SIGNED") EXPIRED_AT_FIND else EXPIRED_SINCE)); continue
            }
            kept += stream
            expiry += now + minOf(c.computedTtlMs, listTtlMs)
        }
        return Triple(kept, if (kept.isEmpty()) 0L else listTtlMs, expiry)
    }

    fun filterAndClassifyStreams(
        streams: List<StremioStream>,
        providerKey: String? = null
    ): Pair<List<StremioStream>, Long> {
        val override = providerKey?.let { config.providerOverrides[it] }
        if (override != null && !override.enabled) {
            // Provider cache explicitly disabled by admin
            return Pair(emptyList(), 0L)
        }

        val customTtl = override?.customTtlMinutes
        val validList = mutableListOf<StremioStream>()
        var minComputedTtlMs = Long.MAX_VALUE

        for (stream in streams) {
            val url = stream.url
            if (url.isNullOrBlank()) {
                // InfoHash or YouTube ID: permanent
                validList.add(stream)
                val torrentTtlMs = (customTtl ?: (config.defaultTtlMinutes * 2)) * 60_000L
                minComputedTtlMs = minOf(minComputedTtlMs, torrentTtlMs)
                continue
            }

            val classification = StreamLinkClassifier.classify(
                url = url,
                customProviderTtlMinutes = customTtl,
                defaultTtlMinutes = config.defaultTtlMinutes,
                signedSafetyBufferSeconds = config.signedSafetyBufferSeconds,
                minCacheableTtlMinutes = config.minCacheableTtlMinutes
            )

            // CRITICAL: NEVER drop freshly scraped streams from playback!
            // The user must always be able to click and play what was scraped.
            validList.add(stream)

            if (!classification.isCacheable || classification.computedTtlMs <= 0L) {
                // A signed link that is expired or about to expire: caching this list
                // would hand users a dead link later — serve it now, but don't cache.
                return Pair(streams, 0L)
            }
            minComputedTtlMs = minOf(minComputedTtlMs, classification.computedTtlMs)
        }

        val effectiveTtlMs = if (validList.isEmpty()) {
            0L
        } else if (minComputedTtlMs == Long.MAX_VALUE) {
            (customTtl ?: config.defaultTtlMinutes) * 60_000L
        } else {
            minComputedTtlMs
        }

        return Pair(validList, effectiveTtlMs)
    }

    /**
     * Rough size of an entry: its links, plus a quarter per subtitle track. The limit used to be a number of entries only, but
     * an entry is anything from one link to a 500-link list with hundreds of subtitles, so 3,000 entries could be several
     * hundred MB. The budget follows the memory the app may use (about an eighth of it, at ~2.5 KB a link).
     */
    private fun weightOf(e: CachedStreamEntry): Long = e.streams.sumOf { 1L + (it.subtitles?.size ?: 0) / 4 }
    private fun totalWeight(): Long = memoryCache.values.sumOf { weightOf(it) }
    private val maxWeight: Long by lazy { (Runtime.getRuntime().maxMemory() / 8 / 2_500).coerceIn(8_000L, 120_000L) }

    private fun evictExcessEntries() {
        val now = System.currentTimeMillis()
        var removed = 0

        // Pass 1: Remove all expired
        val iter = memoryCache.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (now > entry.expiresAt) {
                iter.remove()
                removed++
            }
        }

        // Pass 2: if still at the limit, evict the oldest down to 80% of it (also shrinks an oversized
        // cache restored from disk or left by a lowered limit, in one go)
        if (memoryCache.size >= config.maxRamEntries) {
            val sorted = memoryCache.entries.sortedBy { it.value.cachedAt }
            val toRemove = (memoryCache.size - (config.maxRamEntries * 0.8).toInt()).coerceAtLeast(1)
            for (i in 0 until toRemove) {
                if (i < sorted.size) {
                    memoryCache.remove(sorted[i].key)
                    removed++
                }
            }
        }

        // Pass 3: still holding too much: the oldest go until it is back at 80% of the budget
        var weight = totalWeight()
        if (weight > maxWeight) {
            for (en in memoryCache.entries.sortedBy { it.value.cachedAt }) {
                if (weight <= maxWeight * 8 / 10) break
                if (memoryCache.remove(en.key) != null) { weight -= weightOf(en.value); removed++ }
            }
        }

        totalEvicted.addAndGet(removed.toLong())
        isDirty.set(true)
    }

    /** The device is short of memory: expired entries go, and when it is critical the older half of the rest as well. */
    fun trimMemory(critical: Boolean) {
        purgeExpired()
        if (critical) {
            val byAge = memoryCache.entries.sortedBy { it.value.cachedAt }
            byAge.take(byAge.size / 2).forEach { memoryCache.remove(it.key) }
            isDirty.set(true)
        }
    }

    fun purgeExpired(): Int {
        val now = System.currentTimeMillis()
        var purged = 0
        val iter = memoryCache.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (now > entry.expiresAt) {
                iter.remove()
                purged++
            }
        }
        if (purged > 0) {
            totalEvicted.addAndGet(purged.toLong())
            lastPurgeTimestamp.set(now)
            isDirty.set(true)
            ServerState.info("[CACHE] Purged $purged expired stream entries from RAM.")
        }
        return purged
    }

    /** Removes the saved lists whose key starts with [prefix] (and stops a search that is still filling them). Returns how many were removed. */
    // ── Links a saved list lost, per cache key: shown in the search report (History) with the reason ──
    const val EXPIRED_AT_FIND = "The site's link had already expired when it was found"
    const val EXPIRED_SINCE = "The site's link expired after it was found (use Refresh to search again)"
    private val droppedLinks = ConcurrentHashMap<String, java.util.LinkedHashMap<String, Pair<StremioStream, String>>>()

    private fun noteDropped(key: String, st: StremioStream, why: String, replace: Boolean) {
        if (droppedLinks.size > 300) droppedLinks.clear()
        val m = droppedLinks.getOrPut(key) { java.util.LinkedHashMap() }
        synchronized(m) {
            if (m.size >= 500) return
            val k = st.url ?: st.infoHash ?: st.hashCode().toString()
            if (replace || !m.containsKey(k)) m[k] = st to why
        }
    }

    /** Links that saved lists under [keyPrefix] left out, with the reason. */
    fun droppedFor(keyPrefix: String): List<Pair<StremioStream, String>> =
        droppedLinks.entries.filter { it.key.startsWith(keyPrefix) }.flatMap { e -> synchronized(e.value) { e.value.values.toList() } }

    fun invalidatePrefix(prefix: String): Int {
        droppedLinks.keys.removeIf { it.startsWith(prefix) }
        var n = 0
        for (k in memoryCache.keys.toList()) if (k.startsWith(prefix) && memoryCache.remove(k) != null) n++
        for (k in inFlight.keys.toList()) if (k.startsWith(prefix)) inFlight.remove(k)
        if (n > 0) isDirty.set(true)
        return n
    }

    fun clearAll() {
        droppedLinks.clear()
        memoryCache.clear()
        inFlight.clear()
        dataFile?.delete()
        isDirty.set(false)
        ServerState.info("[CACHE] Flushed all stream caches.")
    }

    fun inspectLink(url: String): LinkClassificationResult {
        return StreamLinkClassifier.classify(
            url = url,
            defaultTtlMinutes = config.defaultTtlMinutes,
            signedSafetyBufferSeconds = config.signedSafetyBufferSeconds,
            minCacheableTtlMinutes = config.minCacheableTtlMinutes
        )
    }

    fun getStats(): StreamCacheStats {
        val h = hits.get()
        val m = misses.get()
        val total = h + m
        val rate = if (total == 0L) 0.0 else (h.toDouble() / total.toDouble()) * 100.0

        return StreamCacheStats(
            enabled = config.enabled,
            singleFlightEnabled = config.singleFlightEnabled,
            hits = h,
            misses = m,
            requestsSaved = requestsSaved.get(),
            hitRate = (rate * 10.0).toLong() / 10.0,
            activeRamEntries = memoryCache.size,
            totalEvicted = totalEvicted.get(),
            defaultTtlMinutes = config.defaultTtlMinutes,
            maxRamEntries = config.maxRamEntries,
            lastPurgeTime = lastPurgeTimestamp.get()
        )
    }

    fun shutdown() {
        cleanupJob?.cancel()
        persistenceJob?.cancel()
        if (isDirty.get()) {
            saveToDiskNow()
        }
    }
}
