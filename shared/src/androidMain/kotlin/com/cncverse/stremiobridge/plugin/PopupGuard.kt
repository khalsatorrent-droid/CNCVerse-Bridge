package com.cncverse.stremiobridge.plugin

import android.app.Activity
import android.app.Dialog
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import com.cncverse.stremiobridge.server.StremioServer
import com.cncverse.stremiobridge.state.ServerState
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Closes the popups extensions open on their own (donation / Telegram / "premium plugins" ads shown when they load).
 * Every few hundred ms the app's windows are checked: a dialog that is not this app's own (Compose dialogs, the
 * Cloudflare check) and was not opened from an extension's settings button is dismissed. A page an extension needs to get past
 * its site's own check stays (see [PopupKind]). Setting: Settings > Streams > "Block extension popups" (on by default).
 */
object PopupGuard {
    private const val SCAN_MS = 400L
    /** While extensions are being loaded, and a while after: that is when the adverts come, and they should hardly be seen. */
    private const val QUICK_SCAN_MS = 80L
    private const val QUICK_FOR_MS = 20_000L
    @Volatile private var quickUntil = 0L
    private val allowed: MutableSet<Dialog> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    @Volatile private var userUiAt = 0L
    private var activity: WeakReference<Activity>? = null
    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    /** A dialog of this app itself (e.g. the Cloudflare check): never closed. */
    fun allow(d: Dialog) { allowed.add(d) }

    /** The user opened an extension's settings: the dialogs it shows now (and while they are open) are kept. */
    fun userOpenedPluginUi() { userUiAt = System.currentTimeMillis() }

    fun start(act: Activity) {
        activity = WeakReference(act)
        if (running) return
        running = true
        quickUntil = System.currentTimeMillis() + QUICK_FOR_MS
        handler.post(tick)
    }

    fun stop(act: Activity) {
        if (activity?.get() === act) { running = false; handler.removeCallbacks(tick) }
    }

    /**
     * An extension's settings screen that hit a missing method (built for a newer Compose than the one in the bridge) is left
     * half drawn on top of the app, taking every touch, so the whole screen seems frozen. Called when such an error happens
     * within 20 s of the user opening settings: closes whatever the extension put on screen. Returns true if it did.
     */
    fun abortBrokenPluginUi(): Boolean {
        if (System.currentTimeMillis() - userUiAt > 20_000L) return false
        val act = activity?.get() ?: return false
        var closed = false
        runCatching {
            val own = act.window?.decorView
            for (v in rootViews()) {
                if (v === own || !v.isAttachedToWindow) continue
                val d = windowOf(v)?.callback as? Dialog ?: continue
                runCatching { d.dismiss(); closed = true }
            }
        }
        runCatching {
            (act as? androidx.fragment.app.FragmentActivity)?.supportFragmentManager?.fragments?.forEach { f ->
                if (f is androidx.fragment.app.DialogFragment) { f.dismissAllowingStateLoss(); closed = true }
            }
        }
        if (closed) android.widget.Toast.makeText(act, "This extension's settings need a newer app version and can't be opened here", android.widget.Toast.LENGTH_LONG).show()
        return closed
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { scan() }
            val now = System.currentTimeMillis()
            if (!GlobalPluginManager.isPluginsLoaded.value) quickUntil = now + QUICK_FOR_MS
            handler.postDelayed(this, if (now < quickUntil) QUICK_SCAN_MS else SCAN_MS)
        }
    }

    private fun blockingOn(): Boolean = runCatching { StremioServer.streamPrefs.blockExtensionPopups }.getOrDefault(true)

    private fun scan() {
        val act = activity?.get() ?: return
        if (!blockingOn()) return
        val dialogs = foreignDialogs(act)
        if (dialogs.isEmpty()) return
        // dialogs opened right after the user tapped an extension's settings belong to those settings
        val now = System.currentTimeMillis()
        if (now - userUiAt < 5_000L) { dialogs.forEach { allowed.add(it) }; return }
        // while settings the user opened are still on screen, what they open (pickers...) is kept too
        if (synchronized(allowed) { allowed.any { runCatching { it.isShowing }.getOrDefault(false) && it.ownerActivity.let { o -> o == null || o === act } } } &&
            now - userUiAt < 30 * 60_000L) {
            dialogs.forEach { allowed.add(it) }; return
        }
        for (d in dialogs) {
            // its views may still be on their way when the window opens: a second look before it is closed
            if (isNeeded(d)) { allowed.add(d); continue }
            if (seenOnce.add(d)) { quickUntil = maxOf(quickUntil, now + 1_000L); continue }
            runCatching { d.dismiss() }
                .onSuccess { ServerState.info("Closed a popup an extension opened (${d.javaClass.name})") }
        }
    }

    private val seenOnce: MutableSet<Dialog> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private fun isNeeded(d: Dialog): Boolean = runCatching {
        val views = ArrayList<String>()
        fun walk(v: View?, depth: Int) {
            if (v == null || depth > 30 || views.size > 400) return
            // a class and the ones it is made from: an extension's own WebView has a name of its own
            var c: Class<*>? = v.javaClass
            while (c != null && c != View::class.java) { views.add(c.name); c = c.superclass }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(d.window?.decorView, 0)
        val names = ArrayList<String>()
        names.add(d.javaClass.name)
        // a dialog shown by a fragment is a plain Dialog: the fragment's name tells what it is
        (activity?.get() as? androidx.fragment.app.FragmentActivity)?.supportFragmentManager?.fragments?.forEach { f ->
            if (f is androidx.fragment.app.DialogFragment && f.dialog === d) names.add(f.javaClass.name)
        }
        PopupKind.isNeeded(names, views)
    }.getOrDefault(false)

    private fun foreignDialogs(act: Activity): List<Dialog> {
        val own = act.window?.decorView
        return rootViews().mapNotNull { v ->
            if (v === own || !v.isAttachedToWindow) return@mapNotNull null
            val d = windowOf(v)?.callback as? Dialog ?: return@mapNotNull null
            if (d.javaClass.name.startsWith("androidx.compose.")) return@mapNotNull null
            if (d in allowed) return@mapNotNull null
            if (!d.isShowing) return@mapNotNull null
            d
        }.distinct()
    }

    @Suppress("UNCHECKED_CAST")
    private fun rootViews(): List<View> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching { android.view.inspector.WindowInspector.getGlobalWindowViews() }.getOrDefault(emptyList())
        }
        return runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val f = cls.getDeclaredField("mViews").apply { isAccessible = true }
            (f.get(inst) as List<View>).toList()
        }.getOrDefault(emptyList())
    }

    private fun windowOf(v: View): Window? {
        var c: Class<*>? = v.javaClass
        while (c != null && c != View::class.java) {
            val w = runCatching { c.getDeclaredField("mWindow").apply { isAccessible = true }.get(v) as? Window }.getOrNull()
            if (w != null) return w
            c = c.superclass
        }
        return null
    }
}
