package com.cncverse.stremiobridge.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CloudStreamBackupTest {
    private val csBackup = """
        {"datastore":{"_Bool":{"ANIMEPAHE_CF_SILENT":true},"_Int":{},"_String":{
          "REPOSITORIES_KEY":"[{\"iconUrl\":null,\"name\":\"R\",\"url\":\"https://example.com/repo.json\"}]",
          "ANIMEPAHE_CF_COOKIES":"abc",
          "PLUGINS_KEY":"[]",
          "result_resume_watching/123":"x",
          "home_api_used":"y"},
          "_Long":{},"_Float":{},"_StringSet":{}},
         "settings":{"_Bool":{},"_Int":{},"_String":{},"_Long":{},"_Float":{},"_StringSet":{}}}
    """.trimIndent()

    @Test
    fun `reads repositories and extension settings from a CloudStream backup`() {
        val b = assertNotNull(parseCloudStreamBackup(csBackup))
        assertEquals(listOf("https://example.com/repo.json"), b.repos)
        assertEquals(mapOf("ANIMEPAHE_CF_SILENT" to "true", "ANIMEPAHE_CF_COOKIES" to "abc"), b.settings)
    }

    @Test
    fun `the bridge's own backup and other text are not taken for a CloudStream backup`() {
        assertNull(parseCloudStreamBackup("""{"app":"CNCVerse Bridge","format":1}"""))
        assertNull(parseCloudStreamBackup("not json"))
    }
}
