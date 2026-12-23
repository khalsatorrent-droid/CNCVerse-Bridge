package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleCuesTest {
    private val srt = "1\n00:00:01,000 --> 00:00:02,000\nLine one\n\nstill one\n\n2\n00:00:03,5 --> 00:00:04,000\nTwo\n3\n0:00:05,000 --> 0:00:06,000\n2020\n"

    @Test
    fun aCueKeepsTheTextAfterAnEmptyLine() {
        val out = SubtitleTools.toBoldSrt(srt, 0)!!
        assertTrue("still one" in out)
        assertTrue("<b>2020</b>" in out)
        assertTrue("00:00:03,500" in out)
        assertEquals(3, out.split("-->").size - 1)
    }

    @Test
    fun webVttNamesAndCommentsAreNotShown() {
        val out = SubtitleTools.toBoldSrt("WEBVTT\n\nintro\n00:01.000 --> 00:02.000\nHello\n\nNOTE\nsecret\n\nsecond\n00:03.000 --> 00:04.000\nWorld\n", 0)!!
        assertTrue("<b>Hello</b>" in out && "<b>World</b>" in out)
        assertFalse("secret" in out || "second" in out)
    }

    @Test
    fun cuesMovedBeforeTheStartAreGone() = assertEquals(2, SubtitleTools.toBoldSrt(srt, -3000)!!.split("-->").size - 1)

    @Test
    fun oneDamagedCharacterDoesNotSpoilAHindiFile() {
        val b = "नमस्ते दुनिया यह एक परीक्षण है".toByteArray()
        assertTrue(SubtitleTools.decode(b.copyOf(b.size - 1)).startsWith("नमस्ते दुनिया"))
        assertEquals("Café déjà", SubtitleTools.decode("Café déjà".toByteArray(charset("windows-1252"))))
    }

    @Test
    fun packedFilesAreUnpacked() {
        val gz = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(srt.toByteArray()) } }.toByteArray()
        val zip = java.io.ByteArrayOutputStream().also { o ->
            java.util.zip.ZipOutputStream(o).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry("info.nfo")); z.write(1)
                z.putNextEntry(java.util.zip.ZipEntry("a/B.SRT")); z.write(srt.toByteArray())
            }
        }.toByteArray()
        assertEquals(srt, SubtitleTools.textOf(gz))
        assertEquals(srt, SubtitleTools.textOf(zip))
    }
}
