package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimeMatcherTest {
    private fun info(vararg titles: String, year: Int? = null) =
        AnimeInfo(titles = titles.toList(), year = year, episodeCount = null, format = null, seasonHint = null)

    private fun result(name: String, year: Int? = null) =
        SearchResult(name = name, url = "https://example.test/$name", posterUrl = null, type = "anime", year = year)

    @Test
    fun `titles are normalized and the season read from roman numerals`() {
        assertEquals("mob psycho 100 ii", AnimeMatcher.normalize("Mob Psycho 100 II (Dub)"))
        assertEquals(2, AnimeMatcher.seasonNumber(AnimeMatcher.normalize("Mob Psycho 100 II")))
        assertEquals(2, AnimeMatcher.seasonNumber(AnimeMatcher.normalize("86 Season 2")))
        assertNull(AnimeMatcher.seasonNumber(AnimeMatcher.normalize("One Piece")))
    }

    @Test
    fun `respellings include roman numerals, numbers and ampersands`() {
        assertTrue(AnimeMatcher.variants("Mob Psycho 100 II").contains("Mob Psycho 100 2"))
        assertTrue(AnimeMatcher.variants("Mob Psycho 100 2").contains("Mob Psycho 100 II"))
        assertTrue(AnimeMatcher.variants("Fate & Zero").contains("Fate and Zero"))
        assertTrue(AnimeMatcher.variants("Fate and Zero").contains("Fate & Zero"))
        assertTrue(AnimeMatcher.variants("Lv999 no Murabito").contains("Lv 999 no Murabito"))
    }

    @Test
    fun `a sequel is scored for its own season`() {
        val s2 = AnimeMatcher.score(result("Mob Psycho 100 II"), info("Mob Psycho 100"), wantedSeason = 2)
        assertTrue(s2 >= 0.9, "season 2 of the same show should score high, was $s2")
        val wrongSeason = AnimeMatcher.score(result("Mob Psycho 100"), info("Mob Psycho 100"), wantedSeason = 2)
        assertTrue(wrongSeason < s2, "the first season is not the second")
    }

    @Test
    fun `word order does not hide the same title`() {
        val s = AnimeMatcher.score(result("Kimetsu Yaiba"), info("Yaiba Kimetsu"), wantedSeason = null)
        assertTrue(s >= 0.9, "the same words in another order should still match, was $s")
    }

    @Test
    fun `another show is not matched`() {
        val s = AnimeMatcher.score(result("Naruto"), info("Mob Psycho 100"), wantedSeason = null)
        assertTrue(s < 0.4, "a different show should score low, was $s")
    }

    @Test
    fun `season spellings are searched and every title contributes variants`() {
        val terms = AnimeMatcher.searchTerms(info("Mob Psycho 100"), season = 2, max = 30)
        assertTrue(terms.any { it.equals("Mob Psycho 100 II", true) }, "roman season spelling is searched: $terms")
        assertTrue(terms.any { it.equals("Mob Psycho 100 2", true) }, "numeric season spelling is searched: $terms")
        val long = info("One Piece", "Two Piece", "Three Piece", "Four Piece", "Five Piece", "Six Piece", "Seven Piece", "Eight Piece", "Lv999 no Murabito")
        assertTrue(AnimeMatcher.searchTerms(long, max = 40).contains("Lv 999 no Murabito"), "a later title still gets its variants")
    }
}
