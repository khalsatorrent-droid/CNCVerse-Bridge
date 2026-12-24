package com.cncverse.stremiobridge.settings

import com.cncverse.stremiobridge.state.writeTextAtomic
import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.repo.loadExtensionSettings
import com.cncverse.stremiobridge.repo.loadRepoUrls
import com.cncverse.stremiobridge.repo.saveRepoUrls
import com.cncverse.stremiobridge.repo.setExtensionSetting
import com.cncverse.stremiobridge.server.BridgeRuntime
import com.cncverse.stremiobridge.server.StremioServer
import com.cncverse.stremiobridge.state.RepoState
import com.cncverse.stremiobridge.state.ServerState
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

/**
 * One JSON file with everything a user configured, so a reinstall or a second device starts
 * exactly the same: stream filters and sorting, quality and anime options, catalogs, formatter
 * templates, stream-cache and media-server settings, enabled / disabled extensions, repositories,
 * extension settings (logins, tunnel) and the list of installed extensions.
 */
@Serializable
data class BackupFile(
    val app: String = "CNCVerse Bridge",
    val format: Int = 1,
    val createdAt: Long = 0L,
    val appVersion: String? = null,
    /** Config files of the app folder by name (their JSON text). */
    val files: Map<String, String> = emptyMap(),
    val catalogsHidden: Boolean = false,
    val repos: List<String> = emptyList(),
    val extensionSettings: Map<String, String> = emptyMap(),
    /** Extensions (internal names) that were installed. */
    val installedPlugins: List<String> = emptyList(),
    val includesSecrets: Boolean = true,
    /** "Start when the phone starts" (Android); null in a backup from before it was saved. */
    val startOnBoot: Boolean? = null,
)

/** What the bridge takes from a CloudStream app backup: its repositories and its extension settings. */
data class CloudStreamBackup(val repos: List<String>, val settings: Map<String, String>)

/**
 * Reads a backup file made by the CloudStream app (`{"datastore": {"_String": {...}, "_Bool": ...}, "settings": {...}}`).
 * Returns null when [text] is not one. Only the repository list (`REPOSITORIES_KEY`) and the extension settings are used;
 * CloudStream's own screens, watch history, accounts and downloads are left out. Extension settings are the datastore
 * entries named in capital letters (`ANIMEPAHE_CF_COOKIES`), the way extensions save them with `setKey`.
 */
internal fun parseCloudStreamBackup(text: String): CloudStreamBackup? {
    val root = runCatching { Json.parseToJsonElement(text.trim()) }.getOrNull() as? JsonObject ?: return null
    if ("app" in root) return null
    val datastore = root["datastore"] as? JsonObject ?: return null
    if (root["settings"] !is JsonObject) return null
    val keyShape = Regex("[A-Z][A-Z0-9_]{3,}")
    val skip = listOf("REPOSITORIES_KEY", "PLUGINS_KEY", "ACCOUNT", "CACHED_LIST", "DOWNLOAD", "RESUME_")
    val settings = LinkedHashMap<String, String>()
    var repos = emptyList<String>()
    for (type in listOf("_String", "_Bool", "_Int", "_Long", "_Float")) {
        val entries = datastore[type] as? JsonObject ?: continue
        for ((key, value) in entries) {
            val text1 = (value as? JsonPrimitive)?.contentOrNull ?: continue
            if (key == "REPOSITORIES_KEY") {
                repos = runCatching {
                    (Json.parseToJsonElement(text1) as JsonArray).mapNotNull { r ->
                        ((r as? JsonObject)?.get("url") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    }
                }.getOrDefault(emptyList())
                continue
            }
            if (!keyShape.matches(key) || skip.any { key.contains(it) }) continue
            settings[key] = text1
        }
    }
    return CloudStreamBackup(repos.distinct(), settings)
}

data class ImportOutcome(val ok: Boolean, val message: String, val pluginsToInstall: List<String> = emptyList())

object SettingsBackup {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    /** The config files that are part of a backup (nothing else is ever read or written by an import). */
    private val CONFIG_FILES = listOf(
        "stream_prefs.json",
        "disabled_plugins.json",
        "enabled_sources.json",
        "stream_formatter.json",
        "stream_cache_config.json",
        "media_server.json", "upstream_addons.json",
        // added later: the website login, profiles, the Simkl login and the Cloudflare site settings
        "web_prefs.json", "profiles.json", "simkl.json", "cf_sites.json", "configure_prefs.json",
    )

    /** Files that hold logins: left out of a backup made without logins. */
    // (upstream_addons.json: the address of a merged add-on often is its login - a debrid key or a personal config in the link)
    private val SECRET_FILES = setOf("web_prefs.json", "simkl.json", "configure_prefs.json", "upstream_addons.json")

    /** Files an import resets to their defaults when the backup has none (the first set; the later ones are never deleted). */
    private val RESET_FILES = CONFIG_FILES.take(7)

    /** Extension-store entries that are only downloaded copies (rebuilt by themselves), not settings. */
    private val CACHE_KEYS = setOf("repo_cache_json", "available_plugins_cache_json")

    private const val CATALOGS_MARKER = "catalogs_disabled_globally"

    /** Setting names that hold logins, tokens or cookies. */
    private val SECRET_KEY = Regex("token|passw|pwd|secret|cookie|licen[sc]e|auth|session|bearer|api_?key|login|credential|debrid|user_?name|e_?mail|(^|_)pin(_|$)", RegexOption.IGNORE_CASE)

    /**
     * This device's own address: two bridges with one fixed-link id take the link away from each other, and the tunnel's host name
     * belongs to the token that is left out.
     */
    private val DEVICE_KEYS = setOf("KEY_STABLE_LINK_ID", "KEY_CF_TUNNEL_HOSTNAME")

    internal fun isSecret(key: String, value: String): Boolean =
        key in DEVICE_KEYS || SECRET_KEY.containsMatchIn(key) || value.trim().trim('"').startsWith("eyJ") // a signed token, whatever it is called

    private fun dir(): File? = BridgeRuntime.cacheDir.takeIf { it.isNotBlank() }?.let { File(it) }

    fun suggestedFileName(): String {
        val t = java.text.SimpleDateFormat("yyyy-MM-dd_HHmm", java.util.Locale.ROOT).format(java.util.Date())
        return "cncverse-bridge-backup-$t.json"
    }

    /** Builds the backup text. With [includeSecrets] false, tokens / logins / cookies are left out. */
    fun export(includeSecrets: Boolean, appVersion: String? = null): String {
        val d = dir()
        val files = LinkedHashMap<String, String>()
        if (d != null) {
            for (name in CONFIG_FILES) {
                if (!includeSecrets && name in SECRET_FILES) continue
                val f = File(d, name)
                if (f.isFile) runCatching { files[name] = f.readText() }
            }
        }
        val settings = runCatching { loadExtensionSettings() }.getOrDefault(emptyMap())
            .filter { (k, v) -> k !in CACHE_KEYS && (includeSecrets || !isSecret(k, v)) }
        val backup = BackupFile(
            createdAt = System.currentTimeMillis(),
            appVersion = appVersion,
            files = files,
            catalogsHidden = ServerState.disableCatalogsGlobally,
            repos = runCatching { loadRepoUrls() }.getOrDefault(emptyList()),
            extensionSettings = settings,
            installedPlugins = RepoState.installedPlugins.value.map { it.internalName }.sorted(),
            includesSecrets = includeSecrets,
            startOnBoot = runCatching { com.cncverse.stremiobridge.state.KeepAlivePlatform.startOnBoot() }.getOrNull(),
        )
        return json.encodeToString(backup)
    }

    /** Reads a backup and applies it. Existing settings are replaced by the backup's; nothing is deleted besides that. */
    fun import(raw: String): ImportOutcome {
        // (some editors and file managers put an invisible mark at the start of a text file)
        val text = raw.removePrefix("\uFEFF").trim()
        parseCloudStreamBackup(text)?.let { return importCloudStream(it) }
        val backup = try {
            json.decodeFromString<BackupFile>(text.trim())
        } catch (e: Exception) {
            return ImportOutcome(false, "This is not a CNCVerse Bridge or CloudStream backup file.")
        }
        if (!backup.app.contains("CNCVerse", ignoreCase = true)) return ImportOutcome(false, "This backup belongs to another app.")
        if (backup.format > 1) return ImportOutcome(false, "This backup was made by a newer version of the app. Update the app first.")
        val d = dir() ?: return ImportOutcome(false, "The app is still starting. Try again in a moment.")
        d.mkdirs()

        var applied = 0
        for ((name, content) in backup.files) {
            if (name !in CONFIG_FILES) continue
            // Only well-formed JSON replaces a setting file
            val valid = runCatching { Json.parseToJsonElement(content) }.isSuccess
            if (!valid) continue
            runCatching { File(d, name).writeTextAtomic(content); applied++ }
        }
        // Files the backup does not have go back to their defaults
        // (not the ones that were left out on purpose: they stay as they are here)
        for (name in RESET_FILES) if (name !in backup.files && (backup.includesSecrets || name !in SECRET_FILES)) runCatching { File(d, name).delete() }
        backup.startOnBoot?.let { runCatching { com.cncverse.stremiobridge.state.KeepAlivePlatform.setStartOnBoot(it) } }

        val marker = File(d, CATALOGS_MARKER)
        runCatching { if (backup.catalogsHidden) marker.writeText("1") else marker.delete() }

        backup.extensionSettings.forEach { (k, v) -> runCatching { setExtensionSetting(k, v) } }

        if (backup.repos.isNotEmpty()) {
            val merged = (loadRepoUrls() + backup.repos).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            runCatching { saveRepoUrls(merged); RepoManager.loadSavedRepos() }
        }

        // The running server re-reads everything it keeps in memory
        com.cncverse.stremiobridge.server.CatalogTypeName.reload()
        runCatching { StremioServer.reloadConfig(d.absolutePath) }
            .onFailure { ServerState.warn("Backup import: reloading settings failed: ${it.message}") }
        // The website login (with Simkl) and the profiles keep their own copy in memory
        if ("web_prefs.json" in backup.files || "simkl.json" in backup.files) runCatching { com.cncverse.stremiobridge.server.WebSite.load(d.absolutePath) }
        if ("configure_prefs.json" in backup.files) runCatching { com.cncverse.stremiobridge.server.WebConfigure.load(d.absolutePath) }
        if ("profiles.json" in backup.files) runCatching { com.cncverse.stremiobridge.server.Profiles.load(d.absolutePath) }

        val missing = backup.installedPlugins.filter { !RepoState.isInstalled(it) }
        ServerState.info("Settings backup imported: $applied file(s), ${backup.repos.size} repo(s), ${backup.extensionSettings.size} extension setting(s)")
        val msg = buildString {
            append("Imported $applied settings file(s)")
            if (backup.repos.isNotEmpty()) append(", ${backup.repos.size} repository(ies)")
            if (backup.extensionSettings.isNotEmpty()) append(", ${backup.extensionSettings.size} extension setting(s)")
            append(".")
            if (missing.isNotEmpty()) append(" ${missing.size} extension(s) will be reinstalled.")
        }
        return ImportOutcome(true, msg, missing)
    }

    private fun importCloudStream(cs: CloudStreamBackup): ImportOutcome {
        cs.settings.forEach { (k, v) -> runCatching { setExtensionSetting(k, v) } }
        if (cs.repos.isNotEmpty()) {
            val merged = (loadRepoUrls() + cs.repos).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            runCatching { saveRepoUrls(merged); RepoManager.loadSavedRepos() }
        }
        ServerState.info("CloudStream backup imported: ${cs.repos.size} repo(s), ${cs.settings.size} extension setting(s)")
        return ImportOutcome(true, "Imported a CloudStream backup: ${cs.repos.size} repository(ies), ${cs.settings.size} extension setting(s). Install the extensions from the repositories.")
    }

    /** Refreshes the repositories and installs the extensions a backup listed that are not installed yet. Returns how many. */
    suspend fun reinstall(names: List<String>): Int {
        if (names.isEmpty()) return 0
        RepoManager.refreshAllRepos()
        var ok = 0
        for (name in names) {
            if (RepoState.isInstalled(name)) continue
            val ap = RepoState.availablePlugins.value.firstOrNull { it.plugin.internalName == name } ?: continue
            if (BridgeRuntime.installPlugin(ap)) ok++
        }
        ServerState.info("Backup restore: reinstalled $ok of ${names.size} extension(s)")
        return ok
    }
}

/**
 * Hooks the platform fills in for saving / opening a file with the system file picker
 * (Android: the document picker). Without them the Settings screen falls back to copy / paste.
 */
object FileTransferHost {
    /** (suggested file name, text, onDone(message or null on cancel)) */
    @Volatile var saveText: ((String, String, (String?) -> Unit) -> Unit)? = null
    /** onResult(text, or null when cancelled) */
    @Volatile var openText: (((String?) -> Unit) -> Unit)? = null
}
