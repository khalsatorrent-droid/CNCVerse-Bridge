package com.cncverse.stremiobridge.server

import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respondText as ktorRespondText

/**
 * Text answers of the server. Ktor refuses to send text that has half an emoji in it (titles cut off by a site): the whole answer -
 * a music search, a website page, the log - ended as "500". This version, used by everything in this package, leaves the broken
 * half out.
 */
internal suspend fun ApplicationCall.respondText(text: String, contentType: ContentType? = null, status: HttpStatusCode? = null) =
    ktorRespondText(StremioServer.cleanText(text) ?: "", contentType, status)

/** The same answer without its body. */
internal class HeadersOnly(private val of: OutgoingContent) : OutgoingContent.NoContent() {
    override val contentType: ContentType? get() = of.contentType
    override val contentLength: Long? get() = of.contentLength
    override val status: HttpStatusCode? get() = of.status
    override val headers: Headers get() = of.headers
}

/**
 * A HEAD request is answered with the headers only. The body used to be sent as well: players that check a subtitle or a file
 * with HEAD first took that body for the start of the answer to their next request on the same connection, which then failed.
 */
internal fun Application.headersOnlyForHead() {
    sendPipeline.intercept(ApplicationSendPipeline.TransferEncoding) { message ->
        if (call.request.httpMethod == HttpMethod.Head && message is OutgoingContent && message !is OutgoingContent.NoContent) proceedWith(HeadersOnly(message))
    }
}

/** The extras of a catalog address ("genre=Action%20%26%20Adventure&skip=20"), from the address as it was sent. */
internal object CatalogExtras {
    /**
     * [raw] is the part after the catalog's id, still encoded. (It used to be read after decoding: the "&" of a genre like
     * "Action & Adventure" or of a search for "Tom & Jerry" then ended the value - the genre was not found, the search was for "Tom" -
     * and a "%" in a search failed the whole request.)
     */
    fun parse(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var last: String? = null
        for (part in raw.split('&')) {
            val i = part.indexOf('=')
            val key = if (i > 0) decode(part.substring(0, i)) else ""
            if (i > 0 && KEY.matches(key)) { out[key] = decode(part.substring(i + 1)); last = key }
            // an "&" the player did not encode: it belongs to the value before it
            else last?.let { out[it] = out[it].orEmpty() + "&" + decode(part) }
        }
        return out
    }

    /** What follows ".../catalog/{type}/{id}/" in [uri] (without ".json"), or null when there is nothing. */
    fun rawOf(uri: String): String? {
        val path = uri.substringBefore('?').substringAfter("/catalog/", "")
        val rest = path.split('/').drop(2).joinToString("/")
        return rest.removeSuffix(".json").takeIf { it.isNotEmpty() }
    }

    private val KEY = Regex("[A-Za-z][A-Za-z0-9_]*")
    private fun decode(s: String): String = runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
