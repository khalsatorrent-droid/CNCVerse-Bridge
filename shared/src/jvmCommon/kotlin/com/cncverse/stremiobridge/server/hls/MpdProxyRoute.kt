package com.cncverse.stremiobridge.server.hls

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLDecoder
import java.net.URLEncoder
import com.cncverse.stremiobridge.state.ServerState

fun Application.installMpdProxyRoutes() {
    val mpdConverter = MpdConverter()

    routing {
        get("/proxy/mpd/manifest.m3u8") { handleMpdProxy(call, mpdConverter) }
        get("/decrypt") { DecryptHandler.handleDecryptSegment(call) }
        get("/init_decrypt") { DecryptHandler.handleInitDecrypt(call) }

        // ExoPlayer sends HEAD requests to probe content type and length before GET.
        // By calling the actual handler, Ktor will generate the content, calculate
        // the correct Content-Length header, and omit the body for the HEAD response.
        // For decrypt endpoints, this also acts as a prefetch since results are cached.
        head("/proxy/mpd/manifest.m3u8") { handleMpdProxy(call, mpdConverter) }
        head("/decrypt") { DecryptHandler.handleDecryptSegment(call) }
        head("/init_decrypt") { DecryptHandler.handleInitDecrypt(call) }
        get("/proxy/subtitle") { handleSubtitleProxy(call) }
        head("/proxy/subtitle") { handleSubtitleProxy(call) }
    }
}

private suspend fun handleMpdProxy(call: ApplicationCall, converter: MpdConverter) {
    var mpdUrl: String? = null
    try {
        val destinationUrl = call.parameters["d"] ?: call.parameters["url"]
            ?: return call.respondText("Missing 'd' or 'url' parameter", status = HttpStatusCode.BadRequest)

        // Strip trailing '?' or '&' — Jio/Akamai stream URLs sometimes end with a bare '?'
        // which gets URL-decoded and included in the __hdnea__ HMAC query value, corrupting
        // the signature and causing an immediate HTTP 403 from the CDN.
        val (decodedUrl, pipeHeaders) = splitPipeHeaders(HttpClientManager.urlParam(destinationUrl))
        mpdUrl = decodedUrl
        if (!com.cncverse.stremiobridge.server.OutsideAccess.allows(call, decodedUrl)) return call.respond(HttpStatusCode.Forbidden)
        val repId = call.request.queryParameters["rep_id"]
        val clearKey = call.request.queryParameters["clearkey"]
            ?: buildClearKey(call.request.queryParameters["key_id"], call.request.queryParameters["key"])

        val queryParams = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
        // Headers the extension set explicitly (h_*) win over ones riding on the URL
        val explicit = HttpClientManager.extractHeadersFromParams(queryParams)
        val customHeaders = pipeHeaders.filterKeys { k -> explicit.keys.none { it.equals(k, ignoreCase = true) } } + explicit

        // Live manifests refresh every few seconds for every viewer — fetch once, share the result
        val mpdContent = SegmentCache.getMpd(decodedUrl) ?: SegmentCache.singleFlight("mpd:" + decodedUrl) {
            SegmentCache.getMpd(decodedUrl) ?: run {
                val from = arrayOfNulls<String>(1)
                HttpClientManager.getString(url = decodedUrl, headers = customHeaders, proxyUrl = null, finalUrl = from)
                    .also { SegmentCache.noteMpdSource(decodedUrl, from[0]); SegmentCache.putMpd(decodedUrl, it) }
            }
        }

        // The address the player used (a TV on the home network was sent through the tunnel for every segment while one was open);
        // asked by this device's own media server: everything stays on this device
        val proxyBase = if (call.request.host().let { it == "127.0.0.1" || it == "localhost" }) "http://127.0.0.1:" + ServerState.serverPort
            else com.cncverse.stremiobridge.server.StremioServer.relayBase(call)
        val headerParams = customHeaders.entries.joinToString("") { (key, value) ->
            "&h_${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }

        val hlsContent = if (repId != null) {
            val source = SegmentCache.mpdSource(decodedUrl)
            // a film in one file: its index says where the segments are
            val index = converter.wholeFile(mpdContent, repId, source)?.let { f ->
                val range = f.indexRange ?: "0-262143"
                val key = "index|" + DecryptHandler.keyOf(f.url, range)
                SegmentCache.getInitSegment(key) ?: SegmentCache.singleFlight(key) {
                    HttpClientManager.getBytes(f.url, customHeaders, null, range).also { SegmentCache.putInitSegment(key, it) }
                }
            }
            converter.convertMediaPlaylist(mpdContent, repId, proxyBase, decodedUrl, headerParams, clearKey, source, index)
        } else {
            converter.convertMasterPlaylist(mpdContent, proxyBase, decodedUrl, headerParams, clearKey)
        }

        // the player only shows "cannot play": the reason goes to the log
        Regex("# Error: (.*)").find(hlsContent)?.let { ServerState.warn("MPD_PROXY_ERR: ${it.groupValues[1]} | url=${decodedUrl.take(120)}") }

        if (call.request.httpMethod == HttpMethod.Head) {
            val contentBytes = hlsContent.toByteArray(Charsets.UTF_8)
            call.respond(object : io.ktor.http.content.OutgoingContent.NoContent() {
                override val contentLength: Long = contentBytes.size.toLong()
                override val contentType: ContentType = ContentType.parse("application/vnd.apple.mpegurl")
                override val headers = io.ktor.http.Headers.build {
                    append(HttpHeaders.AccessControlAllowOrigin, "*")
                    append(HttpHeaders.CacheControl, "no-store")
                }
            })
            return
        }

        call.response.headers.append(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondText(hlsContent, ContentType.parse("application/vnd.apple.mpegurl"))

    } catch (e: kotlinx.coroutines.CancellationException) {
    } catch (e: HttpClientManager.GeoBlockedException) {
        respondGeoBlocked(call, e)
    } catch (e: Exception) {
        ServerState.warn("MPD_PROXY_ERR: ${e.message} | url=$mpdUrl")
        try { call.respondText("MPD proxy error: ${e.message}", status = HttpStatusCode.InternalServerError) } catch (_: Exception) {}
    }
}

/**
 * Splits a Kodi-style `url|Header=value&Header2=value` into the URL and its headers.
 * LivXow's JioTV playlist ships `index.mpd?__hdnea__=…&xxx=%7Ccookie=…`: once decoded the
 * `|` is an illegal URI character and every channel failed. A dangling empty parameter
 * left in front of the pipe (`&xxx=`) and a trailing `?`/`&` are dropped too — Jio/Akamai
 * URLs sometimes end with a bare '?' that would otherwise corrupt the __hdnea__ HMAC → 403.
 */
internal fun splitPipeHeaders(url: String): Pair<String, Map<String, String>> {
    val pipe = url.indexOf('|')
    if (pipe < 0) return url.trimEnd('?', '&') to emptyMap()
    val headers = url.substring(pipe + 1).split('&').mapNotNull { pair ->
        val kv = pair.split('=', limit = 2)
        val key = kv[0].trim()
        if (kv.size == 2 && key.isNotEmpty()) key to kv[1].trim().removeSurrounding("\"") else null
    }.toMap()
    val clean = url.substring(0, pipe).replace(EMPTY_LAST_PARAM, "").trimEnd('?', '&')
    return clean to headers
}

private val EMPTY_LAST_PARAM = Regex("[?&][^=&?]+=$")

private fun buildClearKey(keyId: String?, key: String?): String? {
    if (keyId.isNullOrBlank() || key.isNullOrBlank()) return null
    return "$keyId:$key"
}

private val SRT_TIME_RX = Regex("\\d{1,2}:\\d{2}:\\d{2},\\d{1,3}\\s*-->")

private suspend fun handleSubtitleProxy(call: ApplicationCall) {
    try {
        val destinationUrl = call.request.queryParameters["url"]
            ?: return call.respondText("Missing 'url' parameter", status = HttpStatusCode.BadRequest)
            
        val decodedUrl = HttpClientManager.urlParam(destinationUrl)
        if (!com.cncverse.stremiobridge.server.OutsideAccess.allows(call, decodedUrl)) return call.respond(HttpStatusCode.Forbidden)
        val queryParams = call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() }
        val customHeaders = HttpClientManager.extractHeadersFromParams(queryParams)

        ServerState.info("SUBTITLE_PROXY: url=${decodedUrl.take(100)}")

        if (call.request.httpMethod == HttpMethod.Head) {
            call.respond(HttpStatusCode.OK)
            return
        }

        val content = withContext(Dispatchers.IO) {
            // read as bytes: files in an older encoding (not UTF-8) lost their accents and non-English letters here for good,
            // and packed ones (.gz, .zip) came out as noise
            com.cncverse.stremiobridge.server.SubtitleTools.textOf(HttpClientManager.getBytes(url = decodedUrl, headers = customHeaders, proxyUrl = null))
        }

        call.response.headers.append(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        
        // (by what the file is: many subtitle links have no ending, and went out as plain text, which some players do not show)
        val start = content.take(600).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (start.startsWith("<!doctype html", true) || start.startsWith("<html", true)) return call.respond(HttpStatusCode.NotFound) // the site's error page
        val path = decodedUrl.substringBefore('#')
        val contentType = when {
            start.startsWith("WEBVTT") -> ContentType.parse("text/vtt")
            start.startsWith("[Script Info]", true) -> ContentType.parse("text/x-ssa")
            SRT_TIME_RX.containsMatchIn(start) -> ContentType.parse("application/x-subrip")
            path.contains(".vtt", ignoreCase = true) -> ContentType.parse("text/vtt")
            path.contains(".srt", ignoreCase = true) -> ContentType.parse("application/x-subrip")
            path.contains(".ass", ignoreCase = true) || path.contains(".ssa", ignoreCase = true) -> ContentType.parse("text/x-ssa")
            else -> ContentType.Text.Plain
        }
        call.respondText(content, contentType)

    } catch (e: kotlinx.coroutines.CancellationException) {
    } catch (e: HttpClientManager.GeoBlockedException) {
        respondGeoBlocked(call, e)
    } catch (e: Exception) {
        ServerState.warn("SUBTITLE_PROXY_ERR: ${e.message}")
        try { call.respondText("Subtitle proxy error: ${e.message}", status = HttpStatusCode.InternalServerError) } catch (_: Exception) {}
    }
}
