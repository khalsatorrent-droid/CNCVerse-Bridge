package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnswerTimingTest {
    @Test fun waitsWhileLinksKeepComing() {
        assertFalse(AnswerTiming.answerNow(searchedMs = 8_000, withLinks = 5, quietMs = 200))
        assertFalse(AnswerTiming.answerNow(searchedMs = 16_000, withLinks = 5, quietMs = 1_000))
    }

    @Test fun answersWhenTheFlowPauses() {
        assertTrue(AnswerTiming.answerNow(searchedMs = 8_000, withLinks = 4, quietMs = 2_500))
        assertFalse(AnswerTiming.answerNow(searchedMs = 8_000, withLinks = 3, quietMs = 5_000))
        assertTrue(AnswerTiming.answerNow(searchedMs = 15_000, withLinks = 2, quietMs = 2_500))
    }

    @Test fun answersAtTheFullTimeEvenMidFlow() {
        assertTrue(AnswerTiming.answerNow(searchedMs = 22_000, withLinks = 1, quietMs = 0))
        assertFalse(AnswerTiming.answerNow(searchedMs = 30_000, withLinks = 0, quietMs = 0))
    }

    @Test fun plentyOfLinksDoNotWaitForTheFullTime() {
        assertTrue(AnswerTiming.answerNow(searchedMs = 15_000, withLinks = 5, quietMs = 0, links = 150))
        assertFalse(AnswerTiming.answerNow(searchedMs = 15_000, withLinks = 4, quietMs = 0, links = 300), "from few extensions")
        assertFalse(AnswerTiming.answerNow(searchedMs = 15_000, withLinks = 9, quietMs = 0, links = 149))
        assertFalse(AnswerTiming.answerNow(searchedMs = 12_000, withLinks = 9, quietMs = 0, links = 400))
    }

    @Test fun newSinceKeepsOnlyUnlistedLinksOnce() {
        fun s(u: String) = StremioStream(url = u)
        val listed = listOf(s("a"), s("b"))
        assertEquals(listOf("c", "d"), AnswerTiming.newSince(listed, listOf(s("a"), s("c"), s("c"), s("d"))).map { it.url })
        assertTrue(AnswerTiming.newSince(listed, listed).isEmpty())
    }

    @Test
    fun answersWhenOnlyHopelessSearchesAreLeft() {
        fun left(t: Long, withLinks: Int, quiet: Long, queued: Int = 0, linking: Int = 0, youngest: Long = t) = AnswerTiming.nothingPromisingLeft(t, withLinks, quiet, queued, linking, youngest)
        assertTrue(left(7_000, 3, 1_000))
        assertFalse(left(7_000, 3, 1_000, linking = 1)) // one is still handing over links
        assertFalse(left(7_000, 3, 1_000, queued = 1)) // one has not had its turn
        assertFalse(left(7_000, 3, 1_000, youngest = 2_000)) // one has only just begun
        assertFalse(left(8_000, 1, 5_000))
        assertTrue(left(12_000, 1, 3_000))
        assertFalse(left(30_000, 0, 30_000))
    }

    @Test
    fun animeWaitsForThePause() {
        assertFalse(AnswerTiming.answerAnime(searchedMs = 9_000, withLinks = 2, sinceFirstMs = 5_000, quietMs = 500))
        assertTrue(AnswerTiming.answerAnime(searchedMs = 9_000, withLinks = 2, sinceFirstMs = 5_000, quietMs = 2_500))
        assertTrue(AnswerTiming.answerAnime(searchedMs = 16_000, withLinks = 1, sinceFirstMs = 3_000, quietMs = 0))
        assertFalse(AnswerTiming.answerAnime(searchedMs = 20_000, withLinks = 0, sinceFirstMs = 0, quietMs = 20_000))
    }
}
