package com.cncverse.stremiobridge.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether somebody uses the bridge right now. It runs day and night, and is really used an hour or two of that: what costs battery
 * (full Wi-Fi power, frequent checks) is only switched on while a player asks for something or a video is loading. The first
 * request switches it on at once; [QUIET_MS] after the last one it goes off again. No timer runs while nobody is there.
 */
object PowerUse {
    private const val QUIET_MS = 3 * 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val busy = AtomicBoolean(false)

    /** When a player or a browser last asked for something (0: not since the start). */
    @Volatile var lastUse = 0L
        private set

    /** Told when the use begins (true) and ends (false); set by the Android service. */
    @Volatile var onChange: ((Boolean) -> Unit)? = null

    val inUse: Boolean get() = busy.get()

    /** The bridge's own checks (is the web server there, does the tunnel lead here) are not use. */
    fun counts(path: String): Boolean = path != "/health-ping" && path != "/manifest.json" && path != "/favicon.ico"

    fun touch() {
        lastUse = System.currentTimeMillis()
        if (!busy.compareAndSet(false, true)) return
        tell(true)
        scope.launch {
            while (true) {
                val left = lastUse + QUIET_MS - System.currentTimeMillis()
                if (left <= 0 && !working()) break
                delay(left.coerceIn(20_000L, QUIET_MS))
            }
            busy.set(false)
            // (a request of this very moment saw "in use" and left it at that)
            if (System.currentTimeMillis() - lastUse < QUIET_MS) touch() else tell(false)
        }
    }

    /** A video still loading ahead (the player is paused), or one passing through. */
    private fun working(): Boolean = MediaServer.isLoading() || Relay.stats().second > 0

    private fun tell(on: Boolean) { runCatching { onChange?.invoke(on) } }
}
