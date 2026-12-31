package com.cncverse.stremiobridge.plugin

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * The clear keys of an extension's DRM link, as the DASH relay takes them: "id:key", or "id1:key1,id2:key2", in hex.
 *
 * CloudStream's link has room for one id and one key, and the app pastes both into a key set:
 * `{"keys":[{"kty":"oct","k":"<key>","kid":"<id>"}]}`. Channels with a key per quality and one for the sound need more, so
 * extensions (Jio Tv +) put the rest of the set into the key field: `K1","kid":"ID1"},{"kty":"oct","k":"K2`, with the id of the
 * last one in the id field. Read as one Base64 key that failed, and the player was handed the encrypted channel. The set is
 * therefore put together the way the app does it, and every pair is read from it.
 */
internal object ClearKeys {
    private val KEY = Regex("\"k\"\\s*:\\s*\"([^\"]+)\"")
    private val KID = Regex("\"kid\"\\s*:\\s*\"([^\"]+)\"")
    private val HEX = Regex("(?:[0-9a-fA-F]{2})+")

    fun hexPairs(kid: String?, key: String?): String? {
        if (kid.isNullOrBlank() || key.isNullOrBlank()) return null
        return "{\"kty\":\"oct\",\"k\":\"${key.trim()}\",\"kid\":\"${kid.trim()}\"}".split('}')
            .mapNotNull { one ->
                val id = KID.find(one)?.groupValues?.get(1)?.let(::toHex) ?: return@mapNotNull null
                val value = KEY.find(one)?.groupValues?.get(1)?.let(::toHex) ?: return@mapNotNull null
                "$id:$value"
            }
            .distinct().joinToString(",").ifEmpty { null }
    }

    /** Base64 (either alphabet, with or without padding) or already hex, also written like a UUID. Null when it is neither. */
    @OptIn(ExperimentalEncodingApi::class)
    private fun toHex(value: String): String? {
        val plain = value.trim().replace("-", "")
        if (HEX.matches(plain)) return plain.lowercase()
        val text = value.trim().replace('+', '-').replace('/', '_').trimEnd('=')
        return runCatching { Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(text) }.getOrNull()
            ?.joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
    }
}
