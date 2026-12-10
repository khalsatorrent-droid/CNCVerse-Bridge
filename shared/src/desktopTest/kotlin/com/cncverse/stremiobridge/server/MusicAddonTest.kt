package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioIds
import com.cncverse.stremiobridge.model.StremioStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MusicAddonTest {
    @Test
    fun `music types are told from video types`() {
        assertTrue(Profiles.isMusicTypes(listOf("Music")))
        assertTrue(Profiles.isMusicTypes(listOf("Music", "Others")))
        assertTrue(Profiles.isMusicTypes(listOf("audio")))
        assertFalse(Profiles.isMusicTypes(listOf("Music", "Movie")))
        assertFalse(Profiles.isMusicTypes(listOf("TvSeries", "Anime")))
        assertFalse(Profiles.isMusicTypes(null))
        assertFalse(Profiles.isMusicTypes(emptyList()))
    }

    @Test
    fun `lossless link is preferred and non-audio links are skipped`() {
        val mp3 = StremioStream(name = "MP3 320", url = "https://cdn.example/a.mp3")
        val flac = StremioStream(name = "FLAC (lossless)", url = "https://cdn.example/a.flac")
        val magnet = StremioStream(name = "Torrent", infoHash = "abc")
        val ext = StremioStream(name = "Open site", url = "https://x.example", externalUrl = "https://x.example")
        assertEquals(flac, MusicAddon.pickBest(listOf(mp3, magnet, flac, ext)))
        assertEquals(mp3, MusicAddon.pickBest(listOf(ext, mp3)))
        assertNull(MusicAddon.pickBest(listOf(magnet, ext)))
    }

    @Test
    fun `format comes from the file name or the label`() {
        assertEquals("flac", MusicAddon.formatOf("https://cdn.example/a.flac?token=1", ""))
        assertEquals("mp3", MusicAddon.formatOf("https://cdn.example/a.mp3", ""))
        assertEquals("m4a", MusicAddon.formatOf("https://cdn.example/a.mp4", ""))
        assertEquals("flac", MusicAddon.formatOf("https://cdn.example/stream/1", "FLAC (lossless)"))
        assertNull(MusicAddon.formatOf("https://cdn.example/stream/1", "Auto"))
    }

    @Test
    fun `artist is taken from the search when the extension names only the title`() {
        assertEquals("Camila Cabello", MusicAddon.artistFromQuery("Camila Cabello Sweet Like Candy", "Sweet Like Candy"))
        assertEquals("Andy Grammer", MusicAddon.artistFromQuery("Andy Grammer Don't Give Up On Me", "Don't Give Up On Me"))
        assertEquals("Shawn Mendes", MusicAddon.artistFromQuery("Shawn Mendes There's Nothing Holdin' Me Back", "There's Nothing Holdin' Me Back"))
        assertEquals("Asim Azhar, Zenab Fatimah", MusicAddon.artistFromQuery("Asim Azhar, Zenab Fatimah Sultan Ghalat Fehmi", "Sultan Ghalat Fehmi"))
        // brackets in the extension's title do not matter
        assertEquals("Heize", MusicAddon.artistFromQuery("Heize Can You See My Heart", "Can You See My Heart (Melody Karaoke Version)"))
        assertEquals("Punch", MusicAddon.artistFromQuery("Punch Done For Me", "Done For Me"))
        // not in the search, or the search is only the title: nothing to take
        assertNull(MusicAddon.artistFromQuery("Camila Cabello Sweet Like Candy", "Havana"))
        assertNull(MusicAddon.artistFromQuery("Sweet Like Candy", "Sweet Like Candy"))
        assertNull(MusicAddon.artistFromQuery("Katy Perry Firework", ""))
    }

    @Test
    fun `ids keep the kind and the address`() {
        val id = StremioIds.encode("Monochrome", "t:https://monochrome.st/track/123456")
        val (ext, data) = StremioIds.decode(id)!!
        assertEquals("Monochrome", ext)
        assertEquals('t', data[0])
        assertEquals("https://monochrome.st/track/123456", data.substring(2))
    }

    @Test
    fun `links are ranked hi-res flac, flac, then kbps, previews last`() {
        fun s(name: String, url: String = "https://cdn.example/x") = StremioStream(name = name, url = url)
        val hiRes = s("FLAC 24-bit / 96 kHz")
        val flac = s("Monochrome FLAC (Lossless)")
        val k999 = s("999kbps")
        val k320 = s("SpotSaver 320kbps")
        val mp3 = s("Direct", "https://cdn.example/a.mp3")
        val preview = s("FLAC preview")
        val ranked = listOf(preview, mp3, k320, flac, k999, hiRes).sortedByDescending { MusicAddon.qualityRank(it) }
        assertEquals(listOf(hiRes, flac, k999, k320, mp3, preview), ranked)
        assertEquals(hiRes, MusicAddon.pickBest(listOf(k320, hiRes, flac)))
        // the quality an extension sets on the link: MusicBox "1411p" is CD FLAC, an unlabelled .mp3 is below it
        val box = StremioStream(name = "MusicBox - 1411p", url = "https://cdn.example/x", info = com.cncverse.stremiobridge.model.StreamInfo(quality = 1411))
        assertEquals(box, MusicAddon.pickBest(listOf(s("Arcod", "https://cdn.example/a.mp3"), box)))
    }

    @Test
    fun `the same track is recognised across extensions`() {
        assertTrue(MusicAddon.sameTrack("Blinding Lights", "The Weeknd", "Blinding Lights (Remastered)", "Weeknd"))
        assertFalse(MusicAddon.sameTrack("Tum Hi Ho", "Arijit Singh", "Tum Hi Ho - 2013 Remaster", ""))
        assertTrue(MusicAddon.sameTrack("Get Ready", "D'tour", "Get Ready", "D’TOUR"))
        assertFalse(MusicAddon.sameTrack("Get Ready", "D'tour", "Get Ready", "D Smoke"))
        // another recording of the same song is not the same track
        assertFalse(MusicAddon.sameTrack("Kesariya", "Arijit Singh", "Kesariya (Instrumental)", "Arijit Singh"))
        assertFalse(MusicAddon.sameTrack("Kesariya", "Arijit Singh", "Kesariya - Lofi Flip", "Arijit Singh"))
        assertFalse(MusicAddon.sameTrack("Kesariya", "Arijit Singh", "Kesariya - Sped Up", "Arijit Singh"))
        assertTrue(MusicAddon.sameTrack("Kesariya (From \"Brahmastra\")", "Arijit Singh", "Kesariya", "Pritam, Arijit Singh"))
        // a full artist name must match, not one word of it
        assertFalse(MusicAddon.sameTrack("Get Ready", "Tour Band", "Get Ready", "Tour Collective"))
        assertTrue(MusicAddon.sameTrack("Above the Clouds", "Matthew Ifield", "Above the Clouds", "Matthew Ifield, Ted Fresco"))
        assertFalse(MusicAddon.sameTrack("Blinding Lights", "The Weeknd", "Blinding Lights", "Some Cover Band"))
        assertFalse(MusicAddon.sameTrack("Hello", "Adele", "Hello Again", "Adele"))
        assertTrue(MusicAddon.accuracy("tum hi ho arijit", "Tum Hi Ho", "Arijit Singh") > MusicAddon.accuracy("tum hi ho arijit", "Tum Hi Ho Unplugged", "Cover"))
        assertTrue(MusicAddon.accuracy("kesariya arijit", "Kesariya", "Arijit Singh") > MusicAddon.accuracy("kesariya arijit", "Kesariya (Instrumental)", "Arijit Singh"))
    }

    @Test
    fun `a track id carries its title, artist and search`() {
        val d = MusicAddon.trackData("https://site/t/1", "Song", "Singer", "song singer")
        assertEquals(listOf("https://site/t/1", "Song", "Singer", "song singer"), MusicAddon.splitTrack(d))
        assertEquals(listOf("https://site/t/1", "", "", ""), MusicAddon.splitTrack("https://site/t/1"))
    }

    @Test
    fun `the right recording comes before quality`() {
        val box = StremioStream(name = "MusicBox - 1411p", url = "https://cdn.example/x", info = com.cncverse.stremiobridge.model.StreamInfo(quality = 1411))
        val yt = StremioStream(name = "Y2Mate 320kbps", url = "https://cdn.example/y")
        val mono = StremioStream(name = "Monochrome", url = "https://cdn.example/z.m4a")
        assertTrue(MusicAddon.trust("Monochrome", mono) > MusicAddon.trust("MusicBox", box))
        assertTrue(MusicAddon.trust("MusicBox", box) > MusicAddon.trust("MusicBox", yt))
        assertEquals(setOf("instrumental"), MusicAddon.variantsOf("Song (Instrumental Version)"))
        assertEquals(setOf("matthew ifield", "ted fresco"), MusicAddon.artistNames("Matthew Ifield & Ted Fresco"))
    }

    @Test
    fun `a hyphenated artist is also searched with spaces`() {
        assertEquals("CHEN K Berang", MusicAddon.altQuery("CHEN-K Berang"))
        assertEquals("AC DC Thunderstruck", MusicAddon.altQuery("AC/DC Thunderstruck"))
        assertNull(MusicAddon.altQuery("Ed Sheeran Bad Habits"))
        assertNull(MusicAddon.altQuery("Song - Artist"))
    }

    @Test
    fun `extension order is Octave, Arcod, Monochrome, MusicBox`() {
        val order = listOf("Octave", "Arcod", "Monochrome", "SomeOther", "MusicBox").map { MusicAddon.priority(it) }
        assertEquals(order.sortedDescending(), order)
        assertEquals(5, order.toSet().size)
    }

    @Test
    fun `equal trust makes every extension the same, a chosen order wins over the built-in one`() {
        assertEquals(setOf(0), listOf("Octave", "Arcod", "MusicBox").map { MusicAddon.priority(it, true, emptyList()) }.toSet())
        assertTrue(MusicAddon.priority("Monochrome", false, listOf("Monochrome", "Octave")) > MusicAddon.priority("Octave", false, listOf("Monochrome", "Octave")))
    }

    @Test
    fun `the wanted sound range decides before the extension order`() {
        assertEquals(2, MusicAddon.fit(320, 320, 2000))
        assertEquals(1, MusicAddon.fit(128, 320, 0))
        assertEquals(0, MusicAddon.fit(3000, 0, 320))
        assertEquals(2, MusicAddon.fit(3000, 0, 0))
        // above the maximum the nearest to it is the better one
        assertTrue(MusicAddon.soundKey(2000, 0) > MusicAddon.soundKey(3000, 0))
    }

    @Test
    fun `the most similar name with the fewest extra words and artists is closest`() {
        val d = { t: String, a: String -> MusicAddon.distance("Rockabye", "Clean Bandit", t, a) }
        assertEquals(0, d("Rockabye", "Clean Bandit"))
        assertTrue(d("Rockabye", "Clean Bandit") < d("Rockabye (feat. Sean Paul & Anne-Marie)", "Clean Bandit"))
        assertTrue(d("Rockabye", "Clean Bandit, Sean Paul, Anne-Marie") > d("Rockabye", "Clean Bandit"))
    }
}
