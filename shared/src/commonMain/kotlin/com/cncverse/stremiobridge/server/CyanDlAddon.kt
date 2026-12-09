package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.ServerState
import com.cncverse.stremiobridge.state.ServerState.info
import com.cncverse.stremiobridge.state.ServerState.warn
import com.cncverse.stremiobridge.state.ServerState.error
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.*
import kotlinx.serialization.json.*
import java.security.*
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Built-in Eclipse Music addon that serves music from cyan-dl (Amazon Music backend).
 * Completely separate from any other Eclipse addon in the bridge.
 *
 * Eclipse protocol:
 *   GET /cyan/manifest.json          → addon manifest
 *   GET /cyan/search?q=…             → {tracks, albums}
 *   GET /cyan/stream/{id}            → {url}
 *   GET /cyan/album/{id}             → {tracks}
 *
 * ── cyan-dl API v0.2.x ──────────────────────────────────────────────────────
 * Endpoints are hash-named paths. Only the *download* endpoint is encrypted;
 * search / album / track are plain GETs carrying `X-Cyan-Request: 1`.
 *
 *   search    GET  /{SEARCH}?region=&search=
 *   album     GET  /{ALBUM}/{ASIN}
 *   track     GET  /{TRACK}/{ASIN}
 *   download  POST /{DOWNLOAD}/{ASIN}      ← sealed request, layered response
 *
 * Download request sealing:
 *   1. Generate an ephemeral ECDH P-256 key pair + 32-byte nonce.
 *   2. Send `X-Cyan-Context: 1.{nonce_b64url}.{clientPub_b64url}`.
 *   3. Derive AES-256-GCM key = HKDF-SHA256(ECDH(clientPriv, SERVER_PUB),
 *        salt = header.salt, info = "cyan-request-v1").
 *   4. Encrypt the JSON payload (padded to >= 64 chars with spaces) with
 *        iv = header.iv[0..12), aad = ["cyan-request",1,respAad,header,serverPubB64].
 *   5. Body = pack(header, ciphertext), base64url.
 *
 * Download response: plain JSON whose `stream.resource` is a packed blob in the
 * same wire format. Its ciphertext is wrapped in 5 AES-GCM layers keyed by
 * HKDF-SHA256(ECDH(clientPriv, resourceHeader.publicKey),
 *   salt = resourceHeader.salt, info = "cyan-response-v1-layer-{i}")
 * with iv = resourceHeader.iv[i*12 .. i*12+12) and aad = [respAad, i].
 *
 * The wire format is `prefix(32) || parts permuted by prefix`, where the part
 * sizes are [1, 8, 65, 32, 60, ciphertext, suffix], every part except the
 * ciphertext is XOR-masked with a keystream derived from the prefix, and the
 * permutation is a Fisher–Yates shuffle seeded from the prefix.
 */
object CyanDlAddon {

    // ── Constants ────────────────────────────────────────────────────────────
    private const val BASE_URL = "https://cyan-dl.pages.dev"
    private const val ADDON_ID = "com.cncverse.cyandl"
    private const val VERSION  = "1.1.0"

    // Endpoint route table (from the app's bundled route module).
    private const val EP_SEARCH   = "/ce82bb99ef5e047435c272b55b5757c70c5639ad"
    private const val EP_RESOLVE  = "/96646874c9b2f48d3732da0b48602c24daab98db"
    private const val EP_ALBUM    = "/3442b928952037e0f38ee5e5236278083bfa8af9"
    private const val EP_TRACK    = "/ce44704f872ced30971181e3dc041b79cca75337"
    private const val EP_DOWNLOAD = "/f02fcc2b3c7f54fa0bf14d65ae96f07fc74f430b"
    private const val EP_BATCH    = "/859e961c60716f8b57d16fd548e4a140fb95f285"

    /** Static server ECDH P-256 public key (uncompressed point, base64url). */
    private const val SERVER_PUB_B64 =
        "BL2cBzBSEvtYmcGtvnkBr4z_wx9aFasKWlr11BcD9vOKBeMBsZbermo56_RfeBpcmMtuzrN5j6vd2OdAFIGaeTg"

    private const val LAYERS        = 5
    private const val PREFIX_LEN    = 32
    private const val FIXED_LEN     = 166          // 1 + 8 + 65 + 32 + 60
    private const val MAX_BLOB      = 1024 * 1024
    private const val EXPIRES_MS    = 120_000L
    private const val MIN_PLAINTEXT = 64

    /** Index of the response being opened; always 0 outside the batch endpoint. */
    private const val RESPONSE_INDEX = 0

    private val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    @Volatile var region: String = "IN"
    @Volatile var codec: String = "flac"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** Plain encoder used where the output has to match `JSON.stringify` byte-for-byte. */
    private val wireJson = Json { prettyPrint = false }

    // ── HTTP client (reuses the bridge's CIO engine) ─────────────────────────
    private val client by lazy {
        HttpClient(io.ktor.client.engine.cio.CIO) {
            install(io.ktor.client.plugins.HttpTimeout) {
                requestTimeoutMillis = 20_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis  = 20_000
            }
            // Don't install ContentNegotiation — we parse raw text so we control error handling
        }
    }

    // ── Eclipse routes ───────────────────────────────────────────────────────

    fun Routing.cyanDlRoutes() {
        // Manifest
        get("/cyan/manifest.json") {
            val base = ServerState.publicBaseUrl.ifBlank {
                "http://127.0.0.1:${ServerState.serverPort}"
            }
            info("[CyanDL] manifest.json requested (base=$base)")
            call.respondText(manifestJson(base), ContentType.Application.Json)
        }
        // Search
        get("/cyan/search") {
            val q = call.request.queryParameters["q"] ?: ""
            if (q.isBlank()) {
                info("[CyanDL] search called with empty query")
                call.respondText("{\"tracks\":[],\"albums\":[]}", ContentType.Application.Json)
                return@get
            }
            info("[CyanDL] search q='$q' region=$region")
            // Eclipse repeats the same search several times per user action — serve repeats
            // from cache so the upstream only sees one request.
            val result = AddonCache.get("cyan:search:$region:$q") { search(q) }
            info("[CyanDL] search result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Stream
        get("/cyan/stream/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            info("[CyanDL] stream id=$id")
            val result = AddonCache.get("cyan:stream:$region:$id", AddonCache.STREAM_TTL_MS) { stream(id) }
            info("[CyanDL] stream result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
        // Album detail
        get("/cyan/album/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            info("[CyanDL] album id=$id")
            val result = AddonCache.get("cyan:album:$region:$id") { album(id) }
            info("[CyanDL] album result: ${result.take(200)}…")
            call.respondText(result, ContentType.Application.Json)
        }
    }

    // ── Manifest ─────────────────────────────────────────────────────────────

    private fun manifestJson(baseUrl: String): String = json.encodeToString(buildJsonObject {
        put("id", ADDON_ID)
        put("name", "CyanDL Music")
        put("version", VERSION)
        put("description", "Lossless music from Amazon Music via cyan-dl")
        put("icon", "$BASE_URL/favicon.ico")
        put("manifestUrl", "$baseUrl/cyan/manifest.json")
        putJsonArray("resources") {
            add("search")
            add("stream")
            add("album")
        }
        putJsonArray("types") { add("track"); add("album") }
        put("contentType", "audio")
        putJsonArray("settings") {
            addJsonObject {
                put("key", "region")
                put("type", "select")
                put("label", "Region")
                put("default", "IN")
                putJsonArray("options") {
                    for (r in listOf("IN", "US", "GB", "DE", "JP", "BR", "FR", "IT", "ES", "MX", "AU", "CA"))
                        addJsonObject { put("value", r); put("label", r) }
                }
            }
            addJsonObject {
                put("key", "codec")
                put("type", "select")
                put("label", "Codec")
                put("default", "flac")
                putJsonArray("options") {
                    addJsonObject { put("value", "flac"); put("label", "FLAC (lossless)") }
                    addJsonObject { put("value", "aac"); put("label", "AAC") }
                    addJsonObject { put("value", "mp3"); put("label", "MP3") }
                }
            }
        }
    })

    // ── Plain GET helper (search / album / track are unsealed) ───────────────

    private suspend fun plainGet(path: String, params: Map<String, String> = emptyMap()): String {
        val url = "$BASE_URL$path"
        val resp = client.get(url) {
            params.forEach { (k, v) -> parameter(k, v) }
            header("X-Cyan-Request", "1")
            header(HttpHeaders.UserAgent, UA)
            header(HttpHeaders.Referrer, "$BASE_URL/")
            header(HttpHeaders.Accept, "*/*")
            header(HttpHeaders.Origin, BASE_URL)
        }
        val body = resp.bodyAsText()
        if (!resp.status.isSuccess()) {
            throw IllegalStateException("GET $path → ${resp.status}: ${body.take(200)}")
        }
        return body
    }

    // ── Search ───────────────────────────────────────────────────────────────

    private suspend fun search(query: String): String {
        val reg = region
        return try {
            info("[CyanDL] search: GET $EP_SEARCH?region=$reg&search=$query")
            val body = plainGet(EP_SEARCH, mapOf("region" to reg, "search" to query))
            info("[CyanDL] search response body=${body.take(300)}")
            val parsed = json.parseToJsonElement(body).jsonObject

            // cyan-dl: { region, albums: [{asin, title, artist, thumbnail_url}],
            //            songs:  [{asin, title, artist, duration, thumbnail_url}] }
            // Eclipse:  { tracks: [{id, title, artist, duration?, artworkURL?}],
            //             albums: [{id, title, artist, artworkURL?}] }

            val albums = parsed["albums"]?.jsonArray?.map { a ->
                val obj = a.jsonObject
                buildJsonObject {
                    put("id", "album:${obj.str("asin")}")
                    put("title", obj.str("title"))
                    put("artist", obj.str("artist"))
                    obj["thumbnail_url"]?.jsonPrimitive?.contentOrNull?.let { put("artworkURL", it) }
                }
            } ?: emptyList()

            val tracks = parsed["songs"]?.jsonArray?.map { s ->
                val obj = s.jsonObject
                buildJsonObject {
                    put("id", "track:${obj.str("asin")}")
                    put("title", obj.str("title"))
                    put("artist", obj.str("artist"))
                    obj["duration"]?.jsonPrimitive?.intOrNull?.let { put("duration", it * 1000) } // Eclipse expects ms
                    obj["thumbnail_url"]?.jsonPrimitive?.contentOrNull?.let { put("artworkURL", it) }
                }
            } ?: emptyList()

            json.encodeToString(buildJsonObject {
                putJsonArray("tracks") { tracks.forEach { add(it) } }
                putJsonArray("albums") { albums.forEach { add(it) } }
            })
        } catch (e: Exception) {
            error("[CyanDL] search failed: ${e.stackTraceToString().take(500)}")
            """{"tracks":[],"albums":[],"error":"${e.message?.replace("\"", "'")}"}"""
        }
    }

    // ── Album detail (plain GET) ─────────────────────────────────────────────

    private suspend fun album(rawId: String): String {
        val asin = rawId.removePrefix("album:")
        return try {
            info("[CyanDL] album: GET $EP_ALBUM/$asin region=$region")
            val body = plainGet("$EP_ALBUM/$asin", mapOf("region" to region))
            info("[CyanDL] album response=${body.take(300)}")
            val parsed = json.parseToJsonElement(body).jsonObject

            // Be tolerant about where the album payload sits.
            val albumObj = parsed["album"]?.jsonObject ?: parsed
            val tagObj   = parsed["metadata"]?.jsonObject?.get("tags")?.jsonObject

            val trackArr = parsed["tracks"]?.jsonArray
                ?: parsed["songs"]?.jsonArray
                ?: albumObj["tracks"]?.jsonArray
                ?: albumObj["songs"]?.jsonArray

            val tracks = trackArr?.mapIndexed { i, t ->
                val obj = t.jsonObject
                buildJsonObject {
                    put("id", "track:${obj.str("asin")}")
                    put("title", obj.str("title"))
                    put("artist", obj.str("artist").ifBlank { albumObj.str("artist") })
                    obj["duration"]?.jsonPrimitive?.intOrNull?.let { put("duration", it * 1000) }
                    (obj["thumbnail_url"] ?: obj["artwork_url"])?.jsonPrimitive?.contentOrNull
                        ?.let { put("artworkURL", it) }
                    put("trackNumber", obj["track_number"]?.jsonPrimitive?.intOrNull ?: (i + 1))
                }
            } ?: emptyList()

            val title = albumObj["title"]?.jsonPrimitive?.contentOrNull
                ?: tagObj?.get("album")?.jsonPrimitive?.contentOrNull
                ?: asin
            val artist = albumObj["artist"]?.jsonPrimitive?.contentOrNull
                ?: tagObj?.get("album_artist")?.jsonPrimitive?.contentOrNull
                ?: tagObj?.get("artist")?.jsonPrimitive?.contentOrNull
                ?: ""
            val art = (albumObj["thumbnail_url"] ?: albumObj["artwork_url"])?.jsonPrimitive?.contentOrNull
                ?: parsed["metadata"]?.jsonObject?.get("artwork_candidates")
                    ?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull

            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", title)
                put("artist", artist)
                art?.let { put("artworkURL", it) }
                putJsonArray("tracks") { tracks.forEach { add(it) } }
            })
        } catch (e: Exception) {
            error("[CyanDL] album failed for $rawId: ${e.stackTraceToString().take(500)}")
            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", asin)
                put("error", e.message ?: "Failed to fetch album")
                putJsonArray("tracks") {}
            })
        }
    }

    // ── Stream (sealed POST to the download endpoint) ────────────────────────

    private suspend fun stream(rawId: String): String {
        val asin = rawId.removePrefix("track:")
        return try {
            // Two upstream calls at most. The service rate-limits aggressively —
            // walking a long parameter ladder gets every later request, search
            // included, answered with INVALID_REQUEST — and a decryption failure
            // is deterministic, so retrying one is pointless.
            val attempts = listOf(
                mapOf("region" to region, "codec" to codec, "quality" to "best"),
                mapOf("region" to region, "codec" to codec, "quality" to "best", "fallback" to "1")
            )

            var lastErr: String? = null
            for ((idx, params) in attempts.withIndex()) {
                info("[CyanDL] stream: download attempt ${idx + 1} asin=$asin params=$params")
                val session = CyanSession()
                val respBody = session.sealedPost("$EP_DOWNLOAD/$asin", params)
                info("[CyanDL] stream: download response=${respBody.take(300)}")

                val parsed = json.parseToJsonElement(respBody).jsonObject
                val code = parsed["code"]?.jsonPrimitive?.contentOrNull
                if (code != null) {
                    lastErr = "$code: ${parsed["error"]?.jsonPrimitive?.contentOrNull ?: ""}"
                    warn("[CyanDL] stream: server returned $lastErr")
                    // Only a format problem is worth a second shape; anything else
                    // (including rate limiting) stops here.
                    if (code == "FORMAT_UNAVAILABLE" && idx < attempts.lastIndex) continue
                    throw IllegalStateException(lastErr)
                }

                val streamObj = parsed["stream"]?.jsonObject
                    ?: throw IllegalStateException("No stream object in response")
                val resource = streamObj["resource"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("No stream.resource in response")

                val opened = session.openResource(resource, parsed)
                val cdnUrl = opened["cdn_url"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("No cdn_url in the opened resource: ${opened.keys}")
                val trackKey = opened["track_key"]?.jsonPrimitive?.contentOrNull
                info(
                    "[CyanDL] stream: opened resource keys=${opened.keys} " +
                        "cdn_url=${cdnUrl.take(140)} " +
                        "track_key=${if (trackKey.isNullOrBlank()) "absent" else "present(${trackKey.length} chars)"} " +
                        "init_range=${opened["init_range"]} " +
                        "media_ranges=${opened["media_ranges"].toString().take(160)}"
                )

                val tags = parsed["metadata"]?.jsonObject?.get("tags")?.jsonObject
                return json.encodeToString(buildJsonObject {
                    put("url", cdnUrl)
                    put("format", streamObj["codec"]?.jsonPrimitive?.contentOrNull ?: codec)
                    put("quality", "lossless")
                    streamObj["bit_depth"]?.jsonPrimitive?.intOrNull?.let { put("bitDepth", it) }
                    streamObj["sample_rate_hz"]?.jsonPrimitive?.intOrNull?.let { put("sampleRate", it) }
                    trackKey?.let { put("trackKey", it) }
                    opened["init_range"]?.let { put("initRange", it) }
                    opened["media_ranges"]?.let { put("mediaRanges", it) }
                    tags?.get("title")?.jsonPrimitive?.contentOrNull?.let { put("title", it) }
                    tags?.get("artist")?.jsonPrimitive?.contentOrNull?.let { put("artist", it) }
                    tags?.get("album")?.jsonPrimitive?.contentOrNull?.let { put("album", it) }
                    parsed["metadata"]?.jsonObject?.get("artwork_candidates")
                        ?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
                        ?.let { put("artworkURL", it) }
                })
            }
            throw IllegalStateException(lastErr ?: "All download attempts failed")
        } catch (e: Exception) {
            error("[CyanDL] stream failed for $rawId: ${e.stackTraceToString().take(500)}")
            """{"error":"${e.message?.replace("\"", "'")}"}"""
        }
    }

    // ── Crypto session ───────────────────────────────────────────────────────

    /**
     * One ephemeral ECDH session: seals a single download request and opens the
     * layered `stream.resource` from its response.
     */
    private class CyanSession {
        private val kp: KeyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        private val nonce: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val nonceB64: String = b64UrlEncode(nonce)
        private val clientPubB64: String = b64UrlEncode(encodeEcPublicKey(kp.public))

        /** The `cyan-response` AAD base string; depends only on the request URL + nonce. */
        private var respAad: String = ""

        suspend fun sealedPost(path: String, params: Map<String, String>): String {
            // The client strips the query string and moves params into the sealed body,
            // so the AAD is built over the path with an empty search component.
            respAad = jsonArr(
                jsonStr("cyan-response"), "1", jsonStr("POST"),
                jsonStr(BASE_URL), jsonStr(path), jsonStr(""), jsonStr(nonceB64)
            )

            val payload = buildString {
                append("{\"params\":{")
                params.entries.forEachIndexed { i, (k, v) ->
                    if (i > 0) append(',')
                    append(jsonStr(k)).append(':').append(jsonStr(v))
                }
                append("}}")
            }

            val body = seal(payload)

            val resp = client.post("$BASE_URL$path") {
                header("X-Cyan-Request", "1")
                header("X-Cyan-Context", "1.$nonceB64.$clientPubB64")
                header(HttpHeaders.ContentType, "application/octet-stream")
                header(HttpHeaders.UserAgent, UA)
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Accept, "*/*")
                header(HttpHeaders.Origin, BASE_URL)
                setBody(body)
            }
            val text = resp.bodyAsText()
            if (!resp.status.isSuccess() && text.isBlank()) {
                throw IllegalStateException("POST $path → ${resp.status}")
            }
            return text
        }

        /** Build the sealed, packed, base64url request body. */
        private fun seal(payloadJson: String): String {
            val plaintext = payloadJson.padEnd(MIN_PLAINTEXT, ' ').toByteArray(Charsets.UTF_8)

            val rnd = SecureRandom()
            val salt = ByteArray(32).also { rnd.nextBytes(it) }
            val iv   = ByteArray(60).also { rnd.nextBytes(it) }
            val prefix = ByteArray(PREFIX_LEN).also { rnd.nextBytes(it) }
            val suffix = ByteArray(16 + (prefix[0].toInt() and 63)).also { rnd.nextBytes(it) }
            val packet = b64UrlEncode(prefix + suffix)

            val expires = System.currentTimeMillis() + EXPIRES_MS
            val saltB64 = b64UrlEncode(salt)
            val ivB64   = b64UrlEncode(iv)

            // Header JSON with the exact key order the server authenticates over.
            val headerJson = "{\"v\":1,\"expires\":$expires," +
                "\"publicKey\":${jsonStr(clientPubB64)}," +
                "\"salt\":${jsonStr(saltB64)}," +
                "\"iv\":${jsonStr(ivB64)}," +
                "\"packet\":${jsonStr(packet)}}"

            val aad = jsonArr(
                jsonStr("cyan-request"), "1",
                jsonStr(respAad), headerJson, jsonStr(SERVER_PUB_B64)
            ).toByteArray(Charsets.UTF_8)

            val serverPub = decodeEcPublicKey(b64UrlDecode(SERVER_PUB_B64))
            val key = deriveKey(serverPub, salt, "cyan-request-v1")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv.copyOfRange(0, 12)))
            cipher.updateAAD(aad)
            val ciphertext = cipher.doFinal(plaintext)

            return pack(prefix, suffix, expires, clientPubB64, saltB64, ivB64, ciphertext)
        }

        /**
         * Unpack `stream.resource` and peel its 5 AES-GCM layers, returning the
         * decrypted descriptor: `{track_key, cdn_url, init_range, media_ranges}`.
         *
         * The per-layer AAD is not the request AAD but a *binding* digest over the
         * request AAD, the resource header and the response with `stream.resource`
         * removed, which is why the whole response object has to be passed in.
         */
        fun openResource(resource: String, response: JsonObject): JsonObject {
            val blob = b64UrlDecode(resource)
            if (blob.size < PREFIX_LEN + FIXED_LEN + 80 + 16) {
                throw IllegalStateException("resource blob too small (${blob.size})")
            }
            val prefix = blob.copyOfRange(0, PREFIX_LEN)
            val suffixLen = 16 + (prefix[0].toInt() and 63)
            val ctLen = blob.size - PREFIX_LEN - FIXED_LEN - suffixLen
            if (ctLen < 80 || ctLen > MAX_BLOB) {
                throw IllegalStateException("resource ciphertext length out of range ($ctLen)")
            }

            val sizes = intArrayOf(1, 8, 65, 32, 60, ctLen, suffixLen)
            val parts = arrayOfNulls<ByteArray>(7)
            var off = PREFIX_LEN
            for (idx in partOrder(prefix)) {
                val part = blob.copyOfRange(off, off + sizes[idx])
                if (idx != 5) descramble(part, prefix, idx)
                parts[idx] = part
                off += part.size
            }

            if (parts[0]!![0].toInt() != 1) throw IllegalStateException("bad resource version")
            if (parts[2]!![0].toInt() != 4) throw IllegalStateException("bad resource peer key")

            val peerRaw = parts[2]!!
            val salt    = parts[3]!!
            val iv      = parts[4]!!
            val data    = parts[5]!!
            val suffix  = parts[6]!!

            // Rebuild the resource header exactly as the web client does, because
            // it is hashed into the binding below.
            var bits = 0L
            for (i in 0 until 8) bits = (bits shl 8) or (parts[1]!![i].toLong() and 0xFF)
            val expires = java.lang.Double.longBitsToDouble(bits)
            val headerJson = "{\"v\":1,\"expires\":${jsNumber(expires)}," +
                "\"publicKey\":${jsonStr(b64UrlEncode(peerRaw))}," +
                "\"salt\":${jsonStr(b64UrlEncode(salt))}," +
                "\"iv\":${jsonStr(b64UrlEncode(iv))}," +
                "\"packet\":${jsonStr(b64UrlEncode(prefix + suffix))}}"

            // `plain` is the response with stream.resource dropped, key order intact.
            val plain = buildJsonObject {
                for ((k, v) in response) {
                    if (k == "stream" && v is JsonObject) {
                        putJsonObject("stream") {
                            for ((sk, sv) in v) if (sk != "resource") put(sk, sv)
                        }
                    } else {
                        put(k, v)
                    }
                }
            }

            // binding = base64url(SHA-256(JSON.stringify([aadBase, header, index, plain])))
            // The client declares binding(aadBase, header, plain, index) but serialises
            // its arguments as [1st, 2nd, 4th, 3rd], so the response index lands third.
            // It is 0 for a single request; only the batch endpoint sends anything else.
            val bindingPayload = "[" + jsonStr(respAad) + "," + headerJson + ",$RESPONSE_INDEX," +
                wireJson.encodeToString(JsonObject.serializer(), plain) + "]"
            val binding = b64UrlEncode(
                MessageDigest.getInstance("SHA-256").digest(bindingPayload.toByteArray(Charsets.UTF_8))
            )

            val peer = decodeEcPublicKey(peerRaw)
            val keys = (0 until LAYERS).map {
                deriveKey(peer, salt, "cyan-response-v1-layer-$it")
            }

            // Layers are peeled outermost first: 4, 3, 2, 1, 0.
            var buf = data
            for (i in (LAYERS - 1) downTo 0) {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys[i], "AES"),
                    GCMParameterSpec(128, iv.copyOfRange(i * 12, i * 12 + 12)))
                c.updateAAD(jsonArr(jsonStr(binding), i.toString()).toByteArray(Charsets.UTF_8))
                buf = c.doFinal(buf)
            }
            return json.parseToJsonElement(String(buf, Charsets.UTF_8)).jsonObject
        }

        /** ECDH(ourPriv, peer) → HKDF-SHA256(salt, info) → 32-byte AES key. */
        private fun deriveKey(peer: PublicKey, salt: ByteArray, info: String): ByteArray {
            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(kp.private)
            ka.doPhase(peer, true)
            return hkdfSha256(ka.generateSecret(), salt, info.toByteArray(Charsets.UTF_8), 32)
        }
    }

    // ── Wire format: pack / order / scramble ─────────────────────────────────

    /**
     * Fisher–Yates permutation of the 7 part indices, seeded from the
     * plaintext 32-byte prefix.
     */
    private fun partOrder(prefix: ByteArray): IntArray {
        val order = intArrayOf(0, 1, 2, 3, 4, 5, 6)
        for (i in 6 downTo 1) {
            val a = prefix[i].toInt() and 0xFF
            val b = prefix[31 - i].toInt() and 0xFF
            val j = (a + b * 256) % (i + 1)
            val t = order[i]; order[i] = order[j]; order[j] = t
        }
        return order
    }

    private fun keystreamByte(prefix: ByteArray, i: Int, idx: Int): Int {
        val p = prefix[(i + idx * 7) % 32].toInt() and 0xFF
        return (p + i * 29 + idx * 53) and 0xFF
    }

    private fun descramble(part: ByteArray, prefix: ByteArray, idx: Int) {
        for (i in part.indices) {
            part[i] = ((part[i].toInt() and 0xFF) xor keystreamByte(prefix, i, idx)).toByte()
        }
    }

    private fun pack(
        prefix: ByteArray,
        suffix: ByteArray,
        expires: Long,
        pubB64: String,
        saltB64: String,
        ivB64: String,
        ciphertext: ByteArray
    ): String {
        // JS writes `expires` as a big-endian IEEE-754 double.
        val expiresBytes = ByteArray(8)
        val bits = java.lang.Double.doubleToRawLongBits(expires.toDouble())
        for (i in 0 until 8) expiresBytes[i] = ((bits ushr (56 - i * 8)) and 0xFF).toByte()

        val parts = arrayOf(
            byteArrayOf(1),
            expiresBytes,
            b64UrlDecode(pubB64),
            b64UrlDecode(saltB64),
            b64UrlDecode(ivB64),
            ciphertext,
            suffix
        )

        val out = ByteArray(PREFIX_LEN + FIXED_LEN + ciphertext.size + suffix.size)
        System.arraycopy(prefix, 0, out, 0, PREFIX_LEN)
        var off = PREFIX_LEN
        for (idx in partOrder(prefix)) {
            val part = parts[idx]
            if (idx == 5) {
                System.arraycopy(part, 0, out, off, part.size)
            } else {
                for (i in part.indices) {
                    out[off + i] = ((part[i].toInt() and 0xFF) xor keystreamByte(prefix, i, idx)).toByte()
                }
            }
            off += part.size
        }
        return b64UrlEncode(out)
    }

    // ── base64url ────────────────────────────────────────────────────────────

    private fun b64UrlEncode(b: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    private fun b64UrlDecode(s: String): ByteArray =
        Base64.getUrlDecoder().decode(s)

    // ── JSON helpers (must match JS JSON.stringify byte-for-byte) ────────────

    private fun jsonStr(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"'      -> sb.append("\\\"")
                '\\'     -> sb.append("\\\\")
                '\n'     -> sb.append("\\n")
                '\r'     -> sb.append("\\r")
                '\t'     -> sb.append("\\t")
                '\b'     -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else     -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Join pre-rendered JSON fragments into an array literal. */
    private fun jsonArr(vararg items: String): String = items.joinToString(",", "[", "]")

    /** Render a double the way `JSON.stringify` would — integral values without a point. */
    private fun jsNumber(d: Double): String =
        if (d.isFinite() && d == Math.floor(d) && Math.abs(d) <= 9.007199254740992E15)
            d.toLong().toString()
        else
            d.toString()

    // ── EC key encoding/decoding (uncompressed point format) ─────────────────

    private fun encodeEcPublicKey(key: PublicKey): ByteArray {
        // Export as X.509 SubjectPublicKeyInfo, then take the uncompressed point
        // (04 || X(32) || Y(32) for P-256), which is the trailing 65 bytes.
        return key.encoded.takeLast(65).toByteArray()
    }

    private fun decodeEcPublicKey(raw: ByteArray): PublicKey {
        require(raw.size == 65 && raw[0] == 0x04.toByte()) {
            "expected a 65-byte uncompressed P-256 point, got ${raw.size}"
        }
        val kf = KeyFactory.getInstance("EC")
        // DER SubjectPublicKeyInfo header for prime256v1 plus the BIT STRING prologue.
        val header = byteArrayOf(
            0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(),
            0x48, 0xce.toByte(), 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
            0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07,
            0x03, 0x42, 0x00
        )
        return kf.generatePublic(java.security.spec.X509EncodedKeySpec(header + raw))
    }

    // ── HKDF-SHA256 ──────────────────────────────────────────────────────────

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val saltKey = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(saltKey, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        val hashLen = 32
        val n = (length + hashLen - 1) / hashLen
        var t = ByteArray(0)
        val okm = ByteArray(length)
        var offset = 0
        for (i in 1..n) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(byteArrayOf(i.toByte()))
            t = mac.doFinal()
            val copyLen = minOf(hashLen, length - offset)
            System.arraycopy(t, 0, okm, offset, copyLen)
            offset += copyLen
        }
        return okm
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull ?: ""
}
