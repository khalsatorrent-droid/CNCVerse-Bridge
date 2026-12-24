package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TvNamesTest {
    private fun key(n: String) = TvNames.parse(n).key

    @Test
    fun `every spelling of a channel is that channel`() {
        val k = key("Star Plus")
        for (n in listOf("Star Plus HD", "IN: STAR PLUS", "StarPlus", "Star-Plus Backup", "Star Plus \u1D34\u1D30", "\uD83C\uDDEE\uD83C\uDDF3 Star Plus", "HINDI | Star Plus FHD", "Star Plus HD+",
            "[IN] Star Plus (1080p) [Not 24/7]", "IN - Star Plus HD (Server 2)", "Star Plus HD Link 2", "IND \u2503 Star Plus")) assertEquals(k, key(n), n)
        assertEquals(key("&TV"), key("And TV HD"))
        assertEquals(key("Star Sports Select 1 HD"), key("Star Sports Select HD1"))
        assertEquals(key("Colors"), key("Colors TV"))
        assertEquals(key("Sony Ten 1"), key("Sony Sports Ten 1 HD"))
    }

    @Test
    fun `different channels stay apart`() {
        for ((a, b) in listOf("ITV +1" to "ITV 1", "Star Sports 1 (Tamil)" to "Star Sports 1 (Telugu)", "Disney Channel (France)" to "Disney Channel (Poland)", "Channel V" to "Channel 4",
            "News Nation" to "Nation News", "MTV" to "MTV Live", "Film+" to "Film", "Golf Channel" to "Golf", "Sky News" to "Sky News Arabia", "Star Sports 1 2" to "Star Sports 12")) assertNotEquals(key(a), key(b), "$a / $b")
        assertEquals(key("Star Sports 1 (Tamil)"), key("Star Sports 1 Tamil HD"))
    }

    @Test
    fun `the shown name is clean and says which feed it is`() {
        assertEquals("Star Plus", TvNames.shown(listOf("IN| STAR PLUS HD", "Star Plus (1080p)")))
        assertEquals("Disney Channel (France)", TvNames.shown(listOf("Disney Channel (France) (720p)")))
        assertEquals("Channel V", TvNames.shown(listOf("Channel V HD")))
    }

    @Test
    fun `a search finds a channel however it is written`() {
        assertTrue(TvNames.found("starplus", "Star Plus HD")); assertTrue(TvNames.found("star plus", "StarPlus"))
        assertTrue(TvNames.found("and tv", "&TV")); assertFalse(TvNames.found("star gold", "Star Plus"))
    }
}
