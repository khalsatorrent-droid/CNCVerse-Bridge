package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class PlayHeadTest {
    private val mb = 1024L * 1024
    private val now = 10_000_000L

    private fun at(readers: List<LongArray>, out: Long, lastPlayed: Long = -1, lastRead: Long = 0) =
        PlayHead.position(readers, out, now, lastPlayed, lastRead)

    @Test
    fun `one connection is where the viewer is, playing or paused`() {
        assertEquals(500 * mb, at(listOf(PlayHead.reader(500 * mb, now, 90 * mb)), 90 * mb))
        assertEquals(500 * mb, at(listOf(PlayHead.reader(500 * mb, now - 20 * 60_000, 90 * mb)), 90 * mb))
    }

    @Test
    fun `a paused player that looked at the end of the file is still where it was paused`() {
        val paused = PlayHead.reader(500 * mb, now - 300_000, 90 * mb)
        assertEquals(500 * mb, at(listOf(paused), 91 * mb, lastPlayed = -1, lastRead = 3_800 * mb))
    }

    @Test
    fun `connections left open do not count once the player went on elsewhere`() {
        // the log of 23 December: an old connection at 2024 MB, playback in short requests around 2500 MB
        val old = PlayHead.reader(2_024 * mb, now - 300_000, 90 * mb)
        assertEquals(2_500 * mb, at(listOf(old), 600 * mb, lastPlayed = 2_500 * mb), "between two requests")
        assertEquals(2_504 * mb, at(listOf(old, PlayHead.reader(2_504 * mb, now, 600 * mb)), 600 * mb, lastPlayed = 2_500 * mb))
        val justLeft = PlayHead.reader(2_024 * mb, now - 5_000, 590 * mb)
        assertEquals(2_504 * mb, at(listOf(justLeft, PlayHead.reader(2_504 * mb, now, 600 * mb)), 600 * mb))
    }

    @Test
    fun `a look at the index is no reason to delete what comes before it`() {
        val index = PlayHead.reader(3_800 * mb, now, 0).also { it[0] += 300_000 }
        assertEquals(false, PlayHead.isPlaying(listOf(index), index[0], -1))
        assertEquals(false, PlayHead.isPlaying(listOf(index), index[0], 500 * mb))
        val playing = PlayHead.reader(500 * mb, now, 0).also { it[0] += 9 * mb }
        assertEquals(true, PlayHead.isPlaying(listOf(playing), playing[0], -1))
        assertEquals(true, PlayHead.isPlaying(emptyList(), 520 * mb, 510 * mb), "short requests one after the other")
    }

    @Test
    fun `a connection set aside after a jump waits its turn, but what it needs is kept`() {
        val before = PlayHead.reader(2 * mb, now, 3 * mb).also { it[3] = 1L }
        val after = PlayHead.reader(900 * mb, now, 3 * mb)
        assertEquals(900 * mb, at(listOf(before, after), 3 * mb))
        assertEquals(2 * mb, PlayHead.position(listOf(before, after), 3 * mb, now, -1, 0, countAside = true))
        assertEquals(2 * mb, at(listOf(before), 3 * mb), "the only one left")
    }

    @Test
    fun `of several connections that read at once the first one counts`() {
        val r = (0..4).map { PlayHead.reader((100L + it * 4) * mb, now, 50 * mb) }
        assertEquals(100 * mb, at(r, 52 * mb))
    }

    @Test
    fun `the last played position follows short requests, seeks too, but not a look at the index`() {
        val p = PlayHead.LastPlayed()
        assertEquals(-1, p.at)
        p.ended(0, 300_000)
        p.ended(3_800 * mb, 3_801 * mb)
        assertEquals(300_000, p.at, "a look at the start and at the index: nothing has been watched yet")
        for (i in 0 until 5) p.ended((100L + i) * mb, (101L + i) * mb)
        assertEquals(105 * mb, p.at)
        p.ended(3_800 * mb, 3_801 * mb)
        assertEquals(105 * mb, p.at)
        for (i in 0 until 5) p.ended((900L + i) * mb, (901L + i) * mb)
        assertEquals(905 * mb, p.at, "a seek")
        p.ended(905 * mb, 905 * mb)
        assertEquals(905 * mb, p.at)
    }

    @Test
    fun `a look at the index is not the end of an episode, watching on near the end is`() {
        val total = 5_000 * mb
        val index = PlayHead.NearEnd()
        for (t in 0L..120_000L step 2_000L) assertFalse(index.reached(4_996 * mb + t / 40, total, 1_000 + t), "the index at the end")
        // then it plays: 1.6 MB a second from the start
        val e = PlayHead.NearEnd()
        assertFalse(e.reached(4_996 * mb, total, 1_000))
        var at = -1L
        for (sec in 0L..3_100L step 2L) if (e.reached(1 + sec * 16 * mb / 10, total, 10_000 + sec * 1000)) { at = sec; break }
        assertTrue(at in 2_555L..2_580L, "80 % are watched at 2500 s, a minute later the next one is prepared: $at")
        // paused right after a jump there
        val p = PlayHead.NearEnd()
        for (t in 0L..300_000L step 2_000L) assertFalse(p.reached(4_200 * mb, total, 1_000 + t))
    }
}
