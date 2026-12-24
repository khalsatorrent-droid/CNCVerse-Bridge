package com.cncverse.stremiobridge.android

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.cncverse.stremiobridge.server.BridgeRuntime
import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.state.*
import com.cncverse.stremiobridge.ui.MainScreen
import com.cncverse.stremiobridge.plugin.GlobalPluginManager
import com.cncverse.stremiobridge.plugin.PluginLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
class MainActivity : com.lagradost.cloudstream3.MainActivity() {

    companion object {
        @Volatile private var uiGuardInstalled = false

        // Settings backup: the system file picker (hooks used by Settings -> Backup & import). Kept outside the screen: Android can
        // close it while the picker is open (turned phone, little memory), and the backup file was then left empty.
        private var pendingSave: Pair<String, (String?) -> Unit>? = null
        private var pendingOpen: ((String?) -> Unit)? = null
        private const val MAX_IMPORT_BYTES = 40 * 1024 * 1024
    }

    private var serviceBound = false
    private var bridgeService: StremioForegroundService? = null
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)


    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            bridgeService = (binder as StremioForegroundService.LocalBinder).getService()
            serviceBound = true
        }
        override fun onServiceDisconnected(name: ComponentName) {
            bridgeService = null
            serviceBound = false
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // The bridge runs without it too, only its notification is not shown. It was never started without the permission, and after
        // refusing twice Android does not even ask any more: Start did nothing at all.
        if (!granted) Toast.makeText(this, "Notifications are off: the bridge runs without showing its status", Toast.LENGTH_LONG).show()
        startBridgeService()
    }


    private val createDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val pending = pendingSave
        pendingSave = null
        if (pending != null) {
            if (uri == null) {
                pending.second(null)
            } else {
                activityScope.launch(Dispatchers.IO) {
                    val msg = try {
                        contentResolver.openOutputStream(uri, "wt")?.use { it.write(pending.first.toByteArray()) }
                        "Backup saved"
                    } catch (e: Exception) {
                        "Could not save the file: ${e.message}"
                    }
                    pending.second(msg)
                }
            }
        }
    }

    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val pending = pendingOpen
        pendingOpen = null
        if (pending != null) {
            if (uri == null) {
                pending(null)
            } else {
                activityScope.launch(Dispatchers.IO) {
                    val text = try {
                        // (a video picked by mistake does not fit into the memory)
                        contentResolver.openInputStream(uri)?.use { ins ->
                            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024)
                            while (out.size() <= MAX_IMPORT_BYTES) { val n = ins.read(buf); if (n < 0) break; out.write(buf, 0, n) }
                            if (out.size() > MAX_IMPORT_BYTES) null else String(out.toByteArray())
                        }
                    } catch (e: Exception) {
                        null
                    }
                    pending(text)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = this
    }

    override fun onPause() {
        super.onPause()
        if (com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity == this) {
            com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val save: (String, String, (String?) -> Unit) -> Unit = { name, content, done ->
            pendingSave = content to done
            createDocLauncher.launch(name)
        }
        val open: ((String?) -> Unit) -> Unit = { done ->
            pendingOpen = done
            openDocLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        }
        mySave = save; myOpen = open
        com.cncverse.stremiobridge.settings.FileTransferHost.saveText = save
        com.cncverse.stremiobridge.settings.FileTransferHost.openText = open

        // Edge-to-edge display for true AMOLED experience
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Prevent crashes on the UI thread caused by missing plugin methods
        // (set up once per process: it used to be added again every time the screen was created - each rotation, each
        // reopening of the app - one inside the other, without end)
        if (!uiGuardInstalled) { uiGuardInstalled = true; android.os.Handler(android.os.Looper.getMainLooper()).post {
            while (true) {
                try {
                    android.os.Looper.loop()
                } catch (e: Throwable) {
                    if (e is NoSuchMethodError || e is NoClassDefFoundError || e is LinkageError) {
                        ServerState.warn("Plugin attempted to use a missing method/class on UI thread: $e\n" + e.stackTrace.take(12).joinToString("\n") { "    at $it" })
                        if (runCatching { com.cncverse.stremiobridge.plugin.PopupGuard.abortBrokenPluginUi() }.getOrDefault(false))
                            ServerState.warn("Closed the extension's broken settings screen")
                    } else {
                        ServerState.warn("Caught unhandled UI exception: $e\n" + e.stackTrace.take(12).joinToString("\n") { "    at $it" })
                    }
                }
            }
        } }

        // Bind to service if already running
        Intent(this, StremioForegroundService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }

        // Pre-load repo list into state (before setContent so UI sees initial data)
        RepoManager.loadSavedRepos()

        // Pre-load installed plugins so the Extensions screen is browsable before the server starts
        activityScope.launch(Dispatchers.IO) {
            if (GlobalPluginManager.loader == null) {
                GlobalPluginManager.loader = PluginLoader(applicationContext)
            }
            BridgeRuntime.ensurePluginsLoaded()

            // Fetch metadata and available plugins immediately so the UI is populated
            RepoManager.refreshAllRepos()
        }

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            MainScreen(
                statusFlow          = ServerState.status,
                logsFlow            = ServerState.logs,
                onStart             = ::onStartPressed,
                onStop              = ::onStopPressed,
                onCopyUrl           = { url -> copyToClipboard("Stremio URL", url) },
                onCopyLogs          = { logText -> copyToClipboard("Logs", logText) },
                onOpenSettings      = { id -> GlobalPluginManager.loader?.openPluginSettings(id, this@MainActivity) },
                // The running server picks up reloaded plugins through StremioServer.loadedApis
                onInstallPlugin     = { ap -> BridgeRuntime.installPlugin(ap) },
                onUninstallPlugin   = { internalName -> BridgeRuntime.uninstallPlugin(internalName) },
                onAddRepo           = { url -> RepoManager.addRepo(url) },
                onRemoveRepo        = { url -> activityScope.launch(Dispatchers.IO) { BridgeRuntime.removeRepo(url) } },
                onRefreshRepos      = { RepoManager.refreshAllRepos() },
                windowWidthClass    = windowSizeClass.widthSizeClass,
            )
        }
    }

    private fun onStartPressed() {
        if (ServerState.status.value is ServerStatus.Running) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

            if (!notifGranted) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startBridgeService()
    }

    private fun onStopPressed() {
        // stopped by hand: no restarting it in the background until it is started again
        KeepAlive.setWanted(applicationContext, false)
        bridgeService?.stopServer()
        stopService(Intent(this, StremioForegroundService::class.java))
        // in the background: stopping the server, tunnel and cache on the main thread froze the screen
        if (ServerState.status.value !is ServerStatus.Stopped) activityScope.launch(Dispatchers.IO) { runCatching { BridgeRuntime.stopBridge() } }
    }

    /** Asks once to be exempt from battery optimisation, the main reason Android closes the app in the background. */
    private fun askBatteryExemption() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val prefs = getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("battery_asked", false)) return
            prefs.edit().putBoolean("battery_asked", true).apply()
            @Suppress("BatteryLife")
            startActivity(
                Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:$packageName"))
            )
        }
    }

    private fun startBridgeService() {
        askBatteryExemption()
        KeepAlive.setWanted(applicationContext, true)
        com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = this
        val intent = Intent(this, StremioForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied!", Toast.LENGTH_SHORT).show()
    }

    // Popups extensions open on their own are closed while the app is on screen (Settings > Streams > Block extension popups)
    override fun onStart() {
        super.onStart()
        com.cncverse.stremiobridge.plugin.PopupGuard.start(this)
    }

    override fun onStop() {
        com.cncverse.stremiobridge.plugin.PopupGuard.stop(this)
        super.onStop()
    }

    private var mySave: ((String, String, (String?) -> Unit) -> Unit)? = null
    private var myOpen: (((String?) -> Unit) -> Unit)? = null

    override fun onDestroy() {
        super.onDestroy()
        // These app-wide hooks point back into this screen. The server keeps the app's process alive for days after the screen
        // is closed, and through them the closed screen (its whole interface) stayed in memory all that time.
        com.cncverse.stremiobridge.settings.FileTransferHost.let { h ->
            if (h.saveText === mySave) h.saveText = null
            if (h.openText === myOpen) h.openText = null
        }
        mySave = null; myOpen = null
        if (com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity == this) {
            com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = null
        }
        // (bound as soon as bindService was called, not only once the service answered)
        runCatching { unbindService(serviceConnection) }
        serviceBound = false
    }

    private fun isSubscribed(): Boolean {
        val settings = com.cncverse.stremiobridge.repo.loadExtensionSettings()
        val mode = settings["KEY_MODE"]
        val token = settings["KEY_LICENSE_TOKEN"]
        val expiresAt = settings["KEY_EXPIRES_AT"]?.toLongOrNull() ?: 0L
        val nowSeconds = System.currentTimeMillis() / 1000
        return mode == "subscription" && token != null && (expiresAt == 0L || nowSeconds < expiresAt)
    }

    private fun shouldBlockIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action == Intent.ACTION_VIEW && isSubscribed()) {
            val url = intent.dataString ?: return false
            if (url.contains("omg10.com")) {
                ServerState.info("Blocked ad URL via subscription")
                return true
            }
        }
        return false
    }

    override fun startActivity(intent: Intent?) {
        if (shouldBlockIntent(intent)) return
        super.startActivity(intent)
    }

    override fun startActivity(intent: Intent?, options: Bundle?) {
        if (shouldBlockIntent(intent)) return
        super.startActivity(intent, options)
    }
}
