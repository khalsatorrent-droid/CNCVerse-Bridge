package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.writeTextAtomic
import com.cncverse.stremiobridge.model.StremioStream
import com.cncverse.stremiobridge.model.StreamInfo
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Other Stremio add-ons whose streams are merged into this bridge's results.
 * Meant for a pencarimovie-style Telegram server: it already serves its files with
 * range support, so its stream URLs are passed through untouched (no media-server proxying).
 */
@Serializable
data class UpstreamAddon(
    val name: String,
    /** Base URL, with or without a trailing /manifest.json. */
    val url: String,
    val enabled: Boolean = true,
)

object UpstreamAddons {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }
    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
    private val list = CopyOnWriteArrayList<UpstreamAddon>()
    @Volatile private var file: File? = null

    fun init(cacheDir: String) {
        file = File(cacheDir, "upstream_addons.json")
        list.clear()
        runCatching {
            val f = file ?: return
            if (f.exists()) list.addAll(json.decodeFromString<List<UpstreamAddon>>(f.readText()))
        }.onFailure { ServerState.warn("[Upstream] could not read saved add-ons: ${it.message}") }
    }

    fun all(): List<UpstreamAddon> = list.toList()
    fun active(): List<UpstreamAddon> = list.filter { it.enabled }

    private fun save() {
        runCatching { file?.writeTextAtomic(json.encodeToString(list.toList())) }
    }

    fun base(url: String): String =
        url.trim().substringBefore('#').let { if ("/manifest.json" in it) it.substringBeforeLast("/manifest.json") else it }.trimEnd('/')
            .replaceFirst(Regex("^stremio://", RegexOption.IGNORE_CASE), "https://")
            .let { if (it.isEmpty() || "://" in it) it else "https://$it" }

    fun add(name: String, url: String) {
        val b = base(url)
        if (b.isBlank()) return
        list.removeAll { base(it.url).equals(b, true) }
        list.add(UpstreamAddon(name.trim().ifBlank { runCatching { java.net.URI(b).host }.getOrNull() ?: "Upstream" }, b))
        save()
    }

    fun remove(url: String) {
        list.removeAll { base(it.url).equals(base(url), true) }
        save()
    }

    fun setEnabled(url: String, on: Boolean) {
        val i = list.indexOfFirst { base(it.url).equals(base(url), true) }
        if (i >= 0) { list[i] = list[i].copy(enabled = on); save() }
    }

    /** Fetches the manifest to check the URL is a working add-on; returns its name or an error text. */
    suspend fun test(url: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = okhttp3.Request.Builder().url(base(url) + "/manifest.json").build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) error("HTTP ${r.code}")
                val o = json.parseToJsonElement(r.body?.string().orEmpty())
                (o as? kotlinx.serialization.json.JsonObject)?.get("name")
                    ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: "Add-on"
            }
        }
    }

    private fun decode(o: kotlinx.serialization.json.JsonObject): StremioStream? {
        fun of(x: kotlinx.serialization.json.JsonObject) = runCatching { json.decodeFromJsonElement(StremioStream.serializer(), x) }.getOrNull()
        of(o)?.let { return it }
        // without the part that cannot be read: the hints first (keeping the headers a player needs), then the subtitles
        val plainHints = (o["behaviorHints"] as? kotlinx.serialization.json.JsonObject)?.let { h ->
            kotlinx.serialization.json.JsonObject(h.filterKeys { it in setOf("notWebReady", "proxyHeaders", "bingeGroup", "filename") })
        }
        val a = if (plainHints != null) kotlinx.serialization.json.JsonObject(o + ("behaviorHints" to plainHints)) else kotlinx.serialization.json.JsonObject(o - "behaviorHints")
        return of(a) ?: of(kotlinx.serialization.json.JsonObject(a - "subtitles")) ?: of(kotlinx.serialization.json.JsonObject(o - "subtitles" - "behaviorHints"))
    }

    suspend fun fetch(addon: UpstreamAddon, type: String, id: String): List<StremioStream> = withContext(Dispatchers.IO) {
        val enc = id.replace(":", "%3A")
        val req = okhttp3.Request.Builder().url("${base(addon.url)}/stream/$type/$enc.json").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                if (r.code != 404) ServerState.warn("[Upstream] ${addon.name}: HTTP ${r.code}")
                return@use emptyList()
            }
            val body = r.body?.string().orEmpty()
            // One stream at a time: a single field in an unusual form ("videoSize": "1.4 GB", a subtitle without an id) used to
            // cost the add-on's whole answer
            val streams = ((json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject)?.get("streams") as? kotlinx.serialization.json.JsonArray).orEmpty()
                .mapNotNull { decode(it as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null) }
            streams.filter { it.url != null || it.infoHash != null || it.externalUrl != null || it.ytId != null }.map { s ->
                val label = s.name ?: addon.name
                s.copy(
                    name = if (s.name.isNullOrBlank()) addon.name else s.name,
                    info = StreamInfo(
                        addonName = addon.name,
                        linkName = listOfNotNull(s.name, s.title, s.description).joinToString(" ").ifBlank { label },
                        linkType = "UPSTREAM",
                        providerName = addon.name,
                    ),
                )
            }
        }
    }
}
