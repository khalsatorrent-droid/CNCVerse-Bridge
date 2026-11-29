package com.cncverse.stremiobridge.state

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.asContextElement

/** User-facing health of an extension. */
object HealthStatus {
    const val WORKING = "working"
    /** Produces streams only through a geo proxy. */
    const val PROXY = "proxy"
    /** Probed directly and through a proxy, no links either way, and no success since. */
    const val DEAD = "dead"
    const val UNKNOWN = "unknown"
}

@Serializable
data class PluginStreamHealth(
    val internalName: String,
    val pluginName: String,
    val iconUrl: String? = null,
    val totalRequests: Int = 0,
    val successRequests: Int = 0,
    val totalStreams: Int = 0,
    val lastStreamCount: Int = 0,
    val lastSuccessTime: Long = 0L,
    val lastTestedTime: Long = 0L,
    val lastError: String? = null,
    val enabled: Boolean = true,
    val status: String = HealthStatus.UNKNOWN,
    val firstSeen: Long = 0L,
    val lastProbeTime: Long = 0L,
    val lastDirectProbeStreams: Int = -1,
    val lastProxyProbeStreams: Int = -1,
    val lastProxyCountry: String? = null,
    val lastProbeNote: String? = null,
)

/** On-disk form of one [StreamTracker.Stat]. */
@Serializable
internal data class StatRecord(
    val internalName: String,
    val pluginName: String,
    val totalRequests: Int = 0,
    val successRequests: Int = 0,
    val totalStreams: Int = 0,
    val lastStreamCount: Int = 0,
    val lastSuccessTime: Long = 0L,
    val lastTestedTime: Long = 0L,
    val lastError: String? = null,
    val firstSeen: Long = 0L,
    val lastProbeTime: Long = 0L,
    val lastDirectProbeStreams: Int = -1,
    val lastProxyProbeStreams: Int = -1,
    val lastProxyCountry: String? = null,
    val lastProbeNote: String? = null,
    val lastProxySuccessTime: Long = 0L,
    val totalMs: Long = 0L,
    val timedRequests: Int = 0,
    val noMatch: Int = 0,
    val searchMs: Long = 0L, val searchN: Int = 0, val loadMs: Long = 0L, val loadN: Int = 0, val linksMs: Long = 0L, val linksN: Int = 0,
    val lastSearchMs: Long = -1L, val lastLoadMs: Long = -1L, val lastLinksMs: Long = -1L,
    val answers: Int = 0, val soleSource: Int = 0, val firstPick: Int = 0, val lastSoleTime: Long = 0L,
    val linksFound: Int = 0, val linksShown: Int = 0, val linksDuplicate: Int = 0, val linksFiltered: Int = 0,
)

object StreamTracker {
    class Stat(
        val internalName: String,
        @Volatile var pluginName: String
    ) {
        var totalRequests: Int = 0
        var successRequests: Int = 0
        var totalStreams: Int = 0
        var lastStreamCount: Int = 0
        var lastSuccessTime: Long = 0L
        var lastTestedTime: Long = 0L
        var lastError: String? = null
        var firstSeen: Long = currentTimeMillis()
        /** Latest health probe (direct + proxy) — the "tried everything" evidence for DEAD. */
        var lastProbeTime: Long = 0L
        var lastDirectProbeStreams: Int = -1
        var lastProxyProbeStreams: Int = -1
        var lastProxyCountry: String? = null
        var lastProbeNote: String? = null
        /** Last time links came only through the proxy. */
        var lastProxySuccessTime: Long = 0L
        /** Time the extension took to answer for links, summed over [timedRequests] answers. */
        var totalMs: Long = 0L
        var timedRequests: Int = 0
        /** Requests where the title (or episode) was simply not in this extension's catalog: not counted against it in the report card. */
        var noMatch: Int = 0
        fun avgMs(): Long = if (timedRequests > 0) totalMs / timedRequests else -1L
        /** Time of each step (search the site, open the title's page, get the links): sum, count and the latest one. */
        var searchMs: Long = 0L; var searchN: Int = 0; var lastSearchMs: Long = -1L
        var loadMs: Long = 0L; var loadN: Int = 0; var lastLoadMs: Long = -1L
        var linksMs: Long = 0L; var linksN: Int = 0; var lastLinksMs: Long = -1L
        fun avgSearchMs(): Long = if (searchN > 0) searchMs / searchN else -1L
        fun avgLoadMs(): Long = if (loadN > 0) loadMs / loadN else -1L
        fun avgLinksMs(): Long = if (linksN > 0) linksMs / linksN else -1L
        /**
         * What it added to the answers sent: [answers] = answers its links were in, [soleSource] = of those, answers where no
         * other extension had a link (without it there was nothing to play), [firstPick] = its link was the first one in the list.
         * Of its links: found, sent, dropped as the same address as another link, hidden by the stream settings.
         */
        var answers: Int = 0; var soleSource: Int = 0; var firstPick: Int = 0; var lastSoleTime: Long = 0L
        var linksFound: Int = 0; var linksShown: Int = 0; var linksDuplicate: Int = 0; var linksFiltered: Int = 0

        /**
         * - WORKING: links within the last [WORKING_WINDOW_MS], or the latest probe found links directly
         * - PROXY:   the latest probe found links only through the proxy
         * - DEAD:    the latest probe found nothing (direct and, when possible, proxy) and nothing since
         * - UNKNOWN: never probed and no recent links
         */
        fun status(now: Long = currentTimeMillis()): String {
            if (lastProbeTime > 0 && lastSuccessTime <= lastProbeTime) {
                if (lastDirectProbeStreams > 0) return HealthStatus.WORKING
                if (lastProxyProbeStreams > 0) return HealthStatus.PROXY
                // -2: a proxy run was needed but no proxy was available — not proven dead
                if (lastDirectProbeStreams == 0 && lastProxyProbeStreams != -2) return HealthStatus.DEAD
            }
            if (lastSuccessTime > 0 && now - lastSuccessTime < WORKING_WINDOW_MS) {
                return if (lastProxySuccessTime >= lastSuccessTime && lastProxySuccessTime > 0) HealthStatus.PROXY else HealthStatus.WORKING
            }
            if (lastProbeTime > 0 && lastProxyProbeStreams > 0) return HealthStatus.PROXY
            return HealthStatus.UNKNOWN
        }

        fun toHealth(enabled: Boolean, iconUrl: String? = null): PluginStreamHealth {
            return PluginStreamHealth(
                internalName = internalName,
                pluginName = pluginName,
                iconUrl = iconUrl,
                totalRequests = totalRequests,
                successRequests = successRequests,
                totalStreams = totalStreams,
                lastStreamCount = lastStreamCount,
                lastSuccessTime = lastSuccessTime,
                lastTestedTime = lastTestedTime,
                lastError = lastError,
                enabled = enabled,
                status = status(),
                firstSeen = firstSeen,
                lastProbeTime = lastProbeTime,
                lastDirectProbeStreams = lastDirectProbeStreams,
                lastProxyProbeStreams = lastProxyProbeStreams,
                lastProxyCountry = lastProxyCountry,
                lastProbeNote = lastProbeNote,
            )
        }

        internal fun toRecord() = StatRecord(
            internalName, pluginName, totalRequests, successRequests, totalStreams, lastStreamCount,
            lastSuccessTime, lastTestedTime, lastError, firstSeen, lastProbeTime, lastDirectProbeStreams,
            lastProxyProbeStreams, lastProxyCountry, lastProbeNote, lastProxySuccessTime,
            totalMs, timedRequests, noMatch,
            searchMs, searchN, loadMs, loadN, linksMs, linksN, lastSearchMs, lastLoadMs, lastLinksMs,
            answers, soleSource, firstPick, lastSoleTime, linksFound, linksShown, linksDuplicate, linksFiltered,
        )
    }

    /** Links within this window count as "working" without a probe. */
    const val WORKING_WINDOW_MS = 3L * 24 * 60 * 60 * 1000

    private val stats = ConcurrentHashMap<String, Stat>()

    private var file: File? = null
    @Volatile private var dirty = false
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** Set by the geo router: true when the current request ran through a proxy for this plugin. */
    @Volatile var proxiedNow: ((pluginInternalName: String) -> Boolean)? = null

    private fun recordSingle(key: String, pluginName: String, streamCount: Int, error: String?, viaProxy: Boolean, noMatch: Boolean = false) {
        val s = stats.computeIfAbsent(key) { Stat(key, pluginName) }
        s.pluginName = pluginName
        synchronized(s) {
            s.totalRequests++
            if (noMatch && streamCount == 0) s.noMatch++
            s.lastTestedTime = currentTimeMillis()
            s.lastStreamCount = streamCount
            s.lastError = error
            if (streamCount > 0) {
                s.successRequests++
                s.totalStreams += streamCount
                s.lastSuccessTime = s.lastTestedTime
                if (viaProxy) s.lastProxySuccessTime = s.lastSuccessTime
                s.lastError = null
            }
        }
        dirty = true
    }

    /**
     * The outcomes of one request for each extension, recorded once when the request is done ([flush]). One request used to be
     * counted once per path it took (its own id, the other id, each Kitsu entry): an extension that found links one way and
     * nothing the other way was asked "twice" with one success, which halved its hit rate on the report card.
     */
    class Batch {
        internal class Outcome(val plugin: String, val api: String, var name: String) {
            var streams = 0; var failed = false; var noMatch = false; var error: String? = null; var proxy = false
        }
        internal val outcomes = LinkedHashMap<String, Outcome>()
    }

    private val currentBatch = ThreadLocal<Batch?>()

    /** Coroutine context that sends [record] calls of this request into [b]. */
    fun batchElement(b: Batch): kotlin.coroutines.CoroutineContext = currentBatch.asContextElement(b)

    /** Records each extension's outcome of the request once: links if any path found some, else a failure, else "not there". */
    fun flush(b: Batch) {
        val list = synchronized(b) { b.outcomes.values.toList().also { b.outcomes.clear() } }
        for (o in list) {
            val (count, err, nm) = when {
                o.streams > 0 -> Triple(o.streams, null, false)
                o.failed -> Triple(0, o.error, false)
                else -> Triple(0, o.error, o.noMatch)
            }
            recordSingle(o.plugin, o.name, count, err, o.proxy && count > 0, nm)
            if (o.api.isNotBlank() && o.api != o.plugin) recordSingle(o.api, o.name, count, err, o.proxy && count > 0, nm)
        }
    }

    fun record(
        pluginInternalName: String,
        internalName: String,
        pluginName: String,
        streamCount: Int,
        error: String? = null,
        noMatch: Boolean = false,
    ) {
        val viaProxy = streamCount > 0 && runCatching { proxiedNow?.invoke(pluginInternalName) }.getOrNull() == true
        val batch = currentBatch.get()
        if (batch != null) {
            synchronized(batch) {
                val o = batch.outcomes.getOrPut("$pluginInternalName\u0000$internalName") { Batch.Outcome(pluginInternalName, internalName, pluginName) }
                o.name = pluginName
                o.streams += streamCount
                if (viaProxy) o.proxy = true
                if (streamCount == 0) {
                    if (noMatch) o.noMatch = true else { o.failed = true; o.error = error ?: o.error }
                    if (o.error == null) o.error = error
                }
            }
            return
        }
        recordSingle(pluginInternalName, pluginName, streamCount, error, viaProxy, noMatch)
        if (internalName.isNotBlank() && internalName != pluginInternalName) {
            recordSingle(internalName, pluginName, streamCount, error, viaProxy, noMatch)
        }
    }

    /** How long an extension took to answer for links (feeds the report card). */
    fun recordTime(pluginInternalName: String, internalName: String, ms: Long, pluginName: String? = null) {
        for (key in setOf(pluginInternalName, internalName).filter { it.isNotBlank() }) {
            val s = stats.computeIfAbsent(key) { Stat(key, pluginName ?: key) }
            synchronized(s) { s.totalMs += ms.coerceIn(0L, 120_000L); s.timedRequests++ }
        }
        dirty = true
    }

    /** How long one step of an extension took: "search", "load" (the title's page) or "links". Only real calls (not cached answers). */
    fun recordStep(pluginInternalName: String, internalName: String, pluginName: String, step: String, ms: Long) {
        val v = ms.coerceIn(0L, 300_000L)
        for (key in setOf(pluginInternalName, internalName).filter { it.isNotBlank() }) {
            val s = stats.computeIfAbsent(key) { Stat(key, pluginName) }
            synchronized(s) {
                when (step) {
                    "search" -> { s.searchMs += v; s.searchN++; s.lastSearchMs = v }
                    "load" -> { s.loadMs += v; s.loadN++; s.lastLoadMs = v }
                    else -> { s.linksMs += v; s.linksN++; s.lastLinksMs = v }
                }
            }
        }
        dirty = true
    }

    /** One answer sent: what this extension's links did in it (see [Stat.answers]). */
    fun recordContribution(
        pluginInternalName: String, internalName: String, pluginName: String,
        found: Int, shown: Int, duplicate: Int, filtered: Int, sole: Boolean, first: Boolean,
    ) {
        val now = currentTimeMillis()
        for (key in setOf(pluginInternalName, internalName).filter { it.isNotBlank() }) {
            val s = stats.computeIfAbsent(key) { Stat(key, pluginName) }
            synchronized(s) {
                s.linksFound += found; s.linksShown += shown; s.linksDuplicate += duplicate; s.linksFiltered += filtered
                if (shown > 0) s.answers++
                if (sole) { s.soleSource++; s.lastSoleTime = now }
                if (first) s.firstPick++
            }
        }
        dirty = true
    }

    fun record(internalName: String, pluginName: String, streamCount: Int, error: String? = null) {
        recordSingle(internalName, pluginName, streamCount, error, false)
        if (internalName.contains("_")) {
            val prefix = internalName.substringBefore("_")
            if (prefix.isNotBlank()) {
                recordSingle(prefix, pluginName, streamCount, error, false)
            }
        }
    }

    /**
     * Stores a health probe outcome for an API and its plugin. [proxyStreams]
     * is -1 when no proxy run was possible (no country / pool).
     */
    fun recordProbe(
        pluginInternalName: String,
        internalName: String,
        pluginName: String,
        directStreams: Int,
        proxyStreams: Int,
        proxyCountry: String?,
        note: String?,
    ) {
        val now = currentTimeMillis()
        for (key in setOf(pluginInternalName, internalName).filter { it.isNotBlank() }) {
            val s = stats.computeIfAbsent(key) { Stat(key, pluginName) }
            synchronized(s) {
                if (key == pluginInternalName && internalName != pluginInternalName && s.lastProbeTime >= now - 60_000) {
                    // Several APIs of one plugin: the plugin keeps the best result of this sweep
                    s.lastDirectProbeStreams = maxOf(s.lastDirectProbeStreams, directStreams)
                    // Links anywhere win; otherwise an inconclusive API (-2) keeps the plugin from being DEAD
                    val a = s.lastProxyProbeStreams
                    s.lastProxyProbeStreams = when {
                        a > 0 || proxyStreams > 0 -> maxOf(a, proxyStreams)
                        a == -2 || proxyStreams == -2 -> -2
                        else -> maxOf(a, proxyStreams)
                    }
                    if (proxyCountry != null) s.lastProxyCountry = proxyCountry
                    if (directStreams > 0 || proxyStreams > 0) s.lastProbeNote = note
                } else {
                    s.lastDirectProbeStreams = directStreams
                    s.lastProxyProbeStreams = proxyStreams
                    s.lastProxyCountry = proxyCountry
                    s.lastProbeNote = note
                }
                s.lastProbeTime = now
                s.lastTestedTime = now
            }
        }
        dirty = true
    }

    /**
     * The numbers for one extension. Requests are recorded under the API's own name ("Plugin_source") and, where the
     * platform says so, under the bare plugin name too; "Plugin" alone may only be the empty entry made when the
     * extension was first seen, so an empty exact entry never hides the real numbers.
     */
    private fun find(internalName: String): Stat? {
        val exact = stats[internalName]
        if (exact != null && (exact.totalRequests > 0 || exact.lastProbeTime > 0)) return exact
        val sub = stats.entries.filter { it.key.startsWith("${internalName}_") }.map { it.value }
        return sub.filter { it.totalRequests > 0 || it.lastProbeTime > 0 }.maxByOrNull { it.lastTestedTime }
            ?: exact
            ?: sub.firstOrNull()
            ?: stats.entries.find { internalName.startsWith("${it.key}_") }?.value
    }

    /** All the sources of one extension added up (a single extension can carry several APIs). */
    fun totalsOf(internalName: String): Stat? {
        val exact = stats[internalName]
        val sub = stats.entries.filter { it.key.startsWith("${internalName}_") }.map { it.value }
        // Recorded under both the plugin and each source name: the plugin's own entry already has the total
        if (exact != null && exact.totalRequests > 0) return exact
        val used = sub.filter { it.totalRequests > 0 }
        if (used.isEmpty()) return exact ?: sub.firstOrNull()
        if (used.size == 1) return used[0]
        return Stat(internalName, used[0].pluginName).also { t ->
            for (u in used) synchronized(u) {
                t.totalRequests += u.totalRequests; t.successRequests += u.successRequests
                t.totalStreams += u.totalStreams; t.noMatch += u.noMatch
                t.totalMs += u.totalMs; t.timedRequests += u.timedRequests
                t.searchMs += u.searchMs; t.searchN += u.searchN; t.loadMs += u.loadMs; t.loadN += u.loadN; t.linksMs += u.linksMs; t.linksN += u.linksN
                t.answers += u.answers; t.soleSource += u.soleSource; t.firstPick += u.firstPick; t.lastSoleTime = maxOf(t.lastSoleTime, u.lastSoleTime)
                t.linksFound += u.linksFound; t.linksShown += u.linksShown; t.linksDuplicate += u.linksDuplicate; t.linksFiltered += u.linksFiltered
                if (u.lastTestedTime >= t.lastTestedTime) { t.lastSearchMs = u.lastSearchMs; t.lastLoadMs = u.lastLoadMs; t.lastLinksMs = u.lastLinksMs }
                if (u.lastSuccessTime > t.lastSuccessTime) t.lastSuccessTime = u.lastSuccessTime
                if (u.lastTestedTime > t.lastTestedTime) { t.lastTestedTime = u.lastTestedTime; t.lastError = u.lastError }
            }
        }
    }

    /** The report card's letter for [st]: A (gives links nearly always, quickly) to F; "?" while it has been asked fewer than 3 times. */
    fun gradeOf(st: Stat?): String {
        val asked = ((st?.totalRequests ?: 0) - (st?.noMatch ?: 0)).coerceAtLeast(0)
        val pct = if (asked > 0) (st?.successRequests ?: 0) * 100 / asked else 0
        val avgMs = st?.avgMs() ?: -1L
        return when {
            asked < 3 -> "?"
            pct >= 80 && (avgMs < 0 || avgMs < 8_000) -> "A"
            pct >= 60 -> "B"
            pct >= 35 -> "C"
            pct >= 10 -> "D"
            else -> "F"
        }
    }

    /**
     * Where an extension stands in a search: best first = report card order (grade A..C, then not yet graded, then D, F; inside
     * a grade the higher hit rate, then the faster one). Smaller = earlier.
     */
    fun searchOrderKey(pluginInternalName: String): Long {
        val st = totalsOf(pluginInternalName)
        val tier = when (gradeOf(st)) { "A" -> 0; "B" -> 1; "C" -> 2; "?" -> 3; "D" -> 4; else -> 5 }
        val asked = ((st?.totalRequests ?: 0) - (st?.noMatch ?: 0)).coerceAtLeast(0)
        val pct = if (asked > 0) (st?.successRequests ?: 0) * 100 / asked else 0
        val ms = (st?.avgMs() ?: -1L).let { if (it < 0) 99_999L else it.coerceAtMost(99_999L) }
        return tier * 100_000_000L + (100 - pct) * 100_000L + ms
    }

    fun getHealth(internalName: String, pluginName: String, enabled: Boolean, iconUrl: String? = null): PluginStreamHealth {
        return find(internalName)?.toHealth(enabled, iconUrl) ?: PluginStreamHealth(
            internalName = internalName,
            pluginName = pluginName,
            iconUrl = iconUrl,
            enabled = enabled
        )
    }

    fun statusOf(internalName: String): String = find(internalName)?.status() ?: HealthStatus.UNKNOWN

    fun statOf(internalName: String): Stat? = find(internalName)

    /** Starts the "installed since" clock for plugins seen for the first time. */
    fun ensureSeen(internalName: String, pluginName: String) {
        if (stats.containsKey(internalName)) return
        stats.computeIfAbsent(internalName) { Stat(internalName, pluginName) }
        dirty = true
    }

    fun forget(internalNames: Collection<String>) {
        internalNames.forEach { n -> stats.keys.removeIf { it == n || it.startsWith("${n}_") } }
        dirty = true
    }

    fun getAllHealth(): Map<String, Stat> = stats

    /** Starts the report card over: asks, hits, speed and last-success are zeroed; health probes and first-seen dates stay. */
    fun resetCounts() {
        for (s in stats.values) synchronized(s) {
            s.totalRequests = 0; s.successRequests = 0; s.totalStreams = 0; s.noMatch = 0
            s.totalMs = 0; s.timedRequests = 0; s.lastStreamCount = 0
            s.searchMs = 0; s.searchN = 0; s.loadMs = 0; s.loadN = 0; s.linksMs = 0; s.linksN = 0
            s.lastSearchMs = -1; s.lastLoadMs = -1; s.lastLinksMs = -1
            s.lastSuccessTime = 0; s.lastProxySuccessTime = 0; s.lastError = null
            s.answers = 0; s.soleSource = 0; s.firstPick = 0; s.lastSoleTime = 0
            s.linksFound = 0; s.linksShown = 0; s.linksDuplicate = 0; s.linksFiltered = 0
        }
        dirty = true
        saveIfDirty()
    }

    fun clear() {
        stats.clear()
        dirty = true
    }

    // ── Persistence (stream_health.json) ─────────────────────────────────────

    fun init(cacheDir: String) {
        val f = File(cacheDir, "stream_health.json")
        if (file != null) return
        file = f
        if (f.exists()) runCatching {
            json.decodeFromString<List<StatRecord>>(f.readText()).forEach { r ->
                stats[r.internalName] = Stat(r.internalName, r.pluginName).apply {
                    totalRequests = r.totalRequests; successRequests = r.successRequests
                    totalStreams = r.totalStreams; lastStreamCount = r.lastStreamCount
                    lastSuccessTime = r.lastSuccessTime; lastTestedTime = r.lastTestedTime
                    lastError = r.lastError; firstSeen = if (r.firstSeen > 0) r.firstSeen else currentTimeMillis()
                    lastProbeTime = r.lastProbeTime; lastDirectProbeStreams = r.lastDirectProbeStreams
                    lastProxyProbeStreams = r.lastProxyProbeStreams; lastProxyCountry = r.lastProxyCountry
                    lastProbeNote = r.lastProbeNote; lastProxySuccessTime = r.lastProxySuccessTime
                    totalMs = r.totalMs; timedRequests = r.timedRequests; noMatch = r.noMatch
                    searchMs = r.searchMs; searchN = r.searchN; loadMs = r.loadMs; loadN = r.loadN; linksMs = r.linksMs; linksN = r.linksN
                    lastSearchMs = r.lastSearchMs; lastLoadMs = r.lastLoadMs; lastLinksMs = r.lastLinksMs
                    answers = r.answers; soleSource = r.soleSource; firstPick = r.firstPick; lastSoleTime = r.lastSoleTime
                    linksFound = r.linksFound; linksShown = r.linksShown; linksDuplicate = r.linksDuplicate; linksFiltered = r.linksFiltered
                }
            }
        }.onFailure { ServerState.warn("Could not read stream_health.json: ${it.message}") }
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { saveNow() } })
        // Android ends the app without running shutdown hooks: the counts were only written on Reset, so everything the report
        // card had learnt since was lost when the app was closed or killed, and it seemed never to update. Saved every 30 s now.
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "stream-health-saver").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ runCatching { saveIfDirty() } }, 30, 30, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Writes if anything changed (called periodically and on shutdown). */
    fun saveIfDirty() { if (dirty) saveNow() }

    @Synchronized
    fun saveNow() {
        val f = file ?: return
        dirty = false
        val records = stats.values.map { s -> synchronized(s) { s.toRecord() } }
        runCatching {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(json.encodeToString(records))
            java.nio.file.Files.move(
                tmp.toPath(), f.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        }.onFailure {
            dirty = true // not written: the next round tries again (it used to be given up until something else changed)
            ServerState.warn("Could not save stream_health.json: ${it.message}")
        }
    }
}
