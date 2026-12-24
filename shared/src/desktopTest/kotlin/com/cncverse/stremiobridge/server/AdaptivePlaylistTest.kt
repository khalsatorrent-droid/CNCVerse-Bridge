package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdaptivePlaylistTest {
    private fun master(vararg v: Pair<String, String>) = "#EXTM3U\n" + v.joinToString("") { (a, u) -> "#EXT-X-STREAM-INF:$a\n$u\n" }

    @Test
    fun `an upright film is as sharp as one lying down`() {
        assertEquals(1080, QualityProbe.tierOf(1080, 1920)); assertEquals(720, QualityProbe.tierOf(720, 1280))
        assertEquals(1080, QualityProbe.tierOf(1920, 800)); assertEquals(2160, QualityProbe.tierOf(3840, 1600)); assertEquals(1080, QualityProbe.tierOf(0, 1080))
    }

    @Test
    fun `of two pictures of one size the one every device can show is played`() {
        val m = master("BANDWIDTH=16000000,RESOLUTION=3840x2160,CODECS=\"dvh1.05.06,ec-3\"" to "dv.m3u8", "BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS=\"hvc1.2.4,mp4a.40.2\"" to "hevc.m3u8", "BANDWIDTH=5000000,RESOLUTION=1920x1080" to "hd.m3u8")
        assertEquals("https://h/hevc.m3u8", QualityProbe.topVariant(QualityProbe.parseMaster(m, "https://h/m.m3u8"))?.url)
        val kept = MediaServer.keepBestVariant(m)
        assertTrue("hevc.m3u8" in kept); assertFalse("dv.m3u8" in kept); assertFalse("hd.m3u8" in kept)
    }

    @Test
    fun `subtitles of its own are noticed`() {
        assertTrue(QualityProbe.hasSubtitleGroup("#EXTM3U\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"English\",URI=\"en.m3u8\""))
        assertFalse(QualityProbe.hasSubtitleGroup("#EXTM3U\n#EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID=\"c\",NAME=\"English\",INSTREAM-ID=\"CC1\""))
    }

    @Test
    fun `a Pixeldrain page becomes the file`() {
        assertEquals("https://pixeldrain.com/api/file/Ab1", PixeldrainResolver.playable("https://pixeldrain.com/u/Ab1"))
        assertEquals("https://pixeldra.in/api/file/Ab1", PixeldrainResolver.playable("https://pixeldra.in/u/Ab1?x=1"))
        assertEquals("https://pixeldrain.com/api/file/Ab1?download", PixeldrainResolver.playable("https://pixeldrain.com/api/file/Ab1?download"))
        assertEquals("https://other.com/u/Ab1", PixeldrainResolver.playable("https://other.com/u/Ab1"))
    }

    @Test
    fun `sites that hang do not hold a finished list back`() {
        assertTrue(AnswerTiming.onlyHangingLeft(withLinks = 3, quietMs = 3_000, queued = 0, linking = 0, youngestSearchMs = 11_000))
        assertFalse(AnswerTiming.onlyHangingLeft(withLinks = 3, quietMs = 3_000, queued = 1, linking = 0, youngestSearchMs = 11_000))
        assertFalse(AnswerTiming.onlyHangingLeft(withLinks = 3, quietMs = 3_000, queued = 0, linking = 1, youngestSearchMs = 11_000))
        assertFalse(AnswerTiming.onlyHangingLeft(withLinks = 3, quietMs = 3_000, queued = 0, linking = 0, youngestSearchMs = 4_000))
        assertFalse(AnswerTiming.onlyHangingLeft(withLinks = 0, quietMs = 30_000, queued = 0, linking = 0, youngestSearchMs = 30_000))
    }
}
