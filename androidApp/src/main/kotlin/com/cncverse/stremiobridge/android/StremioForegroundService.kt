package com.cncverse.stremiobridge.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cncverse.stremiobridge.plugin.GlobalPluginManager
import com.cncverse.stremiobridge.plugin.PluginLoader
import com.cncverse.stremiobridge.repo.PluginInstaller
import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.server.BridgeRuntime
import com.cncverse.stremiobridge.server.StremioServer
import com.cncverse.stremiobridge.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.distinctUntilChanged
import java.net.Inet4Address
import java.net.NetworkInterface

private const val TAG          = "StremioForegroundSvc"
private const val NOTIF_ID     = 1001
private const val DEFAULT_PORT = 8080

/**
 * Android Foreground Service that:
 *  1. Loads installed repos from persistence
 *  2. Refreshes repo metadata (fetch only — no bulk download)
 *  3. Auto-updates any installed plugins that have a newer version available
 *  4. Loads installed .cs3 plugins via PathClassLoader
 *  5. Starts the Ktor Stremio HTTP server
 *  6. Shows a persistent notification with server status
 */
class StremioForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): StremioForegroundService = this@StremioForegroundService
    }

    companion object {
        /** True while the service runs (the keep-alive checks read it). */
        @Volatile var alive = false
        /** The stop that is still under way (it runs in the background); a start waits for it. */
        @Volatile private var stopping: Job? = null
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var cpuLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent): IBinder = binder

    /**
     * Keeps the processor and Wi-Fi on while the bridge runs, so the system does not put it to sleep (the tunnel would drop). Wi-Fi
     * at full power is a large part of what the bridge cost while nobody used it: on battery it is only asked for while a player
     * uses the bridge ([com.cncverse.stremiobridge.server.PowerUse]); in between Wi-Fi stays connected in its normal mode, and the
     * first request switches it back. Plugged in (a TV stick, a tablet on its charger) it stays at full power.
     */
    @Synchronized
    private fun acquireLocks() {
        runCatching {
            if (cpuLock?.isHeld != true) {
                cpuLock = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "CNCVerseBridge:server")
                    .apply { setReferenceCounted(false); acquire() }
            }
        }
        locksWanted = true
        com.cncverse.stremiobridge.server.PowerUse.onChange = { setWifi() }
        runCatching {
            if (plugReceiver == null) plugReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) { setWifi() }
            }.also { r ->
                registerReceiver(r, android.content.IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) })
            }
        }
        setWifi()
    }

    private var locksWanted = false
    private var wifiFull = false
    private var plugReceiver: android.content.BroadcastReceiver? = null

    private fun pluggedIn(): Boolean = runCatching {
        val b = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return@runCatching true
        b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0 || !b.getBooleanExtra(android.os.BatteryManager.EXTRA_PRESENT, true)
    }.getOrDefault(true)

    /** The Wi-Fi lock that fits this moment. The new one is taken before the old one is given back. */
    @Suppress("DEPRECATION")
    @Synchronized
    private fun setWifi() {
        if (!locksWanted) return
        val full = com.cncverse.stremiobridge.server.PowerUse.inUse || pluggedIn()
        if (wifiLock?.isHeld == true && wifiFull == full) return
        runCatching {
            val old = wifiLock
            val mode = if (full) android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF else android.net.wifi.WifiManager.WIFI_MODE_FULL
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createWifiLock(mode, "CNCVerseBridge:wifi")
                .apply { setReferenceCounted(false); acquire() }
            wifiFull = full
            old?.takeIf { it.isHeld }?.release()
        }
    }

    @Synchronized
    private fun releaseLocks() {
        locksWanted = false
        com.cncverse.stremiobridge.server.PowerUse.onChange = null
        plugReceiver?.let { r -> runCatching { unregisterReceiver(r) } }
        plugReceiver = null
        runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        cpuLock = null; wifiLock = null
    }

    /** Swiping the app away must not stop the server: make sure it keeps running (or comes back). */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (ServerState.status.value is ServerStatus.Stopped) return
        runCatching {
            val i = Intent(applicationContext, StremioForegroundService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        }
        // in case that was not allowed or the phone maker closes the process anyway: a check in a few seconds
        KeepAlive.checkSoon(applicationContext)
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")
    }

    private var liveJob: Job? = null
    private var startJob: Job? = null

    /** Keeps the notification text true: extensions loaded now, and whether the Stremio link is online. */
    private fun startLiveNotification() {
        if (liveJob?.isActive == true) return
        liveJob = serviceScope.launch {
            kotlinx.coroutines.flow.combine(
                ServerState.status, ServerState.globalLoadedPlugins,
                ServerState.isStremioMode, ServerState.activeTunnelUrl,
            ) { st, plugins, stremio, tunnel ->
                val running = st as? ServerStatus.Running ?: return@combine null
                val n = plugins.count { it.apiRegistered }
                val ext = if (n == 0 && plugins.isEmpty()) "loading extensions…" else "$n extensions"
                val link = if (!stremio) "" else if (tunnel.isNullOrBlank()) " · link starting…" else " · link online"
                "Running on ${running.ipAddress}:${running.port} · $ext$link"
            }.filterNotNull().distinctUntilChanged().collect { updateNotification(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand")
        alive = true
        acquireLocks()
        startLiveNotification()
        if (ServerState.status.value is ServerStatus.Running && StremioServer.isRunning) {
            Log.i(TAG, "Server is already running, skipping restart.")
            val ipAddress = getLocalIpAddress() ?: "localhost"
            val loadedCount = ServerState.globalLoadedPlugins.value.count { it.apiRegistered }
            goForeground("Running on $ipAddress:${ServerState.serverPort} · $loadedCount plugins active")
            return START_STICKY
        }
        if (!goForeground("Starting CNCVerse Bridge…")) return START_NOT_STICKY
        // Asked to start again while the first start is still under way (the app swiped away during start-up, a second tap):
        // a second start used to run next to the first - two loads of the extensions and two servers fighting for the port.
        if (startJob?.isActive == true) return START_STICKY
        ServerState.updateStatus(ServerStatus.Starting("Initialising…"))

        // Not on the main thread (serviceScope is the main one): the start loads the saved state, starts the web server, the cache and
        // the tunnel - disk and process work that made the whole app (this screen too) hang while it ran
        startJob = serviceScope.launch(Dispatchers.Default) {
            stopping?.join()
            runCatching { startBridge() }
                .onFailure { e ->
                    if (e is CancellationException) throw e // the service was closed: no error
                    Log.e(TAG, "Bridge failed", e)
                    ServerState.error("Fatal error: ${e.message}")
                    ServerState.updateStatus(ServerStatus.Error(e.message ?: "Unknown error"))
                    updateNotification("Error: ${e.message}")
                }
        }

        return START_STICKY
    }

    /**
     * Android 12+ can refuse this when it restarts the service by itself in the background (no battery exemption). The refusal is
     * an exception: it closed the app, Android started the service again, and so on. Now the service ends and the next check
     * (KeepAlive) or opening the app starts it.
     */
    private fun goForeground(text: String): Boolean = try {
        startForeground(NOTIF_ID, buildNotification(text)); true
    } catch (e: Exception) {
        Log.w(TAG, "Not allowed to run in the background now: ${e.message}")
        ServerState.warn("[Keep running] Android did not allow the bridge to start in the background - open the app, or allow it to run without battery limits (Settings)")
        if (ServerState.status.value !is ServerStatus.Running) { releaseLocks(); alive = false; stopSelf() }
        false
    }

    private suspend fun startBridge() {
        updateNotification("Starting CNCVerse Bridge…")
        // Same lifecycle as the desktop app: registry → repo refresh + auto-update →
        // plugins → Ktor server, plus health tracking, nightly maintenance and pre-warm
        BridgeRuntime.startBridge(DEFAULT_PORT)
        val running = ServerState.status.value as? ServerStatus.Running ?: return
        updateNotification("Running on ${running.ipAddress}:${running.port} · ${running.loadedPlugins.count { it.apiRegistered }} plugins active")
    }

    override fun onDestroy() {
        super.onDestroy()
        alive = false
        // closed while it should run (not Stop): ask for a check soon
        if (KeepAlive.wanted(applicationContext)) KeepAlive.checkSoon(applicationContext, 10_000)
        releaseLocks()
        stopServer()
        serviceScope.cancel()
        Log.i(TAG, "Service destroyed")
    }

    fun stopServer() {
        // The web server, the tunnel, the cache and the media server are stopped in the background: stopping them took seconds on
        // the main thread. A start that follows waits for this to end.
        // (a start still under way is told to stop by stopBridge; it is waited for, and forgotten here: pressing Start right after
        // Stop found "a start under way" and did nothing)
        val under = startJob
        startJob = null
        val job = CoroutineScope(Dispatchers.IO).launch { runCatching { BridgeRuntime.stopBridge() }; runCatching { under?.join() } }
        stopping = job
        // The service itself stays until the app's screen is closed: the phone was kept awake all that time after Stop
        releaseLocks()
        liveJob?.cancel()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        ServerState.updateStatus(ServerStatus.Stopped)
    }

    // ── Notification helpers ──────────────────────────────────────────────────

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).let {
            PendingIntent.getActivity(this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setContentTitle("CNCVerse Bridge")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(launchIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        // not after Stop: a late update put the notification back
        if (ServerState.status.value is ServerStatus.Stopped) return
        val notif = buildNotification(text)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, notif)
    }

    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces().asSequence().toList()
            val preferred = interfaces.filter { iface ->
                iface.isUp && !iface.isLoopback && !iface.isPointToPoint &&
                (iface.name.contains("wlan", ignoreCase = true) ||
                 iface.name.contains("eth", ignoreCase = true) ||
                 iface.name.contains("en", ignoreCase = true))
            }
            val candidates = if (preferred.isNotEmpty()) preferred else interfaces.filter { iface ->
                iface.isUp && !iface.isLoopback && !iface.isPointToPoint &&
                !iface.name.contains("p2p", ignoreCase = true) &&
                !iface.name.contains("dummy", ignoreCase = true) &&
                !iface.name.contains("tun", ignoreCase = true) &&
                !iface.name.contains("rmnet", ignoreCase = true)
            }
            candidates
                .flatMap { it.inetAddresses.asSequence() }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
                .map { it.hostAddress }
                .sorted()
                .firstOrNull()
        } catch (e: Exception) {
            null
        }
    }
}
