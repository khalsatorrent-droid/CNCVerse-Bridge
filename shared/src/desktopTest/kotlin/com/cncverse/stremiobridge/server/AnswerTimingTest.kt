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

    @Test fun newSinceKeepsOnlyUnlistedLinksOnce() {
        fun s(u: String) = StremioStream(url = u)
        val listed = listOf(s("a"), s("b"))
        assertEquals(listOf("c", "d"), AnswerTiming.newSince(listed, listOf(s("a"), s("c"), s("c"), s("d"))).map { it.url })
        assertTrue(AnswerTiming.newSince(listed, listed).isEmpty())
    }
}
