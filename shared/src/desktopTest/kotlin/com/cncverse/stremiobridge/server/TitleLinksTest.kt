package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TitleLinksTest {
    private val got = mapOf(1 to 10, 2 to 10)

    @Test fun nextInSameSeason() = assertEquals("tt0944947:1:6", TitleLinks.nextEpisodeId("tt0944947:1:5", got))

    @Test fun rollsIntoNextSeason() = assertEquals("tt0944947:2:1", TitleLinks.nextEpisodeId("tt0944947:1:10", got))

    @Test fun lastEpisodeHasNoNext() = assertNull(TitleLinks.nextEpisodeId("tt0944947:2:10", got))

    @Test fun unknownCountsJustAddsOne() = assertEquals("tmdb:1399:3:4", TitleLinks.nextEpisodeId("tmdb:1399:3:3", null))

    @Test fun movieHasNoNext() = assertNull(TitleLinks.nextEpisodeId("tt1160419", got))
}
