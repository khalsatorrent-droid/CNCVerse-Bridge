package com.cncverse.stremiobridge.cache

import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.model.StremioSubtitle
import com.cncverse.stremiobridge.server.StremioServer
import com.cncverse.stremiobridge.state.ServerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SavedLinksTest {
    private fun ttl(url: String) = StreamLinkClassifier.classify(url).let { it.category to it.computedTtlMs / 60_000 }

    /** HLS links of a film were dropped from the saved list after 5 minutes. */
    @Test
    fun playlistsOfFilmsStayInTheSavedList() {
        assertEquals("HLS_PLAYLIST" to 45L, ttl("https://cdn.example.com/films/1/master.m3u8"))
        assertEquals("LIVE_STREAM" to 5L, ttl("https://cdn.example.com/live/7/index.m3u8"))
    }

    @Test
    fun endTimesInLinks() {
        val now = System.currentTimeMillis() / 1000
        // made an hour ago, good for three hours
        val (cat, left) = ttl("https://h.example.com/hls2/01/a/master.m3u8?t=abc&s=${now - 3600}&e=10800&f=9")
        assertEquals("SIGNED_URL", cat); assertTrue(left in 115..120, "$left")
        assertEquals("EXPIRED_SIGNED", ttl("https://h.example.com/a.m3u8?t=abc&s=${now - 20000}&e=10800").first)
        assertEquals("SIGNED_URL", ttl("https://h.example.com/a.mp4?e=${now + 7200}").first)
        // an episode number is not a time
        assertEquals("DIRECT_STREAM", ttl("https://h.example.com/a.mp4?s=1&e=5").first)
    }

    /** The app's own DASH link counts as the site's link inside it. */
    @Test
    fun ownDashLinks() {
        val now = System.currentTimeMillis() / 1000
        val inner = java.net.URLEncoder.encode("https://h.example.com/a.mpd?exp=${now + 7200}", "UTF-8")
        assertEquals("SIGNED_URL", ttl("http://127.0.0.1:8080/proxy/mpd/manifest.m3u8?d=$inner&clearkey=a:b").first)
        assertFalse(StreamLinkClassifier.isLoopbackUrl(StreamLinkClassifier.sourceOf("http://127.0.0.1:8080/proxy/mpd/manifest.m3u8?d=$inner")))
        assertTrue(StreamLinkClassifier.isLoopbackUrl(StreamLinkClassifier.sourceOf("http://127.0.0.1:41234/x.mp4")))
    }

    /** Subtitles and DASH links in a saved list follow the address the client uses now. */
    @Test
    fun savedLinksFollowTheAddress() {
        val port = ServerState.serverPort
        fun of(base: String, client: String) = StremioServer.withStreamBase(
            StremioStream(name = "a", title = "b", url = "$base/proxy/mpd/manifest.m3u8?d=https%3A%2F%2Fx%2Fa.mpd",
                subtitles = listOf(StremioSubtitle("1", "eng", "$base/proxy/subtitle?url=https%3A%2F%2Fs%2Fa.srt"), StremioSubtitle("2", "eng", "https://s.example.com/proxy/subtitle?url=1"))), client)
        for (old in listOf("https://old-name.trycloudflare.com", "http://192.168.1.5:$port", "http://127.0.0.1:$port")) {
            val s = of(old, "https://new-name.trycloudflare.com")
            assertEquals("https://new-name.trycloudflare.com/proxy/mpd/manifest.m3u8?d=https%3A%2F%2Fx%2Fa.mpd", s.url)
            assertEquals("https://new-name.trycloudflare.com/proxy/subtitle?url=https%3A%2F%2Fs%2Fa.srt", s.subtitles!![0].url)
            assertEquals("https://s.example.com/proxy/subtitle?url=1", s.subtitles!![1].url)
        }
        // another program on the same device is not this app
        val other = of("http://192.168.1.5:${port + 7}", "http://127.0.0.1:$port")
        assertEquals("http://192.168.1.5:${port + 7}/proxy/mpd/manifest.m3u8?d=https%3A%2F%2Fx%2Fa.mpd", other.url)
    }
}

class StreamPrefsMergeTest {
    /** The app's settings screen, opened before the configure page saved something, keeps what the page saved. */
    @Test
    fun onlyWhatWasChangedHereIsSaved() {
        val before = StremioServer.streamPrefs
        try {
            val opened = StremioServer.streamPrefs.copy(minResolution = "", audioLangs = "", sortBy = "default")
            StremioServer.updateStreamPrefs(opened.copy(minResolution = "720p", audioLangs = "hi"))
            StremioServer.changeStreamPrefs { StremioServer.mergePrefs(opened, opened.copy(sortBy = "size", audioLangs = "en")) }
            val now = StremioServer.streamPrefs
            assertEquals("720p", now.minResolution); assertEquals("size", now.sortBy); assertEquals("en", now.audioLangs)
            // back to the default is a change too
            StremioServer.changeStreamPrefs { StremioServer.mergePrefs(now, now.copy(minResolution = "")) }
            assertEquals("", StremioServer.streamPrefs.minResolution); assertEquals("size", StremioServer.streamPrefs.sortBy)
        } finally { StremioServer.updateStreamPrefs(before) }
    }
}
