package com.cncverse.stremiobridge.server

import io.ktor.server.application.ApplicationCall

/**
 * What a visitor from outside (through the tunnel) may have fetched for them. Some addresses of the bridge fetch the link they are
 * given ("/subshift?u=...", "/proxy/subtitle?url=..."). Whoever had the tunnel's address could use them to read pages that only
 * exist on the owner's home network: the router, a NAS, this device itself.
 */
object OutsideAccess {
    private val PRIVATE = Regex("^(10\\.|127\\.|192\\.168\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.|169\\.254\\.|::1$|0:0:0:0:0:0:0:1$|fe80:|f[cd][0-9a-f]{2}:)", RegexOption.IGNORE_CASE)

    /** True when the request came through the tunnel (or another forwarding service) from somewhere else. */
    fun isOutside(call: ApplicationCall): Boolean {
        if (call.request.headers["CF-Connecting-IP"] != null) return true
        val from = call.request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim().orEmpty()
        return from.isNotEmpty() && !PRIVATE.containsMatchIn(from)
    }

    /** False for a link to the home network asked for by a visitor from outside. Local servers of extensions stay reachable. */
    fun allows(call: ApplicationCall, url: String): Boolean {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        if (!isOutside(call)) return true
        // A link to this bridge itself (made while the player was at home) that fetches another one: the inner link is what counts
        if (com.cncverse.stremiobridge.state.ServerState.isOwnUrl(url) ||
            (MediaServer.isLoopbackUrl(url) && LinkUrl.port(url) == com.cncverse.stremiobridge.state.ServerState.serverPort)) {
            val path = LinkUrl.path(url)
            if (path.startsWith("/proxy/local/")) return true
            if (!path.startsWith("/proxy/") && !path.startsWith("/sub")) return false
            val inner = Regex("[?&](?:url|u|d)=([^&#]+)").find(url)?.groupValues?.get(1) ?: return false
            return allows(call, runCatching { java.net.URLDecoder.decode(inner, "UTF-8") }.getOrDefault(inner))
        }
        val host = LinkUrl.host(url) ?: return false
        if (MediaServer.isLoopbackUrl(url)) return LocalRelay.isAllowed(LinkUrl.port(url))
        return !MediaServer.isPrivateHostOf(url) && !PRIVATE.containsMatchIn(host) && host != "0.0.0.0" && !host.endsWith(".local") && host.contains('.')
    }
}
