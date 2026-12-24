package com.cncverse.stremiobridge.network

import com.cncverse.stremiobridge.repo.getExtensionSetting
import com.cncverse.stremiobridge.repo.setExtensionSetting
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A public DNS-over-HTTPS resolver. [bootstrap] are its fixed IPs, so reaching it needs no DNS of its own. */
data class DohProvider(val id: String, val name: String, val url: String, val bootstrap: List<String>, val note: String)

object DohProviders {
    val ALL: List<DohProvider> = listOf(
        DohProvider("cloudflare", "Cloudflare", "https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1"), "Fast, no filtering"),
        DohProvider("cloudflare-security", "Cloudflare Security", "https://security.cloudflare-dns.com/dns-query", listOf("1.1.1.2", "1.0.0.2"), "Blocks malware"),
        DohProvider("cloudflare-family", "Cloudflare Family", "https://family.cloudflare-dns.com/dns-query", listOf("1.1.1.3", "1.0.0.3"), "Blocks malware and adult sites"),
        DohProvider("google", "Google", "https://dns.google/dns-query", listOf("8.8.8.8", "8.8.4.4"), "Fast, no filtering"),
        DohProvider("quad9", "Quad9", "https://dns.quad9.net/dns-query", listOf("9.9.9.9", "149.112.112.112"), "Blocks malware, privacy focused"),
        DohProvider("quad9-unfiltered", "Quad9 (unfiltered)", "https://dns10.quad9.net/dns-query", listOf("9.9.9.10", "149.112.112.10"), "No blocking"),
        DohProvider("adguard", "AdGuard", "https://dns.adguard-dns.com/dns-query", listOf("94.140.14.14", "94.140.15.15"), "Blocks ads and trackers"),
        DohProvider("adguard-unfiltered", "AdGuard (unfiltered)", "https://unfiltered.adguard-dns.com/dns-query", listOf("94.140.14.140", "94.140.14.141"), "No blocking"),
        DohProvider("adguard-family", "AdGuard Family", "https://family.adguard-dns.com/dns-query", listOf("94.140.14.15", "94.140.15.16"), "Ads, trackers and adult sites"),
        DohProvider("opendns", "OpenDNS", "https://doh.opendns.com/dns-query", listOf("208.67.222.222", "208.67.220.220"), "Cisco, light filtering"),
        DohProvider("nextdns", "NextDNS", "https://dns.nextdns.io/dns-query", emptyList(), "Customisable (use Custom with your own ID URL)"),
        DohProvider("cleanbrowsing", "CleanBrowsing (security)", "https://doh.cleanbrowsing.org/doh/security-filter/", emptyList(), "Blocks malware and phishing"),
        DohProvider("mullvad", "Mullvad", "https://dns.mullvad.net/dns-query", listOf("194.242.2.2"), "No logging, no filtering"),
        DohProvider("dnssb", "DNS.SB", "https://doh.dns.sb/dns-query", listOf("185.222.222.222", "45.11.45.11"), "No logging, no filtering"),
        DohProvider("controld", "Control D (free)", "https://freedns.controld.com/p0", listOf("76.76.2.0", "76.76.10.0"), "No filtering"),
        DohProvider("libredns", "LibreDNS", "https://doh.libredns.gr/dns-query", listOf("116.202.176.26"), "No logging, no filtering"),
    )
    const val CUSTOM = "custom"
    fun byId(id: String): DohProvider? = ALL.firstOrNull { it.id == id }
}

/** What the user chose in Settings > DNS over HTTPS. */
data class DohSettings(
    val enabled: Boolean = false,
    val providerId: String = "cloudflare",
    /** Used when [providerId] is "custom": a full https://host/path DoH address. */
    val customUrl: String = "",
    /** Optional IPs for the custom resolver (comma separated), so its name needs no lookup. */
    val customBootstrap: String = "",
    /** When the resolver cannot be reached the normal DNS answers instead of the request failing. */
    val fallbackToSystem: Boolean = true,
) {
    fun provider(): DohProvider? =
        if (providerId == DohProviders.CUSTOM) {
            customUrl.trim().takeIf { it.startsWith("https://", true) }?.let {
                DohProvider(DohProviders.CUSTOM, "Custom", it, customBootstrap.split(',', ' ', ';').map { s -> s.trim() }.filter { s -> s.isNotEmpty() }, "")
            }
        } else DohProviders.byId(providerId) ?: DohProviders.ALL.first()
}

object DohConfig {
    private const val KEY = "doh_settings_v1"
    @Volatile private var cur: DohSettings? = null

    val settings: DohSettings
        get() {
            cur?.let { return it }
            val s = load() ?: return DohSettings()
            cur = s
            announce(s)
            return s
        }

    /** Read again from storage (server start): settings saved before the store was ready are picked up. */
    fun reload() { cur = null; settings }

    private fun announce(s: DohSettings) {
        val p = s.provider()
        if (s.enabled && p != null) com.cncverse.stremiobridge.state.ServerState.info("DNS over HTTPS is ON: every lookup goes to ${p.name} (${p.url})")
    }

    val enabled: Boolean get() = settings.let { it.enabled && it.provider() != null }

    fun update(s: DohSettings) {
        cur = s
        announce(s)
        runCatching { setExtensionSetting(KEY, "doh1;" + listOf(if (s.enabled) "1" else "0", s.providerId, if (s.fallbackToSystem) "1" else "0", s.customUrl, s.customBootstrap).joinToString(";") { URLEncoder.encode(it, "UTF-8") }) }
        DohResolver.reset()
    }

    /** The saved settings; null when the settings store could not be read yet (then nothing is remembered and the next lookup asks again). */
    private fun load(): DohSettings? = runCatching {
        val raw = getExtensionSetting(KEY)?.takeIf { it.startsWith("doh1;") } ?: return@runCatching DohSettings()
        val p = raw.removePrefix("doh1;").split(';').map { URLDecoder.decode(it, "UTF-8") }
        DohSettings(enabled = p.getOrNull(0) == "1", providerId = p.getOrNull(1)?.ifBlank { null } ?: "cloudflare", fallbackToSystem = p.getOrNull(2) != "0", customUrl = p.getOrNull(3).orEmpty(), customBootstrap = p.getOrNull(4).orEmpty())
    }.getOrNull()
}

/** DNS over HTTPS (RFC 8484, binary DNS messages) for every lookup while the setting is on. */
object DohResolver {
    private class Entry(val addrs: List<InetAddress>, val until: Long)
    private val cache = ConcurrentHashMap<String, Entry>()

    private val logged: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var lastError: String? = null

    fun reset() { cache.clear(); logged.clear(); downUntil = 0L }

    /**
     * The resolver did not answer at all (blocked, offline): it is left alone until this time. Without it every lookup of every
     * request first waited for two questions to time out (up to 18 seconds) before the normal DNS was asked - with the resolver
     * down, the whole app crawled.
     */
    @Volatile private var downUntil = 0L
    /** Set by [query]: both questions failed to get any answer from the resolver (not "no such name"). */
    private val unreachable = ThreadLocal<Boolean>()

    /** For the settings card's Test button: asks [s]'s resolver for [host] directly (no cache, no fallback). */
    fun test(s: DohSettings, host: String = "example.com"): String {
        val p = s.provider() ?: return "Not a valid https:// DoH address"
        val t0 = System.currentTimeMillis()
        return try {
            val r = query(p, host, remember = false)
            val ms = System.currentTimeMillis() - t0
            if (r.isEmpty()) "${p.name} gave no answer for $host" + (lastError?.let { " ($it)" } ?: "") else "${p.name}: $host -> ${r.take(3).joinToString(", ") { it.hostAddress ?: "?" }} ($ms ms)"
        } catch (e: Exception) { "${p.name} failed: ${e.message ?: e.javaClass.simpleName}" }
    }

    private fun bootstrapDns(p: DohProvider): Dns {
        val providerHost = p.url.substringAfter("://").substringBefore('/').substringBefore(':')
        return object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                // IP literals: no lookup happens
                if (p.bootstrap.isNotEmpty() && hostname.equals(providerHost, true)) p.bootstrap.map { InetAddress.getByName(it) }
                else Dns.SYSTEM.lookup(hostname)
        }
    }

    private val clients = ConcurrentHashMap<String, okhttp3.OkHttpClient>()
    private fun clientFor(p: DohProvider) = clients.getOrPut(p.url + p.bootstrap.joinToString()) {
        okhttp3.OkHttpClient.Builder().dns(bootstrapDns(p)).connectTimeout(5, TimeUnit.SECONDS).callTimeout(9, TimeUnit.SECONDS).build()
    }

    /** Resolves [host] through the chosen resolver; falls back to the normal DNS only when the user allows it. */
    fun lookup(host: String): List<InetAddress> {
        if (host.equals("localhost", true)) return Dns.SYSTEM.lookup(host)
        // an IP written in the URL needs no lookup
        if (host.all { it.isDigit() || it == '.' } || host.contains(':')) return InetAddress.getAllByName(host).toList()
        val key = host.lowercase()
        cache[key]?.takeIf { it.until > System.currentTimeMillis() }?.let { return it.addrs }
        // One question per name at a time (eight new connections to a video's host used to ask sixteen questions at once)
        return synchronized(locks.getOrPut(key) { Any() }) {
            cache[key]?.takeIf { it.until > System.currentTimeMillis() }?.addrs ?: ask(host, key)
        }.also { if (locks.size > 2_000) locks.clear() }
    }

    private val locks = ConcurrentHashMap<String, Any>()

    private fun ask(host: String, key: String): List<InetAddress> {
        val before = cache[key]
        val s = DohConfig.settings
        val p = s.provider()
        val canFallBack = s.fallbackToSystem || p == null
        if (p != null && !(canFallBack && System.currentTimeMillis() < downUntil)) {
            unreachable.set(false)
            val found = runCatching { query(p, host) }.getOrDefault(emptyList())
            if (found.isNotEmpty()) {
                if (logged.add(key) && logged.size < 2_000) com.cncverse.stremiobridge.state.ServerState.info("DoH (${p.name}) resolved $host -> ${found.first().hostAddress}")
                return found
            }
            // The resolver does not answer this moment, but the name was known until just now: the address it had goes on being
            // used for a minute, so a playing video does not stop for it
            if (unreachable.get() == true && before != null) {
                remember(key, Entry(before.addrs, System.currentTimeMillis() + 60_000L))
                return before.addrs
            }
            if (unreachable.get() == true && canFallBack) {
                downUntil = System.currentTimeMillis() + 30_000L
                com.cncverse.stremiobridge.state.ServerState.warn("DoH (${p.name}) cannot be reached - using the normal DNS for the next 30 seconds")
            } else if (logged.size < 2_000 && logged.add("!$key")) {
                com.cncverse.stremiobridge.state.ServerState.warn("DoH (${p.name}) gave no answer for $host")
            }
        }
        if (canFallBack) {
            val sys = Dns.SYSTEM.lookup(host)
            // kept for a minute, so the next requests to this host do not ask the resolver again first
            if (p != null && sys.isNotEmpty()) remember(key, Entry(sys, System.currentTimeMillis() + 60_000L))
            return sys
        }
        throw java.net.UnknownHostException("DNS over HTTPS (${p.name}) could not resolve $host")
    }

    private fun query(p: DohProvider, host: String, remember: Boolean = true): List<InetAddress> {
        val key = host.lowercase()
        val out = LinkedHashSet<InetAddress>()
        var ttl = 300L
        var failures = 0
        for (type in intArrayOf(1, 28)) { // A, AAAA
            val body = DohWire.buildQuery(host, type)
            val req = okhttp3.Request.Builder().url(p.url)
                .header("Accept", "application/dns-message")
                .post(body.toRequestBody("application/dns-message".toMediaType())).build()
            runCatching {
                clientFor(p).newCall(req).execute().use { r ->
                    if (!r.isSuccessful) { lastError = "HTTP ${r.code}"; failures++; return@use }
                    val bytes = r.body?.bytes() ?: return@use
                    val ans = DohWire.parseAnswers(bytes)
                    ans.forEach { out.add(it.first); ttl = minOf(ttl, it.second.coerceAtLeast(30L)) }
                }
            }.onFailure {
                lastError = it.message ?: it.javaClass.simpleName; failures++
                // not reached at all: the second question would only wait as long again
                if (it is java.io.IOException && out.isEmpty()) failures = 2
            }
            if (failures == 2) break
        }
        val list = out.filter { !it.isAnyLocalAddress && !it.isLoopbackAddress }.sortedByDescending { it is java.net.Inet4Address }
        if (remember && list.isNotEmpty()) remember(key, Entry(list, System.currentTimeMillis() + minOf(ttl, 900L) * 1000))
        if (failures == 2) unreachable.set(true)
        return list
    }

    /** One entry per host name ever looked up: the expired ones go once there are many, and past 4000 all of them. */
    private fun remember(key: String, e: Entry) {
        if (cache.size > 2_000) { val now = System.currentTimeMillis(); cache.entries.removeIf { it.value.until <= now } }
        if (cache.size > 4_000) cache.clear()
        cache[key] = e
    }

}

/** The binary DNS message format (RFC 1035): one question out, A / AAAA answers in. */
object DohWire {
    fun buildQuery(host: String, type: Int): ByteArray {
        val b = java.io.ByteArrayOutputStream()
        b.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0)) // id 0 (as RFC 8484 advises), recursion desired, 1 question
        for (label in host.trimEnd('.').split('.')) {
            val l = label.toByteArray(Charsets.US_ASCII)
            b.write(l.size); b.write(l)
        }
        b.write(0)
        b.write(byteArrayOf((type shr 8).toByte(), type.toByte(), 0, 1)) // QTYPE, QCLASS IN
        return b.toByteArray()
    }

    private fun u16(d: ByteArray, i: Int) = ((d[i].toInt() and 0xff) shl 8) or (d[i + 1].toInt() and 0xff)

    /** Offset after the (possibly compressed) name starting at [i]. */
    private fun skipName(d: ByteArray, start: Int): Int {
        var i = start
        while (true) {
            val len = d[i].toInt() and 0xff
            if (len == 0) return i + 1
            if ((len and 0xc0) == 0xc0) return i + 2
            i += len + 1
        }
    }

    /** The address records (with their TTL in seconds) of a response; empty for errors / no records. */
    fun parseAnswers(d: ByteArray): List<Pair<InetAddress, Long>> {
        if (d.size < 12 || (d[3].toInt() and 0x0f) != 0) return emptyList() // RCODE != NOERROR
        val qd = u16(d, 4); val an = u16(d, 6)
        var i = 12
        repeat(qd) { i = skipName(d, i) + 4 }
        val out = ArrayList<Pair<InetAddress, Long>>()
        repeat(an) {
            if (i >= d.size) return out
            i = skipName(d, i)
            val type = u16(d, i)
            val ttl = (u16(d, i + 4).toLong() shl 16) or u16(d, i + 6).toLong()
            val len = u16(d, i + 8)
            i += 10
            if (i + len > d.size) return out
            if ((type == 1 && len == 4) || (type == 28 && len == 16)) {
                out.add(InetAddress.getByAddress(d.copyOfRange(i, i + len)) to ttl)
            }
            i += len
        }
        return out
    }
}

/**
 * The DNS every HTTP client of the app uses: DNS over HTTPS while it is switched on, otherwise the
 * adaptive resolver (system DNS first, with its own DoH fallback chain) where this platform has it.
 */
object AppDns : Dns {
    private val adaptive: Dns by lazy {
        runCatching { Class.forName("com.cncverse.stremiobridge.network.AdaptiveHostDns").getField("INSTANCE").get(null) as Dns }
            .getOrDefault(Dns.SYSTEM)
    }

    override fun lookup(hostname: String): List<InetAddress> =
        if (DohConfig.enabled) DohResolver.lookup(hostname) else adaptive.lookup(hostname)
}

/** Plain HTTP GETs through OkHttp with [AppDns], for the code that used Ktor's CIO engine (which has no way to plug in DNS over HTTPS). */
object DohHttp {
    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(AppDns).followRedirects(true)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS).build()
    }

    fun bytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray {
        val b = okhttp3.Request.Builder().url(url)
        headers.forEach { (k, v) -> b.header(k, v) }
        client.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
            return r.body?.bytes() ?: ByteArray(0)
        }
    }

    fun text(url: String, headers: Map<String, String> = emptyMap()): String = String(bytes(url, headers), Charsets.UTF_8)

    /** Any request: the status code and the body, whatever the code is (an API that answers errors with a JSON explanation). */
    fun request(method: String, url: String, body: String? = null, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val b = okhttp3.Request.Builder().url(url)
        headers.forEach { (k, v) -> b.header(k, v) }
        val rb = if (body != null) body.toRequestBody("application/json".toMediaType()) else if (method == "GET") null else "".toRequestBody()
        b.method(method, rb)
        client.newCall(b.build()).execute().use { r -> return r.code to (r.body?.string() ?: "") }
    }
}
