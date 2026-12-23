package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.server.TitleCompare.Fit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TitleCompareTest {
    private fun fit(title: String, name: String) = TitleCompare.fit(title, TitleMatch.baseName(name))

    @Test
    fun theSameFilmWrittenAnotherWay() {
        for ((t, n) in listOf(
            "Dune: Part Two" to "Dune 2 (2024) Hindi Dubbed", "The Godfather Part II" to "Godfather 2 1974", "K.G.F: Chapter 2" to "KGF 2 (2022)",
            "Baahubali 2: The Conclusion" to "Bahubali The Conclusion", "WALL·E" to "WallE", "Ocean's Eleven" to "Ocean's 11 2001", "3 Idiots" to "Three Idiots",
            "Marvel's Daredevil" to "Daredevil", "Spider-Man: No Way Home" to "Spiderman No Way Home", "Avengers: Endgame" to "Avengers 4 Endgame",
        )) assertEquals(Fit.SAME, fit(t, n), "$t / $n")
    }

    @Test
    fun anotherFilmOfTheSeries() {
        for ((t, n) in listOf(
            "Kill Bill: Vol. 1" to "Kill Bill Volume 2", "The Lord of the Rings: The Fellowship of the Ring" to "The Lord of the Rings: The Two Towers",
            "The Godfather Part II" to "The Godfather", "Rebel Moon - Part One: A Child of Fire" to "Rebel Moon - Part Two: The Scargiver",
            "Spider-Man: No Way Home" to "Spider-Man: Homecoming",
        )) assertEquals(Fit.OTHER, fit(t, n), "$t / $n")
        // only the year can tell
        assertEquals(Fit.NUMBERED, fit("Drishyam", "Drishyam 2"))
        assertEquals(Fit.NUMBERED, fit("Venom: The Last Dance", "Venom 3"))
        assertEquals(Fit.LONGER, fit("The Boys", "The Boys Presents Diabolical"))
    }

    @Test
    fun theYearOfAFilmNamedLikeAYear() {
        assertEquals(2019, TitleMatch.yearOf("1917 2019 1080p", "1917"))
        assertEquals(2020, TitleMatch.yearOf("Wonder Woman 1984 (2020)", "Wonder Woman 1984"))
        assertEquals(null, TitleMatch.yearOf("Blade Runner 2049 Dual Audio", "Blade Runner 2049"))
    }

    @Test
    fun seasonsOfOnePost() {
        assertEquals("mirzapur", TitleMatch.baseName("Mirzapur (2018) Season 1-3"))
        val eps = (1..3).flatMap { s -> (1..9).map { MediaInfoEpisode("Season $s Episode $it", null, null, "$s/$it", null) } }
        assertEquals("3/2", TitleMatch.findSeriesEpisode(eps, 3, 2, null, null)?.dataUrl)
        // a season's own entry whose episodes the extension calls season 1
        val own = (1..8).map { MediaInfoEpisode(null, 1, it, "x/$it", null) }
        assertEquals("x/4", TitleMatch.findSeriesEpisode(own, 4, 4, 4, null)?.dataUrl)
    }

    @Test
    fun animeSeasonsInTheSitesOwnWriting() {
        val s2 = AnimeNames.Wanted(listOf("Attack on Titan Season 2", "Shingeki no Kyojin Season 2", "AoT"), listOf("Attack on Titan"), 2017, true)
        for (n in listOf("Attack on Titan S2", "Shingeki no Kyojin 2nd Season", "Attack on Titan II", "Attack on Titan (Season 2) Hindi Dubbed [1080p]", "Attack on Titan 2")) assertTrue(s2.isEntry(n), n)
        for (n in listOf("Attack on Titan", "Attack on Titan Season 3", "Attack on Titan Season 2 Part 2", "Attack on Titan: Junior High S2", "AoT")) assertFalse(s2.isEntry(n), n)
        assertTrue(s2.isShow("Attack on Titan (Season 1-4) Hindi"))
        assertFalse(s2.isShow("Attack on Titan Movie"))
        // two shows Kitsu tells apart by the year
        val hxh = AnimeNames.Wanted(listOf("Hunter x Hunter (2011)"), emptyList(), 2011)
        assertFalse(hxh.isEntry("Hunter x Hunter"))
        assertFalse(hxh.isEntry("Hunter x Hunter", 1999))
        assertTrue(hxh.isEntry("Hunter x Hunter", 2011))
        assertEquals(AnimeNames.signed("K-ON!!"), AnimeNames.signed("K-ON!! (Dub)"))
        assertFalse(AnimeNames.signed("K-ON!") == AnimeNames.signed("K-ON!!"))
        assertEquals(1, AnimeNames.key("Kaiju No. 8")?.season)
    }
}
