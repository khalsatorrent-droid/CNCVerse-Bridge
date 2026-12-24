package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.format.StreamRequestContext
import com.cncverse.stremiobridge.format.StreamVariables
import com.cncverse.stremiobridge.model.StreamInfo
import com.cncverse.stremiobridge.model.StremioStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BitrateTest {
    private fun int(v: Long, n: Int) = ByteArray(n) { (v shr (8 * (n - 1 - it))).toByte() }
    private fun box(type: String, body: ByteArray) = int(body.size + 8L, 4) + type.toByteArray() + body
    private fun moov(seconds: Long) = box("moov", box("mvhd", ByteArray(12) + int(1000, 4) + int(seconds * 1000, 4) + ByteArray(80)))
    private val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(12))

    private fun link(name: String, info: StreamInfo = StreamInfo(linkName = name, linkType = "VIDEO"), url: String = "https://a.test/v.mkv") =
        StremioStream(name = "X", title = name, url = url, info = info.copy(linkName = name))
    private fun shown(s: StremioStream, ctx: StreamRequestContext) = StreamVariables.build(s, ctx)["stream.bitrate"]

    @Test fun mp4WithItsHeaderAtTheStart() =
        assertEquals(5400.0, FileFacts.read(ftyp + moov(5400) + ByteArray(500), 2_000_000_000)?.seconds)

    @Test fun mp4WithItsHeaderAtTheEnd() {
        val size = 5_000_000_000L
        val head = ftyp + int(1, 4) + "mdat".toByteArray() + int(size, 8) + ByteArray(1000)
        var asked = 0L
        val f = FileFacts.read(head, ftyp.size + size + 200) { at, _ -> asked = at; moov(6600) + ByteArray(50) }
        assertEquals(6600.0, f?.seconds); assertEquals(ftyp.size + size, asked)
    }

    @Test fun flacTellsItsKind() {
        fun flac(rate: Long, bits: Long, samples: Long) = "fLaC".toByteArray() + int(34, 4) + ByteArray(10) + int((rate shl 44) or (1L shl 41) or ((bits - 1) shl 36) or samples, 8) + ByteArray(40)
        val cd = assertNotNull(FileFacts.read(flac(44_100, 16, 44_100L * 200), 30_000_000)); val hi = assertNotNull(FileFacts.read(flac(96_000, 24, 96_000L * 200), 90_000_000))
        assertEquals(200.0, cd.seconds); assertEquals(2000, MusicAddon.rankOf(cd, 30_000_000)); assertEquals(3000, MusicAddon.rankOf(hi, 90_000_000))
    }

    @Test fun nothingIsMadeUpFromOtherBytes() {
        assertNull(FileFacts.read(ByteArray(5000), 1_000_000)?.seconds)
        assertNull(FileFacts.read("<html><body>Not found</body></html>".toByteArray() + ByteArray(4000), 1_000_000)?.seconds)
        val r = java.util.Random(1); repeat(3_000) { val b = ByteArray(r.nextInt(3000)).also { r.nextBytes(it) }; FileFacts.read(b, b.size.toLong()); FileFacts.read(ftyp + b, 9_000_000) { _, _ -> b } }
    }

    @Test fun measuredSoundIsNamedByItsUsualStep() {
        assertEquals(320, MusicAddon.rankOf(FileFacts.Facts(200.0), 8_100_000)); assertEquals(128, MusicAddon.rankOf(FileFacts.Facts(200.0), 3_150_000))
        assertNull(MusicAddon.rankOf(FileFacts.Facts(3.0), 100_000))
    }

    @Test fun theFilesOwnSizeAndTimeWin() {
        val u = "https://a.test/v.mkv"
        assertEquals("6.7 Mbps", shown(link("Film 1080p [1.4GB]"), StreamRequestContext(runtimeSec = 6000, sizes = mapOf(u to 6_000_000_000L), seconds = mapOf(u to 7200.0))))
        assertEquals("2.9 Mbps", shown(link("Film 1080p [2.0GB]"), StreamRequestContext(runtimeSec = 6000)))
        assertEquals("~2.9 Mbps", shown(link("Film 1080p [2.0GB]"), StreamRequestContext(runtimeSec = 6000, runtimeApprox = true)))
        assertEquals("10 Mbps", shown(link("Film 1080p"), StreamRequestContext(runtimeSec = 6000, sizes = mapOf(u to 7_470_000_000L))))
    }

    @Test fun aSeasonsSizeIsNotOneEpisodes() {
        val ep = StreamRequestContext(season = 1, episode = 3, runtimeSec = 2700)
        for (n in listOf("Show S01 Complete 1080p [14GB]", "Show Season 1 720p 4.5GB", "Show S01E01-E10 1080p 9GB", "Show S02 1080p WEB-DL 11 GB", "Show Batch 480p 2GB")) assertNull(shown(link(n), ep), n)
        for (n in listOf("Show S01E03 1080p 1.1GB", "Show S01 E03 1080p 1.1GB", "Show S01.EP03 1080p 1.1GB", "Show 1080p 1.1GB")) assertEquals("3.5 Mbps", shown(link(n), ep), n)
    }

    @Test fun adaptiveStreams() {
        val i = StreamInfo(linkType = "M3U8", bandwidth = 5_000_000, bandwidthRough = true, playlist = "https://a.test/v.m3u8")
        val s = link("Film", i, "https://a.test/v.m3u8")
        assertEquals("~5.0 Mbps", shown(s, StreamRequestContext(runtimeSec = 6000)))
        assertEquals("~2.7 Mbps", shown(s, StreamRequestContext(runtimeSec = 6000, rates = mapOf("https://a.test/v.m3u8" to PlaylistRate.Rate(2_700_000, 6000.0, false)))))
        assertEquals("2.7 Mbps", shown(s, StreamRequestContext(runtimeSec = 6000, rates = mapOf("https://a.test/v.m3u8" to PlaylistRate.Rate(2_700_000, 6000.0, true)))))
        assertTrue(PlaylistRate.madeUp(2_800_000)); assertTrue(!PlaylistRate.madeUp(2_340_800))
    }

    @Test fun piecesOfAPlaylist() {
        val p = PlaylistRate.pieces("#EXTM3U\n#EXTINF:6.0,\n#EXT-X-BYTERANGE:1000@0\nall.ts\n#EXTINF:4,\n#EXT-X-BYTERANGE:500\nall.ts\n#EXT-X-ENDLIST", "https://a.test/x/v.m3u8")
        assertEquals(listOf(1000L, 500L), p.map { it.bytes }); assertEquals(10.0, p.sumOf { it.seconds }); assertEquals("https://a.test/x/all.ts", p[0].url)
    }

    @Test fun dashManifest() {
        val v = QualityProbe.parseDash("""<MPD><Period><AdaptationSet contentType="video"><Representation width="1920" height="800" bandwidth="4000000"/><Representation height="360" width="640" bandwidth="700000"/></AdaptationSet><AdaptationSet mimeType="audio/mp4"><Representation bandwidth="128000"/></AdaptationSet></Period></MPD>""", "https://a.test/d.mpd")
        assertEquals(listOf(1080 to 4_128_000L, 360 to 828_000L), v.map { it.height to it.bandwidth })
    }
}
