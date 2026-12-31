package com.cncverse.stremiobridge.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ClearKeysTest {
    private val id1 = "000102030405060708090a0b0c0d0e0f"
    private val key1 = "101112131415161718191a1b1c1d1e1f"
    private val id2 = "fbfffefdfcfbfaf9f8f7f6f5f4f3f2f1"
    private val key2 = "202122232425262728292a2b2c2d2e2f"

    private fun b64(hex: String) = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    @Test fun oneKey() {
        assertEquals("$id1:$key1", ClearKeys.hexPairs(b64(id1), b64(key1)))
        assertEquals("$id2:$key2", ClearKeys.hexPairs(b64(id2).replace('-', '+').replace('_', '/') + "==", b64(key2) + "=="))
    }

    @Test fun hexAndUuid() {
        assertEquals("$id1:$key1", ClearKeys.hexPairs("00010203-0405-0607-0809-0A0B0C0D0E0F", key1))
    }

    /** Jio Tv + packs all the keys of a channel into the key field; the id field has the last one's. */
    @Test fun severalKeysInTheKeyField() {
        val packed = b64(key1) + "\",\"kid\":\"" + b64(id1) + "\"},{\"kty\":\"oct\",\"k\":\"" + b64(key2)
        assertEquals("$id1:$key1,$id2:$key2", ClearKeys.hexPairs(b64(id2), packed))
    }

    @Test fun nothingUsable() {
        assertNull(ClearKeys.hexPairs(null, b64(key1)))
        assertNull(ClearKeys.hexPairs(b64(id1), " "))
        assertNull(ClearKeys.hexPairs("not a key!", "neither!"))
    }
}
