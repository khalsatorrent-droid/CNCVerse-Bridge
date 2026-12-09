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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 */
object CyanDlAddon {

    // ── Constants ────────────────────────────────────────────────────────────
    private const val API_HASH = "ce82bb99ef5e047435c272b55b5757c70c5639ad"
    private const val BASE_URL = "https://cyan-dl.pages.dev"
    private const val API_URL  = "$BASE_URL/$API_HASH"
    private const val ADDON_ID = "com.cncverse.cyandl"
    private const val VERSION  = "1.0.0"

    @Volatile var region: String = "IN"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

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

    // ── Crypto session for non-search API calls ──────────────────────────────
    private val cryptoMutex = Mutex()
    @Volatile private var cryptoSession: CryptoSession? = null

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

    // ── Search (plain GET — no crypto needed) ────────────────────────────────

    private suspend fun search(query: String): String {
        val reg = region
        return try {
            info("[CyanDL] search: GET $API_URL?region=$reg&search=$query")
            val resp = client.get(API_URL) {
                parameter("region", reg)
                parameter("search", query)
                header("x-cyan-request", "1")
                header(HttpHeaders.UserAgent, "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Safari/537.36")
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Accept, "*/*")
                header(HttpHeaders.Origin, BASE_URL)
            }
            val body = resp.bodyAsText()
            info("[CyanDL] search response status=${resp.status} body=${body.take(300)}")
            val parsed = json.parseToJsonElement(body).jsonObject

            // Cyan-dl returns: { region, albums: [{asin, title, artist, thumbnail_url}], songs: [{asin, title, artist, duration, thumbnail_url}] }
            // Eclipse wants:   { tracks: [{id, title, artist, album?, duration?, artworkURL?}], albums: [{id, title, artist, artworkURL?}] }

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

    // ── Album detail (uses crypto POST) ──────────────────────────────────────

    private suspend fun album(rawId: String): String {
        val asin = rawId.removePrefix("album:")
        return try {
            info("[CyanDL] album: fetching crypto session for asin=$asin")
            val session = getOrCreateSession()
            info("[CyanDL] album: crypto session ready, sending encrypted request")
            val payload = buildJsonObject {
                put("type", "album")
                put("asin", asin)
                put("region", region)
            }
            val resp = session.encryptedPost(payload)
            info("[CyanDL] album: decrypted response=${resp.take(300)}")
            val parsed = json.parseToJsonElement(resp).jsonObject

            // Convert to Eclipse format
            val tracks = parsed["tracks"]?.jsonArray?.mapIndexed { i, t ->
                val obj = t.jsonObject
                buildJsonObject {
                    put("id", "track:${obj.str("asin")}")
                    put("title", obj.str("title"))
                    put("artist", obj.str("artist"))
                    obj["duration"]?.jsonPrimitive?.intOrNull?.let { put("duration", it * 1000) }
                    obj["thumbnail_url"]?.jsonPrimitive?.contentOrNull?.let { put("artworkURL", it) }
                    put("trackNumber", i + 1)
                }
            } ?: emptyList()

            val title = parsed["title"]?.jsonPrimitive?.contentOrNull ?: asin
            val artist = parsed["artist"]?.jsonPrimitive?.contentOrNull ?: ""

            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", title)
                put("artist", artist)
                parsed["thumbnail_url"]?.jsonPrimitive?.contentOrNull?.let { put("artworkURL", it) }
                putJsonArray("tracks") { tracks.forEach { add(it) } }
            })
        } catch (e: Exception) {
            error("[CyanDL] album failed for $rawId: ${e.stackTraceToString().take(500)}")
            // Fallback: return a minimal object so Eclipse doesn't break
            json.encodeToString(buildJsonObject {
                put("id", rawId)
                put("title", asin)
                put("error", e.message ?: "Failed to fetch album")
                putJsonArray("tracks") {}
            })
        }
    }

    // ── Stream (uses crypto POST to get download/stream URL) ─────────────────

    private suspend fun stream(rawId: String): String {
        val asin = rawId.removePrefix("track:")
        return try {
            info("[CyanDL] stream: fetching crypto session for asin=$asin")
            val session = getOrCreateSession()
            info("[CyanDL] stream: crypto session ready, sending encrypted request")
            val payload = buildJsonObject {
                put("type", "track")
                put("asin", asin)
                put("region", region)
                put("codec", "flac")
                put("quality", "best")
            }
            val resp = session.encryptedPost(payload)
            info("[CyanDL] stream: decrypted response=${resp.take(300)}")
            val parsed = json.parseToJsonElement(resp).jsonObject

            // The response should contain a URL for the audio
            val url = parsed["url"]?.jsonPrimitive?.contentOrNull
                ?: parsed["streamUrl"]?.jsonPrimitive?.contentOrNull
                ?: parsed["downloadUrl"]?.jsonPrimitive?.contentOrNull

            info("[CyanDL] stream: found url=$url streamUrl=${parsed["streamUrl"]?.jsonPrimitive?.contentOrNull} downloadUrl=${parsed["downloadUrl"]?.jsonPrimitive?.contentOrNull}")
            if (url != null) {
                json.encodeToString(buildJsonObject {
                    put("url", url)
                    put("format", "flac")
                    put("quality", "lossless")
                })
            } else {
                // Try the download type explicitly
                val dlPayload = buildJsonObject {
                    put("type", "download")
                    put("asin", asin)
                    put("region", region)
                    put("codec", "flac")
                    put("quality", "best")
                }
                val dlResp = session.encryptedPost(dlPayload)
                val dlParsed = json.parseToJsonElement(dlResp).jsonObject
                val dlUrl = dlParsed["url"]?.jsonPrimitive?.contentOrNull
                    ?: dlParsed["streamUrl"]?.jsonPrimitive?.contentOrNull
                    ?: dlParsed["downloadUrl"]?.jsonPrimitive?.contentOrNull

                json.encodeToString(buildJsonObject {
                    if (dlUrl != null) {
                        put("url", dlUrl)
                        put("format", "flac")
                        put("quality", "lossless")
                    } else {
                        put("error", "No stream URL in response")
                    }
                })
            }
        } catch (e: Exception) {
            error("[CyanDL] stream failed for $rawId: ${e.stackTraceToString().take(500)}")
            """{"error":"${e.message?.replace("\"", "'")}"}"""
        }
    }

    // ── Crypto session management ────────────────────────────────────────────

    private suspend fun getOrCreateSession(): CryptoSession {
        cryptoSession?.let { if (!it.isExpired()) return it }
        return cryptoMutex.withLock {
            cryptoSession?.let { if (!it.isExpired()) return it }
            CryptoSession().also { it.handshake(); cryptoSession = it }
        }
    }

    /**
     * ECDH + HKDF(SHA-256) + AES-GCM crypto session for cyan-dl API.
     *
     * Protocol:
     * 1. Generate ECDH key pair (P-256)
     * 2. POST a "crsa" request with our public key
     * 3. Server responds with its public key
     * 4. Derive shared secret via ECDH
     * 5. Derive AES key via HKDF(SHA-256)
     * 6. For each request: encrypt payload with AES-GCM, send, decrypt response
     */
    private class CryptoSession {
        private val kp: KeyPair
        private var serverPublicKey: PublicKey? = null
        private var sharedSecret: ByteArray? = null
        private var aesKey: ByteArray? = null
        private val createdAt = System.currentTimeMillis()

        init {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
            kp = gen.generateKeyPair()
        }

        fun isExpired(): Boolean = System.currentTimeMillis() - createdAt > 25 * 60 * 1000 // 25 min

        /** Step 1–5: exchange keys with the server */
        suspend fun handshake() {
            info("[CyanDL] crypto: starting ECDH handshake with $API_URL")
            val pubBytes = encodeEcPublicKey(kp.public)
            val pubB64 = Base64.getEncoder().encodeToString(pubBytes)

            val body = json.encodeToString(buildJsonObject {
                put("type", "crsa")
                put("v", 1)
                put("publicKey", pubB64)
                put("region", region)
            })

            val resp = client.post(API_URL) {
                contentType(ContentType.Application.Json)
                header("x-cyan-request", "1")
                header(HttpHeaders.UserAgent, "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Safari/537.36")
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
                setBody(body)
            }

            val respBody = resp.bodyAsText()
            info("[CyanDL] crypto: handshake response status=${resp.status} body=${respBody.take(200)}")
            val respObj = json.parseToJsonElement(respBody).jsonObject
            val serverPubB64 = respObj["publicKey"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalStateException("No server public key in handshake response: $respBody")

            val serverPubBytes = Base64.getDecoder().decode(serverPubB64)
            serverPublicKey = decodeEcPublicKey(serverPubBytes)

            // Derive shared secret via ECDH
            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(kp.private)
            ka.doPhase(serverPublicKey, true)
            sharedSecret = ka.generateSecret()

            // Derive AES-256 key via HKDF-SHA256
            aesKey = hkdfSha256(sharedSecret!!, salt = ByteArray(32), info = "cyan-dl".toByteArray(), length = 32)
            info("[CyanDL] crypto: handshake complete, AES key derived")
        }

        /** Encrypt a JSON payload and POST it, then decrypt the response */
        suspend fun encryptedPost(payload: JsonObject): String {
            val key = aesKey ?: throw IllegalStateException("No AES key — handshake not done")

            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val plaintext = json.encodeToString(payload).toByteArray()

            // Encrypt
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val ciphertext = cipher.doFinal(plaintext)

            val expires = System.currentTimeMillis() / 1000 + 300 // 5 min from now
            val pubBytes = encodeEcPublicKey(kp.public)

            val reqBody = json.encodeToString(buildJsonObject {
                put("v", 1)
                put("expires", expires)
                put("publicKey", Base64.getEncoder().encodeToString(pubBytes))
                put("salt", Base64.getEncoder().encodeToString(salt))
                put("iv", Base64.getEncoder().encodeToString(iv))
                put("ciphertext", Base64.getEncoder().encodeToString(ciphertext))
            })

            val resp = client.post(API_URL) {
                contentType(ContentType.Application.Json)
                header("x-cyan-request", "1")
                header(HttpHeaders.UserAgent, "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Safari/537.36")
                header(HttpHeaders.Referrer, "$BASE_URL/")
                header(HttpHeaders.Origin, BASE_URL)
                header(HttpHeaders.Accept, "*/*")
                setBody(reqBody)
            }

            val respBody = resp.bodyAsText()
            info("[CyanDL] crypto: encrypted POST response status=${resp.status} body=${respBody.take(200)}")
            val respObj = json.parseToJsonElement(respBody).jsonObject

            // Decrypt response
            val respCiphertext = Base64.getDecoder().decode(
                respObj["ciphertext"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("No ciphertext in response")
            )
            val respIv = Base64.getDecoder().decode(
                respObj["iv"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("No IV in response")
            )

            val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
            decCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, respIv))
            val decrypted = decCipher.doFinal(respCiphertext)
            return String(decrypted)
        }
    }

    // ── EC key encoding/decoding (uncompressed point format) ─────────────────

    private fun encodeEcPublicKey(key: PublicKey): ByteArray {
        // Export as X.509 SubjectPublicKeyInfo, then extract the uncompressed point
        val encoded = key.encoded // X.509 format
        // The raw point is the last 65 bytes (04 + 32-byte X + 32-byte Y for P-256)
        return encoded.takeLast(65).toByteArray()
    }

    private fun decodeEcPublicKey(raw: ByteArray): PublicKey {
        val kf = KeyFactory.getInstance("EC")
        // If raw is an uncompressed point (65 bytes starting with 0x04), wrap in X.509
        val point = if (raw.size == 65 && raw[0] == 0x04.toByte()) raw else raw

        // Build X.509 SubjectPublicKeyInfo for P-256
        // This is the DER header for P-256 (secp256r1 / prime256v1) followed by the BIT STRING
        val header = byteArrayOf(
            0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(),
            0x48, 0xce.toByte(), 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
            0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07,
            0x03, 0x42, 0x00
        )
        val x509 = header + point
        return kf.generatePublic(java.security.spec.X509EncodedKeySpec(x509))
    }

    // ── HKDF-SHA256 ──────────────────────────────────────────────────────────

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        // Extract
        val mac = Mac.getInstance("HmacSHA256")
        val saltKey = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(saltKey, "HmacSHA256"))
        val prk = mac.doFinal(ikm)

        // Expand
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
