package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.ServerState
import com.cncverse.stremiobridge.state.writeTextAtomic
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Links whose bytes come from an extension's own video interceptor rather than from the site at the link's address.
 *
 * CloudStream's player asks the extension for a `getVideoInterceptor(link)` for every link and lets that interceptor
 * answer the request itself. Most extensions use it only to add headers, but some serve the whole video: M4uHD's
 * "Abyss" server hands out a virtual address (`https://host/mp4/<media>/<quality>/<size>`) that answers 403 to anyone
 * who asks the site directly, and its interceptor joins the numbered pieces into one MP4 as the player reads it.
 * The plugin loader notices that kind of interceptor while turning a link into a stream and stores it here under the
 * link's address. The media server's HTTP clients pass any request for that address through the interceptor, so the
 * joining happens in this bridge exactly as it would in CloudStream's player.
 *
 * Found links are saved and offered again after a restart, when nothing was searched yet. So the addresses are kept on
 * disk with the name of their extension, which is asked for the interceptor again when the link is played.
 */
object PluginVideoRelay : okhttp3.Interceptor {
    private const val MAX = 2_000
    private val lock = Any()
    /** address -> name of the extension, oldest first */
    private val owners = LinkedHashMap<String, String>()
    private val handlers = HashMap<String, okhttp3.Interceptor>()
    private var file: File? = null
    private val writer by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "video-handlers").apply { isDaemon = true } }
    }

    /** Asks the extension called [String] (first) for the interceptor of an address (second). Replaced in tests. */
    @Volatile internal var ask: (String, String) -> okhttp3.Interceptor? = { owner, url ->
        StremioServer.loadedApis.filter { it.name == owner }.firstNotNullOfOrNull { api -> runCatching { api.videoInterceptor(url) }.getOrNull() }
    }

    fun init(dir: File) = synchronized(lock) {
        val f = File(dir, "video_handlers.json"); file = f
        owners.clear(); handlers.clear()
        runCatching { if (f.exists()) owners.putAll(Json.decodeFromString<Map<String, String>>(f.readText())) }
            .onFailure { ServerState.warn("video_handlers.json could not be read: ${it.message}") }
        Unit
    }

    /** Keeps [interceptor] of the extension [owner] for requests to [url]. */
    fun register(url: String, owner: String, interceptor: okhttp3.Interceptor) {
        val key = keyOf(url)
        synchronized(lock) {
            val known = owners.remove(key) == owner
            owners[key] = owner; handlers[key] = interceptor
            while (owners.size > MAX) { val old = owners.keys.first(); owners.remove(old); handlers.remove(old) }
            if (known) return
        }
        runCatching { writer.execute { save() } }
    }

    private fun save() {
        val (f, text) = synchronized(lock) { (file ?: return) to Json.encodeToString<Map<String, String>>(owners.toMap()) }
        runCatching { f.writeTextAtomic(text) }
    }

    /** The form OkHttp gives the address, so a request for it is recognised. */
    private fun keyOf(url: String): String = runCatching { okhttp3.Request.Builder().url(url).build().url.toString() }.getOrDefault(url)

    fun has(url: String?): Boolean = url != null && synchronized(lock) { owners.isNotEmpty() && keyOf(url) in owners }

    private fun handlerOf(key: String): okhttp3.Interceptor? {
        val owner = synchronized(lock) { handlers[key]?.let { return it }; owners[key] } ?: return null
        val made = ask(owner, key) ?: throw java.io.IOException("$owner is not loaded, and only it can open this link")
        synchronized(lock) { if (key in owners) handlers[key] = made }
        return made
    }

    override fun intercept(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
        val handler = handlerOf(chain.request().url.toString()) ?: return chain.proceed(chain.request())
        return try {
            handler.intercept(chain)
        } catch (e: java.io.IOException) {
            throw e
        } catch (e: Exception) {
            // OkHttp only expects IOExceptions here: anything else would take the download thread down
            throw java.io.IOException("video interceptor: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }
}
