package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TitleMatchTest {
    private fun r(n: String, y: Int? = null) = SearchResult(n, "u/$n", null, "Movie", y)
    private fun e(n: String?, s: Int?, ep: Int?) = MediaInfoEpisode(n, s, ep, "d/$n/$s/$ep", null)

    @Test
    fun baseNameDropsTagsYearAndSeason() {
        assertEquals("the boys", TitleMatch.baseName("The Boys (2019) Season 4 Hindi DD5.1 1080p WEB-DL"))
    }

    @Test
    fun queriesWithoutBreakingPunctuation() {
        assertEquals("Fast and Furious Hobbs Show", TitleMatch.cleanQuery("Fast & Furious: Hobbs's Show?"))
        // fewer words find more: "Spiderman No Way Home" and "Spider-Man: No Way Home" both have these
        assertTrue("no way home" in TitleCompare.queries("Spider-Man: No Way Home"))
        assertTrue("godfather" in TitleCompare.queries("The Godfather Part II"))
        assertEquals("sonic 3", TitleCompare.queries("Sonic the Hedgehog 3").last())
    }

    @Test
    fun rankPrefersTheRightSeasonAndYear() {
        val res = listOf(r("The Boys Presents: Diabolical"), r("The Boys (2019) Season 4 Hindi 1080p"), r("The Boys Season 1"), r("Boys Over Flowers"))
        assertEquals("The Boys (2019) Season 4 Hindi 1080p", TitleMatch.rank(res, "The Boys", 2019, 4).first().name)
        val films = TitleMatch.rank(listOf(r("Dune (1984)"), r("Dune Part Two (2024) Hindi"), r("Dune (2021) 1080p")), "Dune", 2021, null)
        assertEquals(listOf("Dune (2021) 1080p"), films.map { it.name })
    }

    @Test
    fun seasonAndEpisodeFromNames() {
        assertEquals(listOf(2, 2, 2, 1, null), listOf("Season 2", "2nd Season", "Kisskh S02", "Show S01E05", "nothing").map { TitleMatch.seasonFromTitle(it) })
        assertEquals(listOf(12, 7, 5, 3, 9, null), listOf("Episode 12", "Ep. 7 - name", "E05", "#3", "S01E09 title", "The Episode").map { TitleMatch.episodeNumberFromName(it) })
    }

    @Test
    fun numberingStyle() {
        val flat = (1..1100).map { e("Episode $it", null, it) }
        assertEquals(TitleMatch.Numbering.ABSOLUTE, TitleMatch.numbering(flat, mapOf(1 to 61, 2 to 16)))
        assertEquals(TitleMatch.Numbering.TMDB, TitleMatch.numbering((1..26).map { e(null, 1, it) } + (1..18).map { e(null, 2, it) }, mapOf(1 to 26, 2 to 18, 3 to 11)))
        assertEquals(TitleMatch.Numbering.ENTRY, TitleMatch.numbering((1..11).map { e(null, null, it) }, mapOf(1 to 26, 2 to 18)))
    }

    @Test
    fun seriesEpisodeOnPerSeasonAndUnnumberedPages() {
        // descending names, season from the entry title
        assertEquals("Episode 3", TitleMatch.findSeriesEpisode((1..8).map { e("Episode ${9 - it}", null, null) }, 2, 3, 2, null)?.name)
        // the wrong season's page is not used
        assertNull(TitleMatch.findSeriesEpisode((1..8).map { e(null, null, it) }, 2, 3, 1, null))
        // one running list of the whole show
        assertEquals("Episode 273", TitleMatch.findSeriesEpisode((1..1100).map { e("Episode $it", null, it) }, 9, 10, null, 273)?.name)
    }

    /** Extensions for sites in other languages write seasons and episodes in their own words. */
    @Test
    fun seasonsAndEpisodesInOtherLanguages() {
        for ((name, want) in listOf(
            "Odc. 4" to (null to 4), "Odcinek 12" to (null to 12), "Capítulo 5" to (null to 5), "Cap. 7" to (null to 7), "Episodio 9" to (null to 9),
            "4. Bölüm" to (null to 4), "3. Sezon 4. Bölüm" to (3 to 4), "2 сезон 4 серия" to (2 to 4), "Сезон 2 Серия 4" to (2 to 4), "5 серия" to (null to 5),
            "Temporada 3 Capítulo 8" to (3 to 8), "Saison 2 Épisode 6" to (2 to 6), "الموسم 2 الحلقة 14" to (2 to 14), "الحلقة 3" to (null to 3),
            "12화" to (null to 12), "제3회" to (null to 3), "第12話" to (null to 12), "시즌2 5화" to (2 to 5), "Tập 21" to (null to 21), "8. rész" to (null to 8),
            "2ª Temporada" to (2 to null), "The Martian" to (null to null), "1917" to (null to null), "Apollo 13" to (null to null), "Se7en" to (null to null),
        )) assertEquals(want, TitleMatch.numbersElsewhere(name), name)
        assertEquals(3, TitleMatch.seasonFromTitle("The Boys 3. Sezon"))
        assertEquals(3, TitleMatch.seasonFromTitle("Пацаны 3 сезон (2022)"))
        assertEquals(3, TitleMatch.seasonFromTitle("The Boys Temporada 3 Latino"))
        assertEquals("the boys", TitleMatch.baseName("The Boys 3. Sezon"))
        assertEquals("the boys", TitleMatch.baseName("The Boys - Saison 3"))
        assertEquals("пацаны", TitleMatch.baseName("Пацаны 3 сезон (2022)"))
        assertEquals(4, TitleMatch.episodeNumberFromName("S03E04")); assertEquals(12, TitleMatch.episodeNumberFromName("Folge 12"))
        assertTrue(TitleMatch.score("The Boys Temporada 3", null, "The Boys", 2019, 3) > 0.9)
        assertTrue(TitleMatch.score("The Boys Temporada 2", null, "The Boys", 2019, 3) < 0.6)
        val eps = (1..8).map { MediaInfoEpisode("$it серия", null, null, "u$it", null) }
        assertEquals("u4", TitleMatch.findSeriesEpisode(eps, 3, 4, 3, 20)?.dataUrl)
    }
}
