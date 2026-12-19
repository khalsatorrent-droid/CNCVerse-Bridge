package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebPageTest {
    @Test
    fun `the page is one complete document`() {
        val html = WebPage.HTML
        assertTrue(html.startsWith("<!doctype html>"))
        assertTrue(html.trimEnd().endsWith("</html>"))
        // every opened script tag is closed
        assertEquals(html.split("<script").size, html.split("</script>").size)
        // the Kotlin dollar escape never reaches the browser
        assertFalse(html.contains("\u00a7"))
    }

    @Test
    fun `every element the scripts use exists in the markup`() {
        val html = WebPage.HTML
        listOf(
            "login", "app", "main", "modal", "mbody", "panel", "player", "v", "pseek",
            "ptoast", "pmsg", "amenu", "subfile", "hd", "q", "sf", "navtv", "navbr",
        ).forEach { id -> assertTrue(html.contains("id=\"$id\""), "missing #$id") }
    }

    @Test
    fun `player libraries are loaded on demand, not in the head`() {
        val html = WebPage.HTML
        assertFalse(html.contains("<script src=\"https://cdn.jsdelivr.net/npm/hls"))
        assertTrue(html.contains("hls.min.js"), "the lazy loader still knows the hls.js url")
    }

    @Test
    fun `keyboard help is generated from one list`() {
        val html = WebPage.HTML
        assertTrue(html.contains("Keyboard shortcuts"))
        assertTrue(html.contains("var KEYS=["))
        // the settings dialog no longer keeps its own, different list
        assertFalse(html.contains("Player keys: Space play/pause"))
    }
}
