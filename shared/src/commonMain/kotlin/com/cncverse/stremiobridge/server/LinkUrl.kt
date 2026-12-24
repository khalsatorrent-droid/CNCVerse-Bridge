package com.cncverse.stremiobridge.server

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Reads the parts of a link the media server decides by (host, port, file name). `java.net.URI` is strict: a link whose path has a
 * space or a square bracket ("[Fibwatch.Com]Show.S01E01.1080p.mkv", "Show S01E01 [Hindi DDP 5.1] x265.mkv" - very common for file
 * names) throws, the host then read as unknown and the link was skipped by the media server. OkHttp's parser takes them (it is also
 * what the download requests use), with the strict parser as the fallback.
 */
object LinkUrl {
    private val EXPLICIT_PORT = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/?#]*:([0-9]{1,5})(?:[/?#]|$)")

    // Every link of a list is asked for its host, path and port a dozen times before the list goes out
    private val hosts = Remembered<String>(3_000)
    private val paths = Remembered<String>(3_000)

    /** Lower-case host without brackets ("::1" for the IPv6 loopback), or null when the link has none. */
    fun host(url: String?): String? = url?.let { u -> hosts.of(u) { hostNow(it).orEmpty() }.ifEmpty { null } }

    private fun hostNow(url: String): String? {
        val u = url.trim()
        u.toHttpUrlOrNull()?.host?.let { return it.lowercase() }
        return runCatching { java.net.URI(u).host?.removeSurrounding("[", "]")?.lowercase() }.getOrNull()
    }

    /** The port written in the link, -1 when there is none (the scheme's default). */
    fun port(url: String?): Int = url?.trim()?.let { EXPLICIT_PORT.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: -1

    /** The decoded last part of the path ("" when none). */
    fun lastSegment(url: String?): String {
        val u = url?.trim() ?: return ""
        u.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.let { return it }
        return runCatching { java.net.URI(u).path.orEmpty() }.getOrDefault("").substringAfterLast('/')
    }

    private val PIPE = Regex("^(https?://[^|]+)\\|([A-Za-z][A-Za-z0-9-]*=.*)$", RegexOption.IGNORE_CASE)

    /** "https://host/x.m3u8|User-Agent=...&Referer=..." (the way playlists name the headers a link wants) as the address and the headers; null for any other link. */
    fun withPipedHeaders(url: String?): Pair<String, Map<String, String>>? {
        val m = PIPE.matchEntire(url?.trim() ?: return null) ?: return null
        val headers = LinkedHashMap<String, String>()
        for (part in m.groupValues[2].split('&', '|')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            val name = part.substring(0, i).trim()
            val value = part.substring(i + 1).trim().let { v -> runCatching { java.net.URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v) }
            if (name.isNotEmpty() && value.isNotEmpty()) headers[name] = value
        }
        return m.groupValues[1] to headers
    }

    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    /**
     * [url] as a player can open it, or null when it is not an address at all (empty, a bare word, "https://" without a host).
     * Spaces, quotes and the like are written as %20 ... - extensions hand out file names as they are, and most players
     * refuse or cut such a link. What is encoded already stays as it is.
     */
    fun playable(url: String?): String? {
        val u = url?.trim()?.filter { it != '\n' && it != '\r' && it != '\t' } ?: return null
        if (u.isEmpty() || !SCHEME.containsMatchIn(u)) return null
        if (u.startsWith("http://", true) || u.startsWith("https://", true)) {
            if (u.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').isBlank()) return null
        }
        if (u.none { it.code <= 0x20 || it in UNSAFE }) return u
        val sb = StringBuilder(u.length + 16)
        for (c in u) if (c.code <= 0x20 || c in UNSAFE) sb.append('%').append("%02X".format(c.code)) else sb.append(c)
        return sb.toString()
    }
    private const val UNSAFE = " \"<>\\^`{}|"

    /** The decoded path of the link ("" when it has none). */
    fun path(url: String?): String = url?.let { u -> paths.of(u) { pathNow(it) } }.orEmpty()

    private fun pathNow(url: String): String {
        val u = url.trim()
        u.toHttpUrlOrNull()?.pathSegments?.let { return "/" + it.joinToString("/") }
        return runCatching { java.net.URI(u).path.orEmpty() }.getOrDefault("")
    }
}
