package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.plugin.GlobalPluginManager
import com.cncverse.stremiobridge.repo.PluginInstaller
import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.state.AvailablePlugin
import com.cncverse.stremiobridge.state.PluginInstallState
import com.cncverse.stremiobridge.state.RepoEntry
import com.cncverse.stremiobridge.state.RepoState
import com.cncverse.stremiobridge.state.ServerState
import com.cncverse.stremiobridge.state.ServerStatus
import com.cncverse.stremiobridge.tunnel.CloudflaredManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Shared bridge lifecycle used by the desktop app, the headless server app and
 * the web admin API: loads the plugin registry, refreshes repos, starts/stops
 * the Ktor Stremio server and hot-reloads plugins after install/uninstall or
 * settings changes.
 */
object BridgeRuntime {

    /** Cache dir holding installed plugins (must be set by the app entrypoint). */
    @Volatile
    var cacheDir: String = ""

    /** True when running as the UI-less server app (set by the headless entrypoint). */
    @Volatile
    var headlessMode: Boolean = false

    /** Scope used for background work (server supervision, repo refreshes). */
    @Volatile
    var appScope: CoroutineScope? = null

    private val loadMutex = Mutex()

    /** Background periodic repo-refresh + auto-update job. Cancelled on stop. */
    private var periodicUpdateJob: Job? = null

    private val REFRESH_INTERVAL_MS = 30L * 60L * 1000L // 30 minutes
    private const val IDLE_REFRESH_MS = 3 * 3600_000L - 60_000L

    /** The address the system itself uses to reach the internet (nothing is sent): the right one of several networks. */
    private fun routedAddress(): String? = runCatching {
        java.net.DatagramSocket().use { s -> s.connect(java.net.InetSocketAddress(java.net.InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), 53)); s.localAddress?.hostAddress }
    }.getOrNull()

    private fun up(iface: NetworkInterface) = runCatching { iface.isUp }.getOrDefault(false)

    fun getLocalIpAddress(): String? = try {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.asSequence()?.toList().orEmpty()
        val preferred = interfaces.filter { iface ->
            up(iface) && !iface.isLoopback && !iface.isPointToPoint &&
                (iface.name.contains("wlan", ignoreCase = true) ||
                 iface.name.contains("eth", ignoreCase = true) ||
                 iface.name.contains("en", ignoreCase = true))
        }
        val candidates = if (preferred.isNotEmpty()) preferred else interfaces.filter { iface ->
            up(iface) && !iface.isLoopback && !iface.isPointToPoint &&
            !iface.name.contains("p2p", ignoreCase = true) &&
            !iface.name.contains("dummy", ignoreCase = true) &&
            !iface.name.contains("tun", ignoreCase = true) &&
            !iface.name.contains("rmnet", ignoreCase = true)
        }
        candidates
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .sorted()
            // a PC with virtual networks (WSL, Hyper-V, Docker, VirtualBox) has several: the first by name was often one no TV can reach
            .let { l -> routedAddress()?.takeIf { it in l } ?: l.firstOrNull() }
    } catch (_: Exception) { null }

    /**
     * Loads installed plugins from disk and (re)registers them in the global
     * plugin manager. Serialized by a mutex so app-startup preloads and
     * bridge starts never double-load. Skips the work when plugins are
     * already loaded.
     */
    suspend fun ensurePluginsLoaded() = loadMutex.withLock {
        if (GlobalPluginManager.isPluginsLoaded.value) return@withLock
        doReloadPlugins()
    }

    /** Unconditional plugin reload (after install/uninstall/settings changes). */
    suspend fun forceReloadPlugins() = loadMutex.withLock {
        doReloadPlugins()
    }

    private val pluginMutationMutex = Mutex()

    @Volatile private var stateLoaded = false

    /** Loads health stats and maintenance settings once (the Health screen works before the server starts). */
    fun initState() {
        if (stateLoaded || cacheDir.isBlank()) return
        synchronized(this) {
            if (stateLoaded) return
            com.cncverse.stremiobridge.state.StreamTracker.init(cacheDir)
            StremioServer.loadConfig(cacheDir)
            stateLoaded = true
        }
    }

    private suspend fun doReloadPlugins() {
        reloadOwed = false
        initState()
        val installed = withContext(Dispatchers.IO) { PluginInstaller.loadInstalledPlugins(cacheDir) }
        RepoState.setInstalledPlugins(installed)
        // (an "update available" mark is kept: every reload used to turn it back into "installed", so after installing or
        // updating one extension the waiting updates of all the others - and the "Update all" button - were gone until the next
        // repository check)
        installed.forEach {
            if (RepoState.getInstallState(it.internalName) !is PluginInstallState.UpdateAvailable)
                RepoState.setInstallState(it.internalName, PluginInstallState.Installed)
        }
        val cs3Files = PluginInstaller.getInstalledFiles(cacheDir)
        GlobalPluginManager.reloadAllPlugins(installed, cs3Files)
        StremioServer.initFastCatalogs()
        startSeenClock(installed)
        refreshRunningStatus()
    }

    /** Keeps the plugin list shown on the Server screen in step with what is really loaded. */
    private fun refreshRunningStatus() {
        val st = ServerState.status.value as? ServerStatus.Running ?: return
        val now = ServerState.globalLoadedPlugins.value
        // The address too: it was only read at the start. Started before the Wi-Fi was up (after a reboot) or moved to another
        // network, the app went on showing an address that did not work.
        val ip = getLocalIpAddress() ?: st.ipAddress
        if (ip != st.ipAddress) { CloudflaredManager.deviceIp = ip; ServerState.info("This device's address is now $ip - add-on: http://$ip:${st.port}/manifest.json") }
        if (now != st.loadedPlugins || ip != st.ipAddress) ServerState.updateStatus(st.copy(loadedPlugins = now, ipAddress = ip))
    }

    /** Counts starts and stops, so a start that was overtaken by a stop (or another start) knows it. */
    @Volatile private var run = 0
    private val runLock = Any()

    private var watchdogJob: Job? = null
    private var lastHeal = 0L
    private var deadChecks = 0

    /**
     * Self-healing for unattended runs (a tablet left on overnight): every 2 minutes, if extensions are installed but
     * none is loaded, or the web server has stopped, they are brought back without anybody touching the app.
     */
    private fun startWatchdog(port: Int) {
        watchdogJob?.cancel()
        watchdogJob = appScope?.launch(Dispatchers.IO) {
            while (isActive) {
                // (every minute while somebody watches, every two otherwise)
                delay(if (PowerUse.inUse) 60_000L else 120_000L)
                runCatching {
                    if (ServerState.status.value !is ServerStatus.Running) return@runCatching
                    if (!StremioServer.isRunning) {
                        ServerState.warn("Watchdog: web server was down, starting it again")
                        cameBack(StremioServer.start(port, cacheDir))
                        deadChecks = 0
                    } else if (MediaServer.isStreaming()) {
                        // a video is being served right now, so the web server works: a failed check here is only a busy
                        // moment, and restarting would cut the video that is playing
                        deadChecks = 0
                    } else if (!StremioServer.answers()) {
                        // "running" but not answering (frozen after the phone slept, or the socket was lost): twice in a row -> restart it
                        deadChecks++
                        if (deadChecks >= 2) {
                            ServerState.warn("Watchdog: web server stopped answering, starting it again")
                            runCatching { StremioServer.restartEngine() }.onFailure {
                                StremioServer.stop(); cameBack(StremioServer.start(port, cacheDir))
                            }
                            deadChecks = 0
                        }
                    } else deadChecks = 0
                    val installed = PluginInstaller.loadInstalledPlugins(cacheDir)
                    val active = ServerState.globalLoadedPlugins.value.count { it.apiRegistered }
                    val since = System.currentTimeMillis() - lastHeal
                    if (installed.isNotEmpty() && active == 0 && GlobalPluginManager.isPluginsLoaded.value && since > 4 * 60 * 1000L) {
                        lastHeal = System.currentTimeMillis()
                        ServerState.warn("Watchdog: ${installed.size} extension(s) installed but none loaded, reloading them")
                        forceReloadPlugins()
                        runCatching { StremioServer.preWarmHomepages() }
                    }
                    refreshRunningStatus()
                }.onFailure { e -> ServerState.warn("Watchdog error: ${e.message}") }
            }
        }
    }

    /** The web server is up again; its old port can be taken by now, and the app and the tunnel have to know the new one. */
    private fun cameBack(port: Int) {
        val st = ServerState.status.value as? ServerStatus.Running ?: return
        if (st.port == port) return
        ServerState.warn("The bridge is now on port $port (port ${st.port} is in use) - add-on: http://${st.ipAddress}:$port/manifest.json")
        ServerState.updateStatus(st.copy(port = port))
    }

    /** Starts the "installed since" clock used by auto-uninstall. */
    private fun startSeenClock(installed: List<com.cncverse.stremiobridge.state.InstalledPlugin>) {
        installed.forEach { com.cncverse.stremiobridge.state.StreamTracker.ensureSeen(it.internalName, it.displayName) }
    }

    /**
     * Install a plugin and hot-reload it into the running server. Several tapped one after the other are all installed first and
     * loaded once: every one of them used to unload and load every extension of the bridge again.
     */
    suspend fun installPlugin(ap: AvailablePlugin): Boolean {
        changesWaiting.incrementAndGet()
        var counted = true
        try {
            return pluginMutationMutex.withLock {
                changesWaiting.decrementAndGet(); counted = false
                val success = PluginInstaller.installPlugin(ap, cacheDir)
                if (success) reloadOwed = true
                if (reloadOwed && changesWaiting.get() == 0) {
                    ServerState.info("Loading installed plugin '${ap.plugin.name}'…")
                    forceReloadPlugins()
                }
                success
            }
        } finally {
            // given up while waiting (the screen was left): the loading the others left to this one is still done
            if (counted && changesWaiting.decrementAndGet() == 0 && reloadOwed) appScope?.launch(Dispatchers.IO) { if (reloadOwed) reloadAllPluginsSafely() }
        }
    }

    /** Installs that wait for their turn, and whether an earlier one left the loading to the last of them. */
    private val changesWaiting = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var reloadOwed = false

    /**
     * "Update all": every waiting update is downloaded, then the extensions are loaded once. The button used to install them
     * one by one, each followed by a reload of every extension - ten updates meant ten full reloads in a row.
     */
    suspend fun updateAllPlugins() = pluginMutationMutex.withLock {
        PluginInstaller.autoUpdateInstalled(cacheDir)
        ServerState.info("Loading the updated extensions…")
        forceReloadPlugins()
    }

    /**
     * Extensions whose file is gone are downloaded again. One change of the extensions at a time: the background checks ran next to
     * an install by hand, and the reload of one read the saved list before the other had written its extension into it.
     */
    private suspend fun repairPlugins() = pluginMutationMutex.withLock {
        if (PluginInstaller.repairMissingFiles(cacheDir) > 0) forceReloadPlugins()
    }

    /** Full plugin reload that waits for any install/uninstall in progress (nightly maintenance). */
    suspend fun reloadAllPluginsSafely() = pluginMutationMutex.withLock {
        ServerState.info("Reloading all plugins…")
        forceReloadPlugins()
    }

    /** Uninstall a plugin and hot-reload. */
    suspend fun uninstallPlugin(internalName: String) = pluginMutationMutex.withLock {
        withContext(Dispatchers.IO) { PluginInstaller.uninstallPlugin(internalName, cacheDir) }
        forceReloadPlugins()
    }

    /**
     * Bulk-uninstall a list of plugins (deletes their files) then does a
     * single [forceReloadPlugins] pass — more efficient than calling
     * [uninstallPlugin] in a loop.
     */
    suspend fun uninstallPlugins(internalNames: List<String>) = pluginMutationMutex.withLock {
        if (internalNames.isEmpty()) return
        withContext(Dispatchers.IO) { internalNames.forEach { PluginInstaller.uninstallPlugin(it, cacheDir) } }
        forceReloadPlugins()
    }

    /**
     * Removes a repository together with every extension it installed: deletes
     * their .cs3 / converted jar files, strips them from the global disabled
     * set, then hot-reloads once.
     */
    suspend fun removeRepo(url: String) = pluginMutationMutex.withLock {
        val pluginsToRemove = RepoState.installedPlugins.value
            .filter { it.repoUrl == url }
            .map { it.internalName }
            .toSet()
        // The disabled set may hold the display-name slug — collect it while the APIs are still loaded
        val cleanupIds = pluginsToRemove.toMutableSet()
        StremioServer.loadedApis.forEach { api ->
            if (api.pluginInternalName in pluginsToRemove || api.internalName in pluginsToRemove) {
                cleanupIds += StremioServer.publicNameSlug(api.name)
            }
        }

        val removed = withContext(Dispatchers.IO) { RepoManager.removeRepo(url, cacheDir) }
        cleanupIds += removed

        cleanupIds.forEach { StremioServer.disabledPlugins.remove(it) }
        StremioServer.saveDisabledPlugins()
        forceReloadPlugins()
    }

    /**
     * Adds a repository and auto-installs every extension it publishes.
     *
     * @param disableNewPluginsByDefault keep the freshly installed extensions
     *   out of the global manifest — users opt in from their profile (used for
     *   user-initiated installs); pass false for admin installs.
     * @return the fetched [RepoEntry] (with `.error` set when the fetch
     *   failed), or null when the URL was already installed.
     */
    suspend fun addRepo(
        url: String,
        saveGlobally: Boolean = true,
        autoInstallAll: Boolean = true,
        disableNewPluginsByDefault: Boolean = true,
    ): RepoEntry? {
        val entry = RepoManager.addRepo(url, saveGlobally = saveGlobally) ?: return null
        if (entry.error != null) return entry
        if (autoInstallAll) {
            val installed = installAllFromRepo(entry.url, disableNewPluginsByDefault)
            ServerState.info(
                "Repo '" + entry.name.ifBlank { entry.url } + "': " + installed +
                    " extension(s) available locally" +
                    (if (disableNewPluginsByDefault) " (disabled by default — opt in via profiles or admin)" else "")
            )
        }
        return entry
    }

    /**
     * Installs every extension offered by [repoUrl] that is not installed yet
     * and hot-reloads the plugin set once at the end. Returns how many
     * extensions were newly installed.
     */
    suspend fun installAllFromRepo(repoUrl: String, disableNewPluginsByDefault: Boolean = true): Int = pluginMutationMutex.withLock {
        val before = RepoState.installedPlugins.value.map { it.internalName }.toSet()
        val toInstall = RepoState.availablePlugins.value.filter {
            it.repoEntry.url == repoUrl && it.plugin.internalName !in before
        }
        if (toInstall.isEmpty()) return@withLock 0
        ServerState.info("Downloading " + toInstall.size + " extension(s) from " + repoUrl)
        val ok = PluginInstaller.installSeveral(toInstall, cacheDir).size
        if (ok > 0) {
            if (disableNewPluginsByDefault) {
                RepoState.installedPlugins.value
                    .filter { it.repoUrl == repoUrl && it.internalName !in before }
                    .forEach { StremioServer.setPluginDisabled(it.internalName, disabled = true) }
                ServerState.info("$ok new extension(s) disabled by default (enable per profile or via admin)")
            }
            ServerState.info("Loading $ok new extension(s)…")
            forceReloadPlugins()
            if (disableNewPluginsByDefault) {
                val newlyInstalledNames = RepoState.installedPlugins.value
                    .filter { it.repoUrl == repoUrl && it.internalName !in before }
                    .map { it.internalName }.toSet()
                // Plugin level only: per-source entries would override the plugin switch
                // (enabling the plugin later must turn its sources on)
                StremioServer.loadedApis.filter { it.pluginInternalName in newlyInstalledNames || it.internalName in newlyInstalledNames }.forEach { api ->
                    StremioServer.setPluginDisabled(api.pluginInternalName, disabled = true)
                }
            }
            // Normalize the disabled set to remove any alias duplicates just created
            StremioServer.cleanupDisabledPlugins()
        }
        ok
    }

    /**
     * Mirrors the Android StremioForegroundService.startBridge flow:
     *  1. Load installed plugin registry from disk
     *  2. Refresh repos (background, non-blocking) + auto-update outdated plugins
     *  3. Wait for the global plugin load to finish
     *  4. Start the Ktor Stremio HTTP server
     */
    suspend fun startBridge(preferredPort: Int = 8080) {
        val mine = synchronized(runLock) { ++run }
        fun stopped() = run != mine
        ServerState.updateStatus(ServerStatus.Starting("Loading plugin registry…"))
        initState()
        RepoManager.loadSavedRepos()
        // Same-named extensions from two repos that shared one file get their own (re-downloaded below)
        val separated = withContext(Dispatchers.IO) {
            runCatching { PluginInstaller.separateSharedFiles(cacheDir) }
                .onFailure { ServerState.warn("Shared-file check failed: ${it.message}") }
                .getOrDefault(0)
        }
        // Drop extensions whose repo was deleted + stray .cs3/.jar files left by older builds
        val pruned = withContext(Dispatchers.IO) {
            runCatching { PluginInstaller.pruneOrphans(cacheDir, RepoState.repos.value.map { it.url }) }
                .onFailure { ServerState.warn("Orphan cleanup failed: ${it.message}") }
                .getOrDefault(emptyList())
        }
        // Plugins may have been preloaded at app start — drop the pruned ones from memory too
        if ((pruned.isNotEmpty() || separated > 0) && GlobalPluginManager.isPluginsLoaded.value) forceReloadPlugins()

        val installed = withContext(Dispatchers.IO) { PluginInstaller.loadInstalledPlugins(cacheDir) }
        RepoState.setInstalledPlugins(installed)
        installed.forEach { RepoState.setInstallState(it.internalName, PluginInstallState.Installed) }
        ServerState.info("Found ${installed.size} installed plugin(s)")
        if (stopped()) return
        ServerState.updateStatus(ServerStatus.Starting("Refreshing repos…"))

        // Refresh repos in background (does NOT block server startup)
        appScope?.launch(Dispatchers.IO) {
            runCatching {
                RepoManager.refreshAllRepos()
                // Installed extensions whose file is gone (e.g. an interrupted update) are re-fetched
                repairPlugins()
                val toUpdate = RepoState.installedPlugins.value.filter {
                    RepoState.getInstallState(it.internalName) is PluginInstallState.UpdateAvailable
                }
                if (toUpdate.isNotEmpty()) {
                    ServerState.info("Auto-updating ${toUpdate.size} plugin(s)…")
                    updateAllPlugins()
                }

                // Fresh headless install (no installed_plugins.json on disk yet):
                // download everything the configured repos offer so the server
                // works out of the box — "install a repo, get all its extensions".
                if (headlessMode && !File(cacheDir, "installed_plugins.json").exists()) {
                    val repoUrls = RepoState.availablePlugins.value.map { it.repoEntry.url }.distinct()
                    if (repoUrls.isNotEmpty()) {
                        ServerState.info("Fresh install — downloading all extensions from ${repoUrls.size} repo(s)…")
                        repoUrls.forEach { installAllFromRepo(it) }
                    }
                }
            }.onFailure { e ->
                ServerState.warn("Repo refresh error: ${e.message}")
            }
        }

        // The server starts at once: extensions load in the background (that is what used to hold the start back for a minute).
        // Requests that arrive before they are loaded wait for them (see the stream search), the Server screen's plugin count
        // follows the load (refreshRunningStatus).
        val ipAddress = getLocalIpAddress() ?: "127.0.0.1"
        CloudflaredManager.deviceIp = ipAddress
        if (stopped()) return
        val boundPort = StremioServer.start(preferredPort, cacheDir)

        // Stop pressed while this start was under way: the server came up afterwards and ran on, with the app showing "Stopped"
        val cameUp = synchronized(runLock) {
            if (!stopped()) ServerState.updateStatus(
                ServerStatus.Running(
                    port          = boundPort,
                    loadedPlugins = ServerState.globalLoadedPlugins.value,
                    ipAddress     = ipAddress,
                )
            )
            !stopped()
        }
        if (!cameUp) {
            if (ServerState.status.value !is ServerStatus.Starting) StremioServer.stop()
            return
        }
        ServerState.info("🎬 Bridge running at http://$ipAddress:$boundPort/manifest.json")
        // Settings › Keep running › "Start the Stremio link with the bridge": the tunnel (and the fixed link) come up by themselves
        // In the background: on Android this start-up runs on the main thread, and checking cloudflared (it runs
        // "cloudflared --version", up to 10 s) and starting it there froze the whole app at every start of the bridge.
        if (com.cncverse.stremiobridge.state.AutoStart.stremioLink && !ServerState.isStremioMode.value) {
            (appScope ?: CoroutineScope(Dispatchers.IO)).launch(Dispatchers.IO) {
                if (ServerState.isStremioMode.value || stopped()) return@launch
                if (com.cncverse.stremiobridge.tunnel.CloudflaredManager.isInstalled()) {
                    if (stopped()) return@launch
                    ServerState.isStremioMode.value = true
                    ServerState.info("Starting the Stremio link (set to start with the bridge)")
                    if (!com.cncverse.stremiobridge.tunnel.CloudflaredManager.startTunnel(boundPort)) ServerState.isStremioMode.value = false
                } else ServerState.warn("The Stremio link is set to start with the bridge, but cloudflared is not downloaded yet - turn on Stremio Mode once")
            }
        }

        val afterStart: suspend () -> Unit = afterStart@{
            runCatching { ensurePluginsLoaded() }
                .onFailure { e -> ServerState.warn("Plugin load failed: ${e.message}") }
            if (!GlobalPluginManager.isPluginsLoaded.value) {
                withTimeoutOrNull(60_000) { GlobalPluginManager.isPluginsLoaded.first { it } }
                    ?: ServerState.warn("Timed out waiting for plugin load - the watchdog will try again")
            }
            // Strip any stale alias entries from disabledPlugins so that the admin toggle
            // UI can reliably enable extensions (ghost entries from legacy saves are removed).
            StremioServer.cleanupDisabledPlugins()
            refreshRunningStatus()
            if (stopped()) return@afterStart
            // Load every home page (genres + items) once the extensions are there; after that a page is loaded again when it is opened
            runCatching { StremioServer.preWarmHomepages() }
                .onFailure { e -> ServerState.warn("Startup pre-warm error: ${e.message}") }
        }
        val bgScope = appScope
        if (bgScope != null) bgScope.launch(Dispatchers.IO) { afterStart() } else afterStart()

        // Start 30-min extension update checker
        synchronized(runLock) {
            if (!stopped()) {
                startPeriodicUpdateCheck()
                startWatchdog(boundPort)
            }
        }
    }

    /** Launches a background loop that refreshes repos and auto-updates plugins every 30 minutes. */
    private fun startPeriodicUpdateCheck() {
        periodicUpdateJob?.cancel()
        periodicUpdateJob = appScope?.launch(Dispatchers.IO) {
            // First check after 30 minutes
            delay(REFRESH_INTERVAL_MS)
            var last = System.currentTimeMillis()
            while (isActive) {
                // Nobody used the bridge since the last check: every 3 hours is enough (each check downloads the list of every repository)
                if (PowerUse.lastUse < last && System.currentTimeMillis() - last < IDLE_REFRESH_MS) { delay(REFRESH_INTERVAL_MS); continue }
                last = System.currentTimeMillis()
                runCatching {
                    ServerState.info("Periodic update check — refreshing repos…")
                    RepoManager.refreshAllRepos()
                    repairPlugins()
                    val toUpdate = RepoState.installedPlugins.value.filter {
                        RepoState.getInstallState(it.internalName) is PluginInstallState.UpdateAvailable
                    }
                    if (toUpdate.isNotEmpty() && (MediaServer.isStreaming() || Relay.stats().second > 0)) {
                        // reloading the extensions stops their own local servers, and with them a video that plays through one
                        ServerState.info("Extension updates found (${toUpdate.size}) - installing them at the next check, a video is playing now")
                    } else if (toUpdate.isNotEmpty()) {
                        // while somebody looks for something, unloading the extensions would end the search with nothing
                        val from = System.currentTimeMillis()
                        while (System.currentTimeMillis() - PowerUse.lastUse < 60_000L && System.currentTimeMillis() - from < 20 * 60_000L) delay(15_000)
                        ServerState.info("Auto-updating ${toUpdate.size} plugin(s)…")
                        updateAllPlugins()
                        // Updated plugins need fresh home pages now rather than at the
                        // next refresh (when anybody opens home pages at all)
                        if (StremioServer.catalogsUsed()) runCatching { StremioServer.preWarmHomepages() }
                            .onFailure { e -> ServerState.warn("Periodic pre-warm error: ${e.message}") }
                    } else {
                        ServerState.info("Periodic check complete — all plugins up to date")
                    }
                }.onFailure { e ->
                    ServerState.warn("Periodic update check failed: ${e.message}")
                }
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    /** Stop the addon server and tunnel (admin fallback engine is handled by the web admin). */
    fun stopBridge() {
        synchronized(runLock) {
            run++
            periodicUpdateJob?.cancel()
            periodicUpdateJob = null
            watchdogJob?.cancel()
            watchdogJob = null
            ServerState.updateStatus(ServerStatus.Stopped)
        }
        StremioServer.stop()
        ServerState.info("Server stopped by user")
    }
}
