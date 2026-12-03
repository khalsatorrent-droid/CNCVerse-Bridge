package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CatalogTypeNameTest {
    @Test
    fun `names are cleaned and the bridge's own types are refused`() {
        assertEquals("My Dramas", CatalogTypeName.clean("  My   Dramas "))
        assertNull(CatalogTypeName.clean("series"))
        assertNull(CatalogTypeName.clean("Anime"))
        assertNull(CatalogTypeName.clean("a/b"))
        assertNull(CatalogTypeName.clean("x".repeat(25)))
    }
}
