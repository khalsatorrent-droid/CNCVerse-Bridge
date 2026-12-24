package com.lagradost.cloudstream3.plugins

import com.cncverse.stremiobridge.server.BridgeRuntime
import com.cncverse.stremiobridge.state.RepoState
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** An installed extension, the way CloudStream describes it to extensions. */
data class PluginData(
    val internalName: String,
    val url: String?,
    val isOnline: Boolean,
    val filePath: String,
    val version: Int,
)

/**
 * CloudStream's plugin manager as extensions see it. Some (StremioX, StreamPlay) unload and register their sources again after
 * their settings changed. The class was missing here, so saving those settings failed; now the bridge loads the extensions again.
 */
object PluginManager {
    fun getPluginsOnline(): Array<PluginData> = RepoState.installedPlugins.value
        .map { PluginData(it.internalName, it.localPath, true, it.localPath, it.version) }.toTypedArray()

    fun getPluginsLocal(): Array<PluginData> = emptyArray()

    fun unloadPlugin(absolutePath: String) {
        val now = System.currentTimeMillis()
        // Only after the user opened an extension's settings: StremioX calls this each time it is loaded, too
        if (now - settingsOpenedAt > SETTINGS_MS) return
        synchronized(this) {
            if (reload?.isActive == true) return
            reload = scope.launch {
                delay(1_500) // it goes on registering its sources right after this call; the new settings are saved by then
                ServerState.info("An extension's settings changed - loading the extensions again")
                runCatching { BridgeRuntime.reloadAllPluginsSafely() }.onFailure { ServerState.warn("Reload after a settings change failed: ${it.message}") }
            }
        }
    }

    /** The user opened the settings of an extension (called by the bridge). */
    internal fun settingsOpened() { settingsOpenedAt = System.currentTimeMillis() }

    private const val SETTINGS_MS = 10 * 60_000L
    @Volatile private var settingsOpenedAt = 0L
    private var reload: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
