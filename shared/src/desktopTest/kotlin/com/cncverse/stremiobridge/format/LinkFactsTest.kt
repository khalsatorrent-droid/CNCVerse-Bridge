package com.cncverse.stremiobridge.format

import com.cncverse.stremiobridge.model.StreamInfo
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.server.StremioServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkFactsTest {
    private fun link(name: String, url: String = "https://cdn.example.com/x") =
        StremioStream(name = "Ext", title = name, url = url, info = StreamInfo(addonName = "Ext", linkName = name))

    private fun res(name: String) = StreamVariables.resolutionOf(link(name))

    @Test
    fun resolutionInTheWaysSitesWriteIt() {
        assertEquals("1080p", res("Server 1 1080p60"))
        assertEquals("720p", res("Live 720p50fps"))
        assertEquals("1080p", res("Movie FHD"))
        assertEquals("1080p", res("Movie Full HD"))
        assertEquals("1080p", res("Direct 1920x1080"))
        assertEquals("1080p", res("Direct 1920x800"))
        assertEquals("2160p", res("Direct 3840 x 1600"))
        assertEquals("720p", res("Direct 1280x534"))
        assertEquals("2160p", res("Movie 4K HDR"))
        assertEquals("540p", res("Movie 540p"))
        assertNull(res("Movie HD"))
        assertNull(res("Show 12x34"))
        assertNull(res("Episode 100 x 200 days"))
    }

    @Test
    fun sizesAndSoundChannels() {
        fun size(n: String) = StreamVariables.sizeBytesOf(link(n))?.let { it / 1024 / 1024 }
        assertEquals(1228, size("Movie.2026.1080p.WEB-DL.1.2GB"))
        assertEquals(1433, size("Movie.DDP5.1.ESub.1.4GB"))
        assertNull(size("Movie.2.1.4GB"))
        fun channels(n: String) = StreamVariables.build(link(n), StreamRequestContext())["stream.audiochannels"]
        assertNull(channels("Movie 1080p [5.1 GB]"))
        assertNull(channels("Movie 1080p 2.0GB"))
        assertEquals("5.1", channels("Movie 1080p DDP5.1 [2.0 GB]"))
    }

    @Test
    fun subtitleLanguagesAreNotAudio() {
        fun langs(n: String) = StreamVariables.languagesOf(link(n))
        assertEquals(listOf("Japanese"), langs("Show Japanese [English Sub]"))
        assertEquals(emptyList(), langs("Episode 3 English Subbed"))
        assertEquals(listOf("Hindi"), langs("Movie Hindi Subtitles: English, Spanish"))
        assertEquals(listOf("Hindi", "English"), langs("Movie Hindi English ESub 1080p"))
        assertEquals(listOf("English"), langs("Episode 3 English Dub"))
    }

    @Test
    fun theFileNameInTheLinkTellsTheSpecs() {
        val v = StreamVariables.build(link("Play", "https://cdn.example.com/f/Movie.2026.2160p.WEB-DL.HDR.HEVC.DDP5.1.mkv"), StreamRequestContext())
        assertEquals("2160p", v["stream.resolution"])
        assertEquals(listOf("WEB-DL", "HDR", "HEVC", "DD+"), v["stream.specs"])
    }

    @Test
    fun cinemaCopies() {
        fun cam(n: String, title: String? = null) = StremioServer.isCamStream(link(n).let { it.copy(info = it.info?.copy(metadataTitle = title)) })
        assertTrue(cam("Movie 2026 HDTS 1080p"))
        assertTrue(cam("Movie 2026 PreDVDRip"))
        assertTrue(cam("Movie 2026 HDTC"))
        assertTrue(cam("Cam 2018 HDCAM", "Cam"))
        assertFalse(cam("Cam 2018 1080p WEB-DL", "Cam"))
        assertFalse(cam("Movie 2026 1080p WEB-DL"))
    }
}
