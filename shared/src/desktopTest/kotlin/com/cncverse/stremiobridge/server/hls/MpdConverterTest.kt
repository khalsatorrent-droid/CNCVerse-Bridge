package com.cncverse.stremiobridge.server.hls

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MpdConverterTest {
    private val c = MpdConverter()
    private val d = "$"
    private val film = """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="P0Y0M0DT0H20M0.0S"><Period>
        <AdaptationSet mimeType="video/mp4" codecs="avc1.640028" frameRate="25000/1000" width="1920" height="1080">
          <SegmentTemplate timescale="1000" media="${d}RepresentationID$d/${d}Time$d.m4s"><SegmentTimeline><S t="0" d="4000" r="-1"/></SegmentTimeline></SegmentTemplate>
          <Representation id="v1" bandwidth="5000000"/>
          <Representation id="v2" bandwidth="100"><SegmentTemplate startNumber="7" media="n${d}Number%05d$d.m4s"/></Representation></AdaptationSet>
        <AdaptationSet mimeType="audio/mp4" lang="hi"><Label>Hindi 5.1</Label><BaseURL>aud/</BaseURL><SegmentTemplate duration="4" media="${d}Number$d.m4s"/>
          <Representation id="a1" bandwidth="1" codecs="mp4a.40.2"/><Representation id="a2" bandwidth="2"/></AdaptationSet></Period></MPD>"""

    private fun segments(xml: String, rep: String, from: String = "https://h/a%2Fb/m.mpd") =
        c.convertMediaPlaylist(xml, rep, "http://b", "https://h/a%2Fb/m.mpd?t=1", "", null, from).lines().filter { it.isNotBlank() && !it.startsWith("#") }

    @Test
    fun theMasterListTakesWhatTheGroupSays() {
        val m = c.convertMasterPlaylist(film, "http://b", "https://h/m.mpd", "", null)
        assertTrue("CODECS=\"avc1.640028,mp4a.40.2\"" in m)
        assertTrue("FRAME-RATE=25.000" in m)
        assertTrue("NAME=\"Hindi 5.1\"" in m && "NAME=\"Hindi 5.1 2\"" in m)
    }

    @Test
    fun aRepeatToTheEndCoversTheWholeFilm() {
        val s = segments(film, "v1")
        assertEquals(300, s.size)
        assertEquals("https://h/a%2Fb/v1/1196000.m4s", s.last())
    }

    @Test
    fun aRenditionInheritsWhatItLeavesOut() = assertEquals("https://h/a%2Fb/n00007.m4s", segments(film, "v2").first())

    @Test
    fun relativeAddressesStartWhereTheManifestCameFrom() = assertEquals("https://cdn/x/aud/1.m4s", segments(film, "a1", "https://cdn/x/m.mpd").first())

    @Test
    fun aLiveStreamListsWhatHasBeenBroadcast() {
        val start = java.time.Instant.ofEpochMilli(System.currentTimeMillis() - 7_200_000)
        val live = """<MPD type="dynamic" availabilityStartTime="$start"><Period start="PT0S"><AdaptationSet contentType="video"><SegmentTemplate timescale="1000" startNumber="1" media="s${d}Number$d.m4s">
            <SegmentTimeline><S t="0" d="2000" r="-1"/></SegmentTimeline></SegmentTemplate><Representation id="v" bandwidth="1"/></AdaptationSet></Period></MPD>"""
        val last = segments(live, "v").last().substringAfterLast("/s").removeSuffix(".m4s").toInt()
        assertTrue(last in 3585..3600, "$last")
    }

    @Test
    fun eachPeriodHasItsOwnLength() {
        fun period(attrs: String, n: String) = """<Period $attrs><AdaptationSet contentType="video"><SegmentTemplate duration="10" media="$n${d}Number$d"/><Representation id="v" bandwidth="1"/></AdaptationSet></Period>"""
        val s = segments("""<MPD type="static" mediaPresentationDuration="PT100S">${period("duration=\"PT40S\"", "a")}${period("start=\"PT40S\"", "b")}</MPD>""", "v")
        assertEquals(4 to 6, s.count { it.substringAfterLast('/').startsWith("a") } to s.count { it.substringAfterLast('/').startsWith("b") })
    }
}
