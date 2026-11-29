package com.cncverse.stremiobridge.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UsefulnessTest {
    private val day = 24L * 60 * 60 * 1000
    private fun stat(f: StreamTracker.Stat.() -> Unit) = StreamTracker.Stat("x", "X").apply(f)

    @Test
    fun `not asked for a week is unused, a new one is not judged`() {
        assertTrue(Usefulness.of(null, 10 * day).removable)
        assertFalse(Usefulness.of(null, 2 * day).removable)
    }

    @Test
    fun `the only source of links is needed, one that is never needed and never first is a duplicate`() {
        val needed = stat { totalRequests = 10; successRequests = 8; answers = 8; soleSource = 1; linksFound = 20; linksShown = 15 }
        assertEquals("Needed", Usefulness.of(needed, 30 * day).label)
        val dup = stat { totalRequests = 10; successRequests = 8; answers = 8; linksFound = 20; linksShown = 5; linksDuplicate = 15 }
        assertEquals("Duplicate", Usefulness.of(dup, 30 * day).label)
        assertTrue(Usefulness.of(dup, 30 * day).removable)
        val backup = stat { totalRequests = 10; successRequests = 8; answers = 8; firstPick = 3; linksFound = 20; linksShown = 15 }
        assertFalse(Usefulness.of(backup, 30 * day).removable)
    }

    @Test
    fun `dead, no titles and all hidden are removable`() {
        assertEquals("Dead", Usefulness.of(stat { totalRequests = 10; successRequests = 0 }, day).label)
        assertEquals("No titles", Usefulness.of(stat { totalRequests = 6; noMatch = 6 }, day).label)
        assertEquals("All hidden", Usefulness.of(stat { totalRequests = 5; successRequests = 5; linksFound = 12 }, day).label)
    }

    @Test
    fun `old numbers without the new counters are not called duplicates`() {
        assertFalse(Usefulness.of(stat { totalRequests = 10; successRequests = 9 }, 30 * day).removable)
    }

    @Test
    fun `one request is one ask however many paths it took`() {
        val b = StreamTracker.Batch()
        kotlinx.coroutines.runBlocking(StreamTracker.batchElement(b)) {
            StreamTracker.record("TestExtA", "TestExtA", "Test A", 4)
            StreamTracker.record("TestExtA", "TestExtA", "Test A", 0, "No result matches", noMatch = true)
            StreamTracker.record("TestExtB", "TestExtB", "Test B", 0, "No result matches", noMatch = true)
            StreamTracker.record("TestExtB", "TestExtB", "Test B", 0, "No page", noMatch = true)
        }
        assertEquals(null, StreamTracker.totalsOf("TestExtA")?.takeIf { it.totalRequests > 0 })
        StreamTracker.flush(b)
        val a = StreamTracker.totalsOf("TestExtA")!!
        assertEquals(1, a.totalRequests); assertEquals(1, a.successRequests); assertEquals(4, a.totalStreams)
        val bb = StreamTracker.totalsOf("TestExtB")!!
        assertEquals(1, bb.totalRequests); assertEquals(1, bb.noMatch)
    }
}
