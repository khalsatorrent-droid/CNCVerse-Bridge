package com.cncverse.stremiobridge.android

import android.os.Handler
import android.os.Looper
import com.cncverse.stremiobridge.state.ServerState

/** Writes the main thread's stack to the log when the screen stops answering, so a freeze can be traced to its cause. */
object UiWatchdog {
    @Volatile private var started = false
    @Volatile private var lastPong = System.currentTimeMillis()

    fun start() {
        if (started) return
        started = true
        val main = Handler(Looper.getMainLooper())
        Thread({
            var reportedAt = 0L
            while (true) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                main.post { lastPong = System.currentTimeMillis() }
                val stuck = System.currentTimeMillis() - lastPong
                if (stuck > 4000 && System.currentTimeMillis() - reportedAt > 10_000) {
                    reportedAt = System.currentTimeMillis()
                    val st = Looper.getMainLooper().thread.stackTrace
                    ServerState.warn("Screen not answering for ${stuck / 1000}s - the main thread is busy in:\n" +
                        st.take(30).joinToString("\n") { "    at $it" })
                }
            }
        }, "ui-watchdog").apply { isDaemon = true }.start()
    }
}
