package com.cncverse.stremiobridge.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CatalogExtrasTest {
    @Test
    fun valuesKeepTheirAmpersandPlusAndPercent() {
        assertEquals(mapOf("genre" to "Action & Adventure", "skip" to "20"), CatalogExtras.parse("genre=Action%20%26%20Adventure&skip=20"))
        assertEquals("Tom & Jerry 100%", CatalogExtras.parse("search=Tom%20%26%20Jerry%20100%25")["search"])
        assertEquals("R+B", CatalogExtras.parse("genre=R%2BB")["genre"])
        assertEquals("100% Hindi", CatalogExtras.parse("genre=100% Hindi")["genre"])
    }

    @Test
    fun anAmpersandThatWasNotEncodedBelongsToTheValue() {
        assertEquals(mapOf("genre" to "Action & Adventure", "skip" to "3"), CatalogExtras.parse("genre=Action & Adventure&skip=3"))
    }

    @Test
    fun theExtrasAreEverythingAfterTheId() {
        assertEquals("genre=Sci-Fi/Fantasy", CatalogExtras.rawOf("/catalog/movie/id/genre=Sci-Fi/Fantasy.json"))
        assertEquals("search=a%2Fb", CatalogExtras.rawOf("/u/x/catalog/movie/id/search=a%2Fb.json?q=1"))
        assertNull(CatalogExtras.rawOf("/catalog/movie/id.json"))
    }
}
