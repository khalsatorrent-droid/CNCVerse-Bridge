package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StrictHostTest {
    private val mb = 1024.0 * 1024
    private fun id(v: Long): ByteArray { val n = if (v > 0xFFFFFF) 4 else if (v > 0xFF) 2 else 1; return ByteArray(n) { (v shr (8 * (n - 1 - it))).toByte() } }
    private fun el(i: Long, b: ByteArray): ByteArray = id(i) + byteArrayOf(0x10, 0, (b.size shr 8).toByte(), b.size.toByte()) + b
    private fun num(v: Long, n: Int) = ByteArray(n) { (v shr (8 * (n - 1 - it))).toByte() }

    @Test fun longStretchesOnlyWhereOneConnectionIsQuickEnough() {
        assertTrue(MediaServer.strictPart(3 * mb, 2 * mb) >= 24 * mb); assertTrue(MediaServer.strictPart(0.6 * mb, 2 * mb) <= 8 * mb)
        assertTrue(MediaServer.strictPart(0.0, 0.0) >= 2 * mb)
    }

    @Test fun proxiesComeBackWhenTheHostCollapses() {
        assertTrue(LanePlan.worthAgain(0.5 * mb, 2.2 * mb, 0.9 * mb, 62.0, 200_000))
        assertFalse(LanePlan.worthAgain(0.5 * mb, 2.2 * mb, 0.9 * mb, 62.0, 10_000), "too soon")
        assertFalse(LanePlan.worthAgain(2.6 * mb, 2.2 * mb, 5.0 * mb, 62.0, 200_000), "fast enough")
        assertFalse(LanePlan.worthAgain(0.8 * mb, 2.2 * mb, 0.9 * mb, 62.0, 200_000), "no better with them")
        assertFalse(LanePlan.worthAgain(0.5 * mb, 2.2 * mb, 0.9 * mb, 130.0, 200_000), "plenty in stock")
    }

    @Test fun placeOfTheIndex() {
        val total = 1_400_000_000L
        val front = el(0x1A45DFA3L, el(0x4282L, "matroska".toByteArray())) + id(0x18538067L) + byteArrayOf(0x01, -1, -1, -1, -1, -1, -1, -1)
        val mkv = front + el(0x114D9B74L, el(0x4DBBL, el(0x53ABL, id(0x1C53BB6BL)) + el(0x53ACL, num(1_399_000_000L, 8)))) + ByteArray(500)
        assertEquals(1_399_000_000L + front.size, FileFacts.indexAt(mkv, total))
        val ftyp = num(24, 4) + "ftypisom".toByteArray() + ByteArray(12)
        assertEquals(24L + 1_399_000_000L, FileFacts.indexAt(ftyp + num(1, 4) + "mdat".toByteArray() + num(1_399_000_000L, 8) + ByteArray(100), total))
        assertNull(FileFacts.indexAt(ftyp + num(900, 4) + "moov".toByteArray() + ByteArray(900), total), "in front already")
        assertNull(FileFacts.indexAt(ByteArray(1000), total)); assertNull(FileFacts.indexAt(ftyp + num(3, 4) + "xxxx".toByteArray() + ByteArray(50), total))
    }
}
