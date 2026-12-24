package com.lagradost.cloudstream3

import android.app.Activity
import android.util.DisplayMetrics
import android.content.res.Resources

object CommonActivity {
    var activity: Activity? = null
        private set

    fun setActivityInstance(newActivity: Activity?) {
        activity = newActivity
    }

    val displayMetrics: DisplayMetrics = Resources.getSystem().displayMetrics

    /** The older form some extensions call. */
    fun showToast(act: Activity?, message: String?, duration: Int? = null) = showToast(message, duration)

    fun showToast(message: String?, duration: Int? = null) {
        // the screen of this moment: it can be gone when the message is shown, and an app without one crashed here
        val act = activity ?: return
        if (message.isNullOrBlank()) return
        act.runOnUiThread {
            runCatching { android.widget.Toast.makeText(act, message, duration ?: android.widget.Toast.LENGTH_SHORT).show() }
        }
    }
}
