package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.repo.getExtensionSetting
import com.cncverse.stremiobridge.repo.setExtensionSetting

/**
 * The name of the type the extensions' catalogues and search results are listed under in the player ("Other" by default).
 * Inside the bridge it stays "other"; only what the player sees is renamed, and whatever it sends back is renamed back.
 * "other" keeps working too, so titles saved in the library under the old name still open.
 */
object CatalogTypeName {
    private const val KEY = "KEY_CATALOG_TYPE_NAME"
    const val DEFAULT = "other"
    /** Types the bridge already uses for something else: a catalogue cannot be renamed to them. */
    private val TAKEN = setOf("movie", "series", "tv", "channel", "music", "anime")

    /** Letters, digits, spaces, "-" and "_", at most 24 characters; null if it cannot be used. */
    fun clean(raw: String?): String? {
        val s = raw.orEmpty().trim().replace(Regex("\\s+"), " ")
        if (s.isEmpty() || s.length > 24) return null
        if (!s.all { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }) return null
        if (s.lowercase() in TAKEN) return null
        return s
    }

    @Volatile private var cached: String? = null

    val name: String
        get() = cached ?: (clean(getExtensionSetting(KEY)) ?: DEFAULT).also { cached = it }

    /** Read again from the settings (after a backup import). */
    fun reload() { cached = null }

    /** Saves a new name (blank = back to "other"); false if it cannot be used. */
    fun set(raw: String): Boolean {
        if (raw.isBlank()) { setExtensionSetting(KEY, ""); cached = DEFAULT; return true }
        val c = clean(raw) ?: return false
        setExtensionSetting(KEY, c); cached = c
        return true
    }

    /** What the player is shown for a type. */
    fun outward(type: String): String = if (type == DEFAULT) name else type

    /** What the bridge works with for a type the player sent. */
    fun inward(type: String): String = if (name != DEFAULT && type.equals(name, ignoreCase = true)) DEFAULT else type
}
