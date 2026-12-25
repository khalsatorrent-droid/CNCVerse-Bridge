package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    private fun list(vararg seasons: IntRange, link: (Int, Int) -> String = { s, n -> "u$s-$n" }, name: (Int, Int) -> String = { _, n -> "Episode $n" }, season: Int? = null, down: Boolean = false): List<MediaInfoEpisode> =
        seasons.flatMapIndexed { i, r -> r.map { n -> MediaInfoEpisode(name(i + 1, n), season, n, link(i + 1, n), null) } }.let { if (down) it.reversed() else it }

    /** An extension that lists all seasons with the same numbers: its first "episode 4" was taken for season 1. */
    @Test
    fun allSeasonsWithTheSameNumbers() {
        val tmdb = mapOf(1 to 8, 2 to 10, 3 to 6)
        fun pick(l: List<MediaInfoEpisode>, s: Int, e: Int, c: Map<Int, Int>? = tmdb) = TitleMatch.findSeriesEpisode(l, s, e, null, null, c)?.dataUrl
        val up = list(1..8, 1..10, 1..6); val down = list(1..8, 1..10, 1..6, down = true)
        for (l in listOf(up, down, list(1..8, 1..10, 1..6, season = 1), list(1..8, 1..10, 1..6, season = 1, down = true))) {
            assertEquals("u1-4", pick(l, 1, 4)); assertEquals("u2-9", pick(l, 2, 9)); assertEquals("u3-6", pick(l, 3, 6)); assertNull(pick(l, 3, 7))
        }
        // seasons of the same length: the direction of the numbers tells which end is the first season
        val same = mapOf(1 to 8, 2 to 8, 3 to 8)
        assertEquals("u3-4", pick(list(1..8, 1..8, 1..8), 3, 4, same)); assertEquals("u3-4", pick(list(1..8, 1..8, 1..8, down = true), 3, 4, same))
        // without TMDB's sizes: season 1 only, from the right end
        assertEquals("u1-4", pick(down, 1, 4, null)); assertEquals("u1-4", pick(up, 1, 4, null)); assertNull(pick(up, 3, 4, null))
        // the same season in three qualities is not three seasons
        val q = list(1..8, 1..8, 1..8, name = { s, n -> "Episode $n ${listOf("480p", "720p", "1080p")[s - 1]}" })
        assertNull(pick(q, 3, 4, same)); assertEquals("u1-4", pick(q, 1, 4, same))
        // parts that fit no season sizes: nothing is guessed
        assertNull(pick(list(1..5, 1..4), 2, 3))
    }

    /** The season is only in the episode's link (".../the-boys-3x4/"). */
    @Test
    fun seasonInTheLink() {
        for ((u, want) in listOf(
            "https://x.to/episodes/the-boys-3x4/" to (3 to 4), "https://x.to/the-boys/season-3/episode-4" to (3 to 4), "https://x.to/The.Boys.S03E04.1080p.mkv" to (3 to 4),
            "{\"id\":7,\"season\":3,\"ep\":4}" to (3 to null), "https://x.to/w?season=2&episode=5" to (2 to null),
            "https://x.to/a/Movie.DDP5.1x264" to null, "https://x.to/pic/1920x1080" to null, "https://x.to/watch/123" to null,
        )) assertEquals(want, TitleMatch.inLink(u), u)
        val l = list(1..8, 1..8, 1..8, link = { s, n -> "https://x.to/episodes/the-boys-${s}x$n/" })
        assertEquals("https://x.to/episodes/the-boys-3x4/", TitleMatch.findSeriesEpisode(l, 3, 4, null, null)?.dataUrl)
        assertEquals("https://x.to/episodes/the-boys-1x4/", TitleMatch.findSeriesEpisode(l.reversed(), 1, 4, null, null)?.dataUrl)
        val noNumbers = (1..3).flatMap { s -> (1..8).map { MediaInfoEpisode("Watch", null, null, "https://x.to/episodes/the-boys-${s}x$it/", null) } }
        assertEquals("https://x.to/episodes/the-boys-3x4/", TitleMatch.findSeriesEpisode(noNumbers, 3, 4, null, null)?.dataUrl)
        assertNull(TitleMatch.findSeriesEpisode(noNumbers, 4, 4, null, null))
        // a season's own entry whose links call it "season 1"
        val own = (1..8).map { MediaInfoEpisode("Episode $it", null, it, "https://x.to/the-boys-part-3/season-1/episode-$it", null) }
        assertEquals(own[3], TitleMatch.findSeriesEpisode(own, 3, 4, 3, null))
    }

    /** "1", "4. Name": bare numbers as episode names; a list with one episode is that episode, a pack is not. */
    @Test
    fun bareNumbersAndSingleEpisodes() {
        assertEquals(1, TitleMatch.episodeNumberFromName("1")); assertEquals(4, TitleMatch.episodeNumberFromName("4. The Name"))
        fun info(only: MediaInfoEpisode?) = MediaInfo(name = "Show", url = "u", type = "series", dataUrl = "d", posterUrl = null, description = null, year = null, episodes = null, onlyEpisode = only)
        assertEquals("e", info(MediaInfoEpisode("Episode 1", 1, 1, "e", null)).episodeList.single().dataUrl)
        assertTrue(info(MediaInfoEpisode("Complete Season Zip", null, null, "e", null)).episodeList.isEmpty())
    }

    @Test
    fun `more words around a very short name make it another title`() {
        fun says(title: String, name: String) = TitleMatch.saysLittle(title, TitleMatch.baseName(name))
        for (n in listOf("From a stone", "From the Dolphin", "From Old Country Bumpkin to Master Swordsman")) assertTrue(says("From", n), n)
        assertTrue(says("Dune", "Dune Drifter"))
        for ((t, n) in listOf("Loki" to "Marvel Studios Loki", "From" to "From (TV Series) Hindi Dubbed", "From" to "From S01 Dual Audio 1080p WEB-DL")) assertFalse(says(t, n), n)
        assertFalse(says("Arcane", "Arcane League of Legends"), "longer names say more")
        assertFalse(says("Up All", "Up All Night"))
    }
}
