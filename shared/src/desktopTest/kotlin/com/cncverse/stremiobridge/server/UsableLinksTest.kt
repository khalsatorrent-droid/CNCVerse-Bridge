package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.cache.StreamLinkClassifier
import com.cncverse.stremiobridge.repo.PluginRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsableLinksTest {
    @Test
    fun addressesAreMadePlayableOrDropped() {
        assertEquals("https://h/a%20b[1].mkv", LinkUrl.playable(" https://h/a b[1].mkv\n"))
        assertEquals("https://h/a%20b.mkv", LinkUrl.playable("https://h/a%20b.mkv"))
        assertEquals("magnet:?xt=urn:btih:a", LinkUrl.playable("magnet:?xt=urn:btih:a"))
        for (bad in listOf("", "abc", "https://", "https:///x")) assertNull(LinkUrl.playable(bad), bad)
    }

    @Test
    fun headersBehindAPipeAreReadAsHeaders() {
        val (url, headers) = LinkUrl.withPipedHeaders("http://h/x.m3u8|User-Agent=My%20App&Referer=https://r/")!!
        assertEquals("http://h/x.m3u8", url)
        assertEquals(mapOf("User-Agent" to "My App", "Referer" to "https://r/"), headers)
        assertNull(LinkUrl.withPipedHeaders("http://h/a|b.mkv"))
    }

    @Test
    fun theTimeInsideATokenCounts() {
        val s = System.currentTimeMillis() / 1000
        assertEquals("EXPIRED_SIGNED", StreamLinkClassifier.classify("https://x.y/i.m3u8?hdnea=st=1~exp=${s - 50}~acl=/*~hmac=a").category)
        assertEquals("SIGNED_URL", StreamLinkClassifier.classify("https://x.y/i.m3u8?hdnea=st=1~exp=${s + 3600}~acl=/*").category)
        assertEquals("DIRECT_STREAM", StreamLinkClassifier.classify("https://x.y/exp/film.mkv").category)
    }

    @Test
    fun repositoryLinksAndLists() {
        assertEquals("https://raw.githubusercontent.com/U/R/main/a/repo.json", PluginRepository.plainUrl("https://github.com/U/R/blob/main/a/repo.json"))
        assertEquals("https://h.x/r.json", PluginRepository.plainUrl("cloudstreamrepo://h.x/r.json"))
        val list = PluginRepository.readPluginList("""[{"url":"https://a/b.cs3","name":"A","internalName":"A","version":1},{"name":"broken"},5]""")
        assertEquals(listOf("A"), list.map { it.internalName })
        assertTrue(PluginRepository.readPluginList("[]").isEmpty())
    }
}
