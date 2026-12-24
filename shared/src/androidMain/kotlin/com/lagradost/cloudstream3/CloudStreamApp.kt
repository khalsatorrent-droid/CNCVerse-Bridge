package com.lagradost.cloudstream3

import android.content.Context
import com.cncverse.stremiobridge.repo.AndroidContextHolder
import com.cncverse.stremiobridge.repo.loadExtensionSettings
import com.cncverse.stremiobridge.repo.saveExtensionSettings
import com.lagradost.cloudstream3.utils.AppUtils.toJson

class CloudStreamApp {
    companion object {
        @PublishedApi
        @Volatile internal var inMemorySettings: MutableMap<String, String>? = null

        @PublishedApi
        internal fun getSettings(): MutableMap<String, String> {
            inMemorySettings?.let { return it }
            // Several extensions load at the same time and all read the settings: only one copy may ever exist,
            // otherwise a save from one copy wipes what the other wrote (settings "not saving")
            synchronized(this) {
                return inMemorySettings ?: java.util.concurrent.ConcurrentHashMap<String, String>().also { map ->
                    map.putAll(loadExtensionSettings())
                    inMemorySettings = map
                }
            }
        }

        inline fun <reified T> getKey(path: String): T? {
            val strValue = getSettings()[path] ?: return null
            return when (T::class) {
                String::class -> unquote(strValue) as T
                Int::class -> strValue.toIntOrNull() as? T
                Boolean::class -> strValue.toBooleanStrictOrNull() as? T
                Float::class -> strValue.toFloatOrNull() as? T
                Long::class -> strValue.toLongOrNull() as? T
                Double::class -> strValue.toDoubleOrNull() as? T
                else -> null
            }
        }
        
        /**
         * Extensions read their settings with the real Cloudstream `getKey`, which JSON-decodes the stored text. The real
         * `setKey` stores JSON, so a text that is itself a JSON list or object (NetNaija's switched-off sources) is stored
         * as a quoted JSON string, and other objects (sets, lists, data classes) as JSON. Before, they were stored as
         * `toString()` and could never be read back: the switches always went back to their old values.
         */
        @PublishedApi
        internal fun encodeValue(value: Any): String = when (value) {
            is String -> {
                val t = value.trim()
                if ((t.startsWith("[") || t.startsWith("{")) &&
                    runCatching { kotlinx.serialization.json.Json.parseToJsonElement(t) }.isSuccess
                ) kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.serializer<String>(), value) else value
            }
            is Number, is Boolean -> value.toString()
            else -> runCatching { value.toJson() }.getOrElse { value.toString() }
        }

        @PublishedApi
        internal fun unquote(v: String): String {
            if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                runCatching { kotlinx.serialization.json.Json.decodeFromString(kotlinx.serialization.serializer<String>(), v) }
                    .getOrNull()?.let { return it }
            }
            return v
        }

        /**
         * Saves one setting. Only that one entry is written. Before, every save wiped the whole settings store and wrote back
         * the copy held in memory - which only knows text values read at start-up. Anything an extension had saved through
         * Android's own preferences (its switches, numbers, a login written with putString) was erased by the next save of any
         * other setting, and every save rewrote hundreds of entries while requests waited.
         */
        fun setKey(path: String, value: Any?) {
            synchronized(this) {
                val settings = getSettings()
                val encoded = value?.let { encodeValue(it) }
                if (encoded == null) {
                    if (settings.remove(path) == null) return
                } else {
                    if (settings.put(path, encoded) == encoded) return
                }
                runCatching {
                    val editor = AndroidContextHolder.appContext
                        .getSharedPreferences("cnc_ext_settings", Context.MODE_PRIVATE).edit()
                    if (encoded == null) editor.remove(path) else editor.putString(path, encoded)
                    editor.apply()
                }.onFailure {
                    // no app context yet (very early start): the old full write, which reports its own errors
                    runCatching { saveExtensionSettings(HashMap(settings)) }
                }
            }
        }

        // The rest of what CloudStream offers extensions for their saved values. removeKey(path) alone is called by about a
        // hundred extensions (their Febbox login); it was missing, so signing out ended in an error.
        fun <T> setKey(folder: String, path: String, value: T) = setKey("$folder/$path", value as Any?)

        fun removeKey(path: String) = setKey(path, null)

        fun removeKey(folder: String, path: String) = removeKey("$folder/$path")

        fun getKeys(folder: String): List<String>? {
            val prefix = folder.trimEnd('/') + "/"
            return getSettings().keys.filter { it.startsWith(prefix) }
        }

        fun removeKeys(folder: String): Int? = getKeys(folder)?.onEach { removeKey(it) }?.size

        fun <T : Any> setKeyClass(path: String, value: T) = setKey(path, value as Any?)

        fun <T : Any> getKeyClass(path: String, valueType: Class<T>): T? =
            with(com.lagradost.cloudstream3.utils.DataStore) { getContext()?.getKey(path, valueType) }

        fun getContext(): Context? {
            return AndroidContextHolder.appContext
        }
    }
}
