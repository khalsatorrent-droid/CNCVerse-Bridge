package com.lagradost.cloudstream3.network

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout

/**
 * The page of a Cloudflare check with a pointer for a TV remote: the arrows move it, OK clicks where it stands.
 * A remote cannot reach the "Verify you are human" box any other way, it is inside a frame the page keeps closed.
 *
 * The pointer waits on the box when the page tells where it is. It never clicks by itself: the press is the user's.
 * With a touch screen it stays hidden until an arrow key is used.
 */
@SuppressLint("ViewConstructor")
internal class RemotePointer(ctx: Context, private val web: WebView) : FrameLayout(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val size = (26 * density).toInt()
    private var px = -1f
    private var py = -1f
    private var moved = false
    private var pressing = false

    private val dot = object : View(ctx) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 255, 255, 255) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(230, 81, 0)
            style = Paint.Style.STROKE
            strokeWidth = 3 * density
        }

        override fun onDraw(canvas: Canvas) {
            val c = width / 2f
            canvas.drawCircle(c, c, c * 0.3f, fill)
            canvas.drawCircle(c, c, c * 0.8f, ring)
        }
    }

    private val aim = object : Runnable {
        override fun run() {
            if (moved || !isAttachedToWindow) return
            runCatching { web.evaluateJavascript(FIND_BOX) { runCatching { aimAt(it) } } }
            postDelayed(this, 700)
        }
    }

    init {
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(dot, LayoutParams(size, size))
        dot.visibility = if (usesRemote(ctx)) VISIBLE else GONE
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(aim)
        // a page without the focus takes the first press only as "now I have it" and does not click
        postDelayed({ web.requestFocus() }, 200)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(aim)
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (width <= 0 || height <= 0) return
        if (px < 0f) { px = width * 0.3f; py = height * 0.45f }
        place(px, py)
    }

    private fun place(x: Float, y: Float) {
        px = x.coerceIn(0f, width.toFloat())
        py = y.coerceIn(0f, height.toFloat())
        dot.translationX = px - size / 2f
        dot.translationY = py - size / 2f
    }

    private fun aimAt(answer: String?) {
        if (moved) return
        val at = answer?.trim('"')?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 2 } ?: return
        @Suppress("DEPRECATION") val scale = web.scale.takeIf { it > 0f } ?: density
        val x = at[0] * scale
        val y = at[1] * scale
        if (x in 0f..width.toFloat() && y in 0f..height.toFloat()) place(x, y)
    }

    /** True when the key was for the pointer. Set as the window's key listener, so it works wherever the focus is. */
    fun onKey(event: KeyEvent): Boolean {
        val step = (if (event.repeatCount > 4) 42 else 14) * density
        val (dx, dy) = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -step to 0f
            KeyEvent.KEYCODE_DPAD_RIGHT -> step to 0f
            KeyEvent.KEYCODE_DPAD_UP -> 0f to -step
            KeyEvent.KEYCODE_DPAD_DOWN -> 0f to step
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                if (dot.visibility != VISIBLE) return false
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) press()
                return true
            }
            else -> return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return true
        if (dot.visibility != VISIBLE) { dot.visibility = VISIBLE; return true }
        moved = true
        // at the edge the page moves instead, for a check that is longer than the screen
        val before = py
        place(px + dx, py + dy)
        if (dy != 0f && py == before && web.canScrollVertically(if (dy > 0) 1 else -1)) web.scrollBy(0, dy.toInt())
        return true
    }

    /** The user pressed OK: a tap on the page where the pointer stands. */
    private fun press() {
        if (pressing) return
        pressing = true
        if (!web.hasFocus()) web.requestFocus()
        val x = px
        val y = py
        val start = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, start, x, y)
        postDelayed({ touch(MotionEvent.ACTION_UP, start, x, y); pressing = false }, 80)
    }

    private fun touch(action: Int, start: Long, x: Float, y: Float) {
        val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
        e.source = InputDevice.SOURCE_TOUCHSCREEN
        runCatching { web.dispatchTouchEvent(e) }
        e.recycle()
    }

    companion object {
        /** A TV, or a box that has no touch screen (many do not call themselves a TV). */
        fun usesRemote(ctx: Context): Boolean = runCatching {
            val ui = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            val pm = ctx.packageManager
            ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) || !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        }.getOrDefault(false)

        /** Where the check box is, in page units: "x,y", or nothing while the page shows none. */
        private const val FIND_BOX = """(function(){try{
            var l=[].slice.call(document.querySelectorAll('iframe[src*="challenges.cloudflare.com"],.cf-turnstile'));
            [].forEach.call(document.querySelectorAll('input[name="cf-turnstile-response"]'),function(i){l.push(i.parentElement);});
            for(var n=0;n<l.length;n++){var r=l[n].getBoundingClientRect();if(r.width>=100&&r.height>=40&&r.height<=200)return (r.left+22)+','+(r.top+r.height/2);}
            return '';}catch(e){return '';}})()"""
    }
}
