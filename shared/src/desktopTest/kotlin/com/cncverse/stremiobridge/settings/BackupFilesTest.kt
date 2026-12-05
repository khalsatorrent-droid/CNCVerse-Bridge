package com.cncverse.stremiobridge.settings

import com.cncverse.stremiobridge.server.BridgeRuntime
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupFilesTest {
    private fun withFolder(block: () -> Unit) {
        val old = BridgeRuntime.cacheDir
        val dir = File(System.getProperty("java.io.tmpdir"), "backup-test-${System.nanoTime()}").also { it.mkdirs() }
        try {
            File(dir, "web_prefs.json").writeText("""{"enabled":true,"password":"secret1234"}""")
            File(dir, "simkl.json").writeText("""{"clientId":"","token":"tok"}""")
            File(dir, "profiles.json").writeText("""{"enabled":true,"profiles":[]}""")
            File(dir, "stream_prefs.json").writeText("{}")
            BridgeRuntime.cacheDir = dir.absolutePath
            block()
        } finally {
            BridgeRuntime.cacheDir = old
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a backup with logins holds the website login, Simkl and profiles`() = withFolder {
        val text = SettingsBackup.export(includeSecrets = true)
        assertTrue("web_prefs.json" in text && "simkl.json" in text && "profiles.json" in text && "stream_prefs.json" in text)
    }

    @Test
    fun `a backup without logins leaves the website password and the Simkl login out`() = withFolder {
        val text = SettingsBackup.export(includeSecrets = false)
        assertFalse("secret1234" in text)
        assertFalse("web_prefs.json" in text || "simkl.json" in text)
        assertTrue("profiles.json" in text)
    }
}
