package com.cncverse.stremiobridge.repo

import android.content.Context

/**
 * Holds the Android application context so platform-specific code in
 * the shared module can access SharedPreferences without depending on
 * the androidApp module's StremioApp class.
 *
 * Must be initialized before any repo operations (called from StremioApp.onCreate).
 */
object AndroidContextHolder {
    lateinit var appContext: Context

    /**
     * The application context, or null if it has not been set yet.
     *
     * `::appContext.isInitialized` can only be queried from inside this object's scope, so
     * callers that need to tolerate an uninitialized holder — rather than throwing
     * UninitializedPropertyAccessException — go through this instead.
     */
    val appContextOrNull: Context?
        get() = if (::appContext.isInitialized) appContext else null
}
