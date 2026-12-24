package com.cncverse.stremiobridge.server.hls





import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import kotlinx.coroutines.*
import com.cncverse.stremiobridge.state.ServerState
import java.net.URLDecoder

/**
 * Handler for segment decryption endpoints.
 *
 * FIX VLC/STREMIO:
 * - VLC requires init segment (EXT-X-MAP) to be served SEPARATELY from media segments
 * - Each media segment should NOT include init (excludeInit = true)
 * - Init is served via /init_decrypt endpoint referenced by EXT-X-MAP in playlist
 *
 * This matches EasyProxy behavior where decrypt returns only moof+mdat (no ftyp/moov)
 */
object DecryptHandler {

    private val prefetchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Handle /decrypt endpoint - decrypts CENC segments.
     *
     * VLC FIX: Uses excludeInit=true so segments don't include init atoms.
     * Init is served separately via /init_decrypt and referenced by EXT-X-MAP.
     */
    private val FILE_NAME_END = Regex("\\.[A-Za-z0-9]{2,5}$")

    /**
     * What a segment is cached under: its address without the query (the query is usually a token that changes) - but only
     * when the path names a file. Hosts that number their segments in the query ("/segment?n=5") have the same path for every
     * segment; cut there, they all shared one cache entry and the player was handed the wrong piece of video.
     */
    internal fun keyOf(url: String, range: String? = null): String {
        val path = url.substringBefore("?")
        return (if (FILE_NAME_END.containsMatchIn(path)) path else url) + (if (range != null) "#$range" else "")
    }

    suspend fun handleDecryptSegment(call: ApplicationCall) {
        val reqPath = call.request.path()
        ServerState.debug("DECRYPT_REQ [$reqPath] starting...")

        SegmentCache.cleanup()

        try {
            val segmentUrl = call.request.queryParameters["url"]
                ?: return call.respondText("Missing 'url' parameter", status = HttpStatusCode.BadRequest)

            val initUrl = call.request.queryParameters["init_url"]
            val keyId = call.request.queryParameters["key_id"]
                ?: return call.respondText("Missing 'key_id' parameter", status = HttpStatusCode.BadRequest)
            val key = call.request.queryParameters["key"]
                ?: return call.respondText("Missing 'key' parameter", status = HttpStatusCode.BadRequest)

            // Parameters for URL refresh if 403 (expired token)
            val mpdUrl = call.request.queryParameters["mpd_url"]?.let { HttpClientManager.urlParam(it) }
            val repId = call.request.queryParameters["rep_id"]
            val segNum = call.request.queryParameters["seg_num"]?.toLongOrNull()
            val segTime = call.request.queryParameters["seg_t"]?.toLongOrNull()
            // a film in one file: which part of it this segment (and the header) is
            var range = call.request.queryParameters["range"]
            var initRange = call.request.queryParameters["init_range"]

            var decodedSegmentUrl = HttpClientManager.urlParam(segmentUrl)
            var decodedInitUrl = initUrl?.let { HttpClientManager.urlParam(it) }
            if (listOfNotNull(decodedSegmentUrl, decodedInitUrl, mpdUrl).any { !com.cncverse.stremiobridge.server.OutsideAccess.allows(call, it) })
                return call.respond(HttpStatusCode.Forbidden)

            // Check cache first
            val segmentCacheKey = "${keyOf(decodedSegmentUrl, range)}_${keyId}"
            val cached = SegmentCache.getSegment(segmentCacheKey)
            // Extract custom headers
            val queryParams = call.request.queryParameters.entries()
                .associate { it.key to it.value.firstOrNull().orEmpty() }
            val customHeaders = HttpClientManager.extractHeadersFromParams(queryParams)
            val proxyUrl: String? = null

            if (cached != null) {
                // Keep the look-ahead rolling on cache hits too — otherwise every few segments
                // the player catches up with the prefetched ones and waits on a cold fetch
                prefetchNextSegments(
                    currentSegmentUrl = decodedSegmentUrl,
                    range = range,
                    initUrl = decodedInitUrl,
                    initRange = initRange,
                    keyId = keyId,
                    key = key,
                    headers = customHeaders,
                    proxyUrl = proxyUrl
                )
                respondBytesOrHead(call, cached, ContentType.parse("video/mp4"), false)
                return
            }

            withContext(Dispatchers.IO) {
              // One upstream fetch+decrypt per segment, shared by every viewer asking for it at once
              val decrypted = SegmentCache.singleFlight(segmentCacheKey) {
                SegmentCache.getSegment(segmentCacheKey)?.let { return@singleFlight it }
                // Fetch init and segment
                val (initContent, segmentContent) = try {
                    fetchSegments(decodedInitUrl, decodedSegmentUrl, customHeaders, proxyUrl, range, initRange)
                } catch (e: Exception) {
                    // If 403 and we have refresh params, try with fresh URLs
                    if (e.message?.contains("403") == true && mpdUrl != null && repId != null && segNum != null) {
                        SegmentCache.invalidateMpd(mpdUrl)
                        val fresh = getFreshSegment(mpdUrl, repId, segNum, segTime, customHeaders, proxyUrl)
                        if (fresh != null) {
                            decodedSegmentUrl = fresh.url; range = fresh.range
                            decodedInitUrl = fresh.initUrl ?: decodedInitUrl; initRange = fresh.initRange ?: initRange
                            fetchSegments(decodedInitUrl, decodedSegmentUrl, customHeaders, proxyUrl, range, initRange)
                        } else {
                            throw e
                        }
                    } else {
                        throw e
                    }
                }

                // VLC/Stremio FIX: excludeInit=true - segments should NOT include init
                // Init is served separately via EXT-X-MAP pointing to /init_decrypt
                // This prevents conflict between cleaned init (EXT-X-MAP) and encrypted init in segments
                val out = try {
                    CencDecryptor.decryptSegment(
                        initSegment = initContent,
                        mediaSegment = segmentContent,
                        keyIdHex = keyId,
                        keyHex = key,
                        excludeInit = true  // VLC FIX: exclude init, use EXT-X-MAP instead
                    )
                } catch (e: Exception) {
                    ServerState.warn("DECRYPT_ERR: Decryption failed: ${e.message}")
                    // Fallback: return raw segment
                    segmentContent
                }

                // Cache the decrypted segment
                SegmentCache.putSegment(segmentCacheKey, out)
                out
              }

                // Prefetch next segments
                prefetchNextSegments(
                    currentSegmentUrl = decodedSegmentUrl,
                    range = range,
                    initUrl = decodedInitUrl,
                    initRange = initRange,
                    keyId = keyId,
                    key = key,
                    headers = customHeaders,
                    proxyUrl = proxyUrl
                )

                respondBytesOrHead(call, decrypted, ContentType.parse("video/mp4"), false)
            }

        } catch (e: CancellationException) {
            // Client disconnect - ignore
        } catch (e: HttpClientManager.GeoBlockedException) {
            respondGeoBlocked(call, e)
        } catch (e: Exception) {
            ServerState.warn("DECRYPT_ERR: ${e.message}")
            try {
                call.respondText("Decrypt error: ${e.message}", status = HttpStatusCode.InternalServerError)
            } catch (_: Exception) { }
        }
    }

    /**
     * Handle /init_decrypt endpoint - serves cleaned init segment.
     *
     * VLC FIX: This endpoint is referenced by EXT-X-MAP in the playlist.
     * Returns init segment with encryption metadata removed.
     */
    suspend fun handleInitDecrypt(call: ApplicationCall) {
        val reqPath = call.request.path()
        ServerState.debug("INIT_DECRYPT_REQ [$reqPath] starting...")

        SegmentCache.cleanup()

        try {
            val initUrl = call.request.queryParameters["url"]
                ?: return call.respondText("Missing 'url' parameter", status = HttpStatusCode.BadRequest)

            val decodedInitUrl = HttpClientManager.urlParam(initUrl)
            if (!com.cncverse.stremiobridge.server.OutsideAccess.allows(call, decodedInitUrl)) return call.respond(HttpStatusCode.Forbidden)

            // Check cleaned init cache
            val range = call.request.queryParameters["range"]
            val cacheKey = "cleaned_${keyOf(decodedInitUrl, range)}"
            val cachedCleanedInit = SegmentCache.getCleanedInit(cacheKey)
            if (cachedCleanedInit != null) {
                respondBytesOrHead(call, cachedCleanedInit, ContentType.parse("video/mp4"), true)
                return
            }

            val queryParams = call.request.queryParameters.entries()
                .associate { it.key to it.value.firstOrNull().orEmpty() }
            val customHeaders = HttpClientManager.extractHeadersFromParams(queryParams)
            val proxyUrl: String? = null

            withContext(Dispatchers.IO) {
                val initCacheKey = keyOf(decodedInitUrl, range)

                // Try cache first
                val initContent = SegmentCache.getInitSegment(initCacheKey) ?: run {
                    val fetched = HttpClientManager.getBytes(
                        url = decodedInitUrl,
                        headers = customHeaders,
                        proxyUrl = proxyUrl,
                        range = range,
                    )
                    SegmentCache.putInitSegment(initCacheKey, fetched)
                    fetched
                }

                // Remove encryption metadata
                val cleanedInit = InitSegmentCleaner.removeEncryptionMetadata(initContent)
                val finalInit = cleanedInit

                SegmentCache.putCleanedInit(cacheKey, finalInit)

                respondBytesOrHead(call, finalInit, ContentType.parse("video/mp4"), true)
            }

        } catch (e: CancellationException) {
            // Client disconnect - ignore
        } catch (e: HttpClientManager.GeoBlockedException) {
            respondGeoBlocked(call, e)
        } catch (e: Exception) {
            ServerState.warn("INIT_DECRYPT_ERR: ${e.message}")
            try {
                call.respondText("InitDecrypt error: ${e.message}", status = HttpStatusCode.InternalServerError)
            } catch (_: Exception) { }
        }
    }

    private suspend fun fetchSegments(
        initUrl: String?,
        segmentUrl: String,
        headers: Map<String, String>,
        proxyUrl: String?,
        range: String?,
        initRange: String?,
    ): Pair<ByteArray?, ByteArray> {
        return coroutineScope {
            val initDeferred = async {
                initUrl?.let { url ->
                    val cacheKey = keyOf(url, initRange)
                    SegmentCache.getInitSegment(cacheKey) ?: run {
                        val fetched = HttpClientManager.getBytes(url = url, headers = headers, proxyUrl = proxyUrl, range = initRange)
                        SegmentCache.putInitSegment(cacheKey, fetched)
                        fetched
                    }
                }
            }
            val segmentDeferred = async {
                segmentBytes(segmentUrl, range, headers, proxyUrl)
            }
            Pair(initDeferred.await(), segmentDeferred.await())
        }
    }

    private suspend fun segmentBytes(url: String, range: String?, headers: Map<String, String>, proxyUrl: String?): ByteArray =
        if (range != null) HttpClientManager.getBytes(url = url, headers = headers, proxyUrl = proxyUrl, range = range)
        else HttpClientManager.getSegmentBytes(url = url, headers = headers, proxyUrl = proxyUrl)

    /**
     * The segment's address as the manifest gives it now (the one asked for was refused: its token has run out). Read by the
     * converter itself: the small copy of it that was here knew only "$Number$" and took the folder from the address with its
     * token - a token with a "/" in it, like JioTV's, gave a wrong folder - so the renewed address never worked for those.
     */
    private suspend fun getFreshSegment(mpdUrl: String, repId: String, number: Long, time: Long?, headers: Map<String, String>, proxyUrl: String?): MpdConverter.Segment? = try {
        val from = arrayOfNulls<String>(1)
        val text = HttpClientManager.getString(url = mpdUrl, headers = headers, proxyUrl = proxyUrl, finalUrl = from)
        SegmentCache.noteMpdSource(mpdUrl, from[0]); SegmentCache.putMpd(mpdUrl, text)
        MpdConverter().segment(text, repId, mpdUrl, from[0] ?: mpdUrl, number, time)
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        ServerState.warn("DASH: a new address for the segment could not be read: ${e.message}")
        null
    }

    private fun prefetchNextSegments(
        currentSegmentUrl: String,
        range: String?,
        initUrl: String?,
        initRange: String?,
        keyId: String,
        key: String,
        headers: Map<String, String>,
        proxyUrl: String?,
        count: Int = 3
    ) {
        // Live playlists record the real next segments (any naming scheme); otherwise guess +1
        val nextUrls = SegmentCache.nextSegments(currentSegmentUrl, range) ?: if (range != null) return else run {
            val regex = Regex("""[_-](\d+)\.m4[sv]""")
            val match = regex.find(currentSegmentUrl) ?: return
            val currentNum = match.groupValues[1].toIntOrNull() ?: return
            // only the number itself is replaced, at its own width: the old text replace also changed the "4" of ".m4s"
            // (segment 4 -> "_5.m5s") and dropped a leading zero ("_0009" -> "_00010"), so those look-ahead requests were 404s
            val digits = match.groups[1] ?: return
            (1..count).map { i ->
                currentSegmentUrl.replaceRange(digits.range, (currentNum + i).toString().padStart(digits.value.length, '0'))
            }
        }

        for (next in nextUrls.take(count)) {
            val nextUrl = next.substringBefore('#')
            val nextRange = next.substringAfter('#', "").ifEmpty { null }

            val segmentCacheKey = "${keyOf(nextUrl, nextRange)}_$keyId"

            if (SegmentCache.hasSegment(segmentCacheKey) || !SegmentCache.markPrefetching(segmentCacheKey)) {
                continue
            }

            prefetchScope.launch {
                try {
                  // Shares the in-flight fetch with any viewer asking for this segment meanwhile
                  SegmentCache.singleFlight(segmentCacheKey) {
                    SegmentCache.getSegment(segmentCacheKey)?.let { return@singleFlight it }
                    // (stored under the same name as everywhere else: a header whose name is in the query was downloaded again each time)
                    val initContent = initUrl?.let { u ->
                        SegmentCache.getInitSegment(keyOf(u, initRange))
                            ?: HttpClientManager.getBytes(url = u, headers = headers, proxyUrl = proxyUrl, range = initRange).also { SegmentCache.putInitSegment(keyOf(u, initRange), it) }
                    }

                    val segmentContent = segmentBytes(nextUrl, nextRange, headers, proxyUrl)

                    val decrypted = CencDecryptor.decryptSegment(
                        initSegment = initContent,
                        mediaSegment = segmentContent,
                        keyIdHex = keyId,
                        keyHex = key,
                        excludeInit = true  // VLC FIX: exclude init, use EXT-X-MAP
                    )

                    SegmentCache.putSegment(segmentCacheKey, decrypted)
                    decrypted
                  }
                } catch (e: Exception) {
                    // Silently ignore prefetch errors
                } finally {
                    SegmentCache.unmarkPrefetching(segmentCacheKey)
                }
            }
        }
    }
    private suspend fun respondBytesOrHead(
        call: ApplicationCall,
        bytes: ByteArray,
        contentType: ContentType,
        acceptRanges: Boolean
    ) {
        if (call.request.httpMethod == HttpMethod.Head) {
            call.respond(object : io.ktor.http.content.OutgoingContent.NoContent() {
                override val contentLength: Long = bytes.size.toLong()
                override val contentType: ContentType = contentType
                override val headers = io.ktor.http.Headers.build {
                    append(HttpHeaders.AccessControlAllowOrigin, "*")
                    append(HttpHeaders.CacheControl, "no-store")
                    if (acceptRanges) {
                        append(HttpHeaders.AcceptRanges, "bytes")
                    }
                }
            })
            return
        }

        call.response.headers.append(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        if (acceptRanges) {
            call.response.headers.append(HttpHeaders.AcceptRanges, "bytes")
        }
        call.respondBytes(
            bytes = bytes,
            contentType = contentType,
            status = HttpStatusCode.OK
        )
    }
}
