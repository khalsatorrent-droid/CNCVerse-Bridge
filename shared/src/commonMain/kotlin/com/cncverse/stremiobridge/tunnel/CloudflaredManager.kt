package com.cncverse.stremiobridge.tunnel

import com.cncverse.stremiobridge.state.ServerState
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.File
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.InputStreamReader

object CloudflaredManager {

    @Volatile private var tunnelProcess: Process? = null
    @Volatile private var tunnelScope: CoroutineScope? = null

    var deviceIp: String = "127.0.0.1"

    /** The temporary address the tunnel had last, to notice when a restart gives it a new one. */
    @Volatile private var lastQuickUrl: String? = null

    private val QUICK_URL = Regex("https://(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com")
    private val QUICK_HOST = Regex("(?<![a-z0-9-])(?!api\\.)[a-z0-9-]+\\.trycloudflare\\.com")

    /**
     * Oldest cloudflared accepted: Cloudflare asked every tunnel to run 2026.10.2 or later (third-party certificates
     * it trusted were compromised, Oct 2026). An older downloaded copy is replaced (desktop); the Android app bundles
     * its own copy, which an app update replaces.
     */
    /** The temporary link of the running quick tunnel (the fixed-link refresher stops when it changes). */
    @Volatile private var currentQuickUrl: String? = null

    const val MIN_VERSION = "2026.10.2"

    @Volatile private var versionChecked: Pair<String, String?>? = null

    /** "2026.10.4" from `cloudflared --version`, or null when it cannot be run / read. */
    fun installedVersion(): String? {
        val path = getCloudflaredBinaryPath()
        val f = File(path)
        if (!f.exists()) return null
        val sig = path + ":" + f.length() + ":" + f.lastModified()
        versionChecked?.takeIf { it.first == sig }?.let { return it.second }
        val v = runCatching {
            setFileExecutable(path)
            val p = ProcessBuilder(path, "--version").redirectErrorStream(true).start()
            // wait first, with a limit: reading first waited for ever on a binary that hangs, and the limit below never ran
            if (!p.endsWithin(10_000)) p.kill()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            Regex("(20\\d{2})\\.(\\d{1,2})\\.(\\d+)").find(out)?.value
        }.getOrNull()
        versionChecked = sig to v
        return v
    }

    internal fun versionAtLeast(v: String, min: String): Boolean {
        val a = v.split('.').map { it.toIntOrNull() ?: 0 }
        val b = min.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return true
    }

    fun isInstalled(): Boolean {
        val path = getCloudflaredBinaryPath()
        val file = File(path)
        if (!(file.exists() && file.length() > 100_000)) return false // Cloudflared binary is usually >10MB
        // a downloaded copy older than MIN_VERSION is downloaded again (the bundled Android copy cannot be replaced here)
        if (file.parentFile?.canWrite() == true) {
            val v = installedVersion()
            if (v != null && !versionAtLeast(v, MIN_VERSION)) {
                ServerState.warn("cloudflared $v is older than $MIN_VERSION (Cloudflare security notice): downloading the current version")
                return false
            }
        }
        return true
    }

    suspend fun downloadCloudflared(onProgress: (Float) -> Unit): Boolean = withContext(Dispatchers.IO) {
        val downloadUrl = getPlatformCloudflaredDownloadUrl()
        val targetPath = getCloudflaredBinaryPath()
        val targetFile = File(targetPath)
        val tempFile = File("$targetPath.tmp")

        ServerState.info("Downloading Cloudflared from $downloadUrl ...")

        try {
            // (with a client that has no limit on the whole download: the one used before gave up after 15 seconds, too short for a
            // 35 MB file on most connections; and a download that was cut off is not taken for the program)
            val client = okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns).followRedirects(true)
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS).readTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
            client.newCall(okhttp3.Request.Builder().url(downloadUrl).build()).execute().use { r ->
                val body = r.body
                if (!r.isSuccessful || body == null) {
                    ServerState.error("Cloudflared download failed: HTTP ${r.code}")
                    return@withContext false
                }
                val total = body.contentLength()
                var done = 0L
                tempFile.outputStream().use { out ->
                    val ins = body.byteStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) onProgress(done.toFloat() / total.toFloat())
                    }
                }
                if (total > 0 && done != total) throw java.io.IOException("the connection was cut off at ${done / 1_048_576} of ${total / 1_048_576} MB")
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) { tempFile.copyTo(targetFile, overwrite = true); tempFile.delete() }
            setFileExecutable(targetFile.absolutePath)
            ServerState.info("Cloudflared downloaded successfully (${targetFile.length() / (1024 * 1024)} MB, version ${installedVersion() ?: "unknown"})")
            return@withContext true
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: Exception) {
            ServerState.error("Cloudflared download error: ${e.message}")
            if (tempFile.exists()) tempFile.delete()
            return@withContext false
        }
    }

    /**
     * Runs the user's own Cloudflare Tunnel ([TunnelSettings]: token + public
     * hostname). The hostname's route (service `http://localhost:<port>`) is set
     * up in the Cloudflare dashboard; `--url` covers tunnels without one.
     * Without a token a free "quick tunnel" (random https://....trycloudflare.com link) is started.
     * Returns false (and logs why) only when nothing could be started.
     */
    fun startTunnel(port: Int): Boolean {
        lastPort = port
        startGuard()
        return startTunnelInner(port)
    }

    // ── Keeping the tunnel alive ─────────────────────────────────────────────────
    // While Stremio Mode is on, a guard checks the tunnel every 30 s: the process must be running, a link must exist and the
    // link must really lead to this bridge. When it does not (cloudflared died, the link went stale after a network change,
    // no link after 2 minutes) Stremio Mode is switched off, the tunnel stopped and everything is switched on again,
    // waiting a little longer after each failed try (5 s, 15 s, 45 s ... at most 5 minutes) and only while the internet works.
    private var lastPort = 0
    private var guardJob: Job? = null
    /** The guard has Stremio Mode switched off for a moment and will switch it on again. */
    @Volatile private var switching = false
    private val guardScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val probeClient by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns).connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS).readTimeout(8, java.util.concurrent.TimeUnit.SECONDS).callTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    private fun reachable(url: String): Boolean = runCatching {
        probeClient.newCall(okhttp3.Request.Builder().url(url).header("Cache-Control", "no-cache").build()).execute().use { it.code in 200..299 }
    }.getOrDefault(false)

    private fun internetUp(): Boolean = reachable("https://www.cloudflare.com/cdn-cgi/trace") || reachable("https://1.1.1.1/cdn-cgi/trace")

    /** The tunnel check runs this often (it asks the bridge and the tunnel link for the manifest each time). */
    private const val GUARD_EVERY_MS = 120_000L
    /** The fixed link is checked every this many rounds (5 x 2 min = 10 min): about 144 relay calls a day. */
    private const val FIXED_CHECK_ROUNDS = 5

    private fun startGuard() {
        if (guardJob?.isActive == true) return
        guardJob = guardScope.launch {
            var bad = 0
            var failedRestarts = 0
            var sinceUrl = 0L
            var lastRound = System.currentTimeMillis()
            var round = 0
            while (isActive) {
                delay(GUARD_EVERY_MS)
                // A round far later than planned: the system held the app (phone asleep, battery saving) and nothing checked the
                // tunnel meanwhile. Said in the log, so a dead link after a night is not a mystery.
                val now = System.currentTimeMillis()
                val late = now - lastRound - GUARD_EVERY_MS
                lastRound = now
                val wokeUp = late > 5 * 60_000L
                round++
                if (wokeUp && ServerState.isStremioMode.value) {
                    ServerState.warn("Tunnel check: the app was held by the system for ${late / 60_000} min (phone asleep or battery " +
                        "saving) - the tunnel was not checked in that time. Checking now. (Allow the app to run in the background without " +
                        "battery limits to keep the link alive.)")
                }
                if (!ServerState.isStremioMode.value || lastPort <= 0) { bad = 0; sinceUrl = 0; continue }
                val url = ServerState.activeTunnelUrl.value
                val alive = tunnelProcess?.running() == true
                var why: String? = null
                if (!alive) why = "cloudflared is not running"
                else if (url == null) {
                    sinceUrl += GUARD_EVERY_MS
                    if (sinceUrl >= 2 * GUARD_EVERY_MS) why = "no tunnel link after 4 minutes"
                } else {
                    sinceUrl = 0
                    // the bridge itself must answer, otherwise restarting the tunnel would not help
                    val local = reachable("http://127.0.0.1:$lastPort/manifest.json")
                    // the tunnel itself, not the fixed link: asking the relay every 2 minutes made ~21,600 relay calls a month
                    // per bridge (the relay is checked by the 15-minute re-registration anyway)
                    val probe = currentQuickUrl?.takeIf { StableLink.enabled && url == StableLink.url } ?: url
                    // after the phone slept, one failed check is enough: the link has likely been dead for a while
                    if (local && !reachable("$probe/manifest.json")) { bad++; if (bad >= 2 || wokeUp) why = "the tunnel link does not answer" } else bad = 0
                    // Every 10 minutes (and on waking up) the fixed link itself: it must lead to this tunnel. When the relay still
                    // leads to an old tunnel (a registration that was lost or not taken), the player gets "Error 1033" although the
                    // tunnel is fine - registered again at once instead of at the next re-registration.
                    val quickNow = currentQuickUrl
                    if (why == null && bad == 0 && local && StableLink.enabled && quickNow != null && (round % FIXED_CHECK_ROUNDS == 0 || wokeUp)) {
                        if (!StableLink.fixedLinkHealthy()) {
                            delay(10_000)
                            if (currentQuickUrl == quickNow && !StableLink.fixedLinkHealthy()) {
                                ServerState.warn("Fixed link check: ${StableLink.url} does not lead to this bridge - registering $quickNow again")
                                val fixed = StableLink.register(quickNow)
                                if (fixed != null) {
                                    if (ServerState.activeTunnelUrl.value == quickNow) ServerState.activeTunnelUrl.value = fixed
                                    ServerState.info("🔗 Fixed link healed: $fixed/manifest.json leads to $quickNow again")
                                }
                            }
                        }
                    }
                }
                if (why == null) { if (alive && url != null) failedRestarts = 0; continue }
                if (!internetUp()) { ServerState.warn("Tunnel check: $why, but there is no internet right now - waiting"); continue }
                val wait = minOf(300L, 5L * Math.pow(3.0, failedRestarts.toDouble()).toLong())
                ServerState.warn("Tunnel check: $why - switching Stremio Mode off and on again (try ${failedRestarts + 1}, waiting ${wait}s)")
                switching = true
                ServerState.isStremioMode.value = false
                stopInternal()
                delay(wait * 1000)
                if (!isActive) break
                switching = false
                // (back on in any case: a bridge that is not running just now starts its tunnel itself when it does)
                ServerState.isStremioMode.value = true
                if (ServerState.status.value !is com.cncverse.stremiobridge.state.ServerStatus.Running) { bad = 0; continue }
                if (!startTunnelInner(lastPort)) { ServerState.isStremioMode.value = false; failedRestarts++ } else failedRestarts++
                bad = 0; sinceUrl = 0
            }
        }
    }

    @Synchronized
    private fun startTunnelInner(port: Int): Boolean {
        if (tunnelProcess != null && tunnelProcess?.running() == true) {
            ServerState.info("Cloudflare Tunnel is already running")
            return true
        }
        val token = TunnelSettings.token
        val publicUrl = TunnelSettings.publicUrl
        // No token / domain set: a free "quick tunnel" (random https://....trycloudflare.com link, no account)
        val quick = token == null || publicUrl == null
        if (quick) ServerState.info("No Cloudflare token set - starting a free quick tunnel (temporary https link)")

        stopInternal()

        val binaryPath = getCloudflaredBinaryPath()
        setFileExecutable(binaryPath)
        val workDir = File(binaryPath).parentFile?.takeIf { it.canWrite() }
            ?: File(System.getProperty("java.io.tmpdir") ?: ".")

        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        tunnelScope = scope

        scope.launch {
            try {
                ServerState.info(if (quick) "Starting free Cloudflare quick tunnel (local port $port) ..." else "Starting Cloudflare Tunnel for $publicUrl (local port $port) ...")
                installedVersion()?.let { v ->
                    if (versionAtLeast(v, MIN_VERSION)) ServerState.info("cloudflared $v")
                    else ServerState.warn("cloudflared $v is older than $MIN_VERSION: Cloudflare asks every tunnel to update (update the app to get the bundled $MIN_VERSION+ copy)")
                }

                // Get edge IPs (bypasses DNS issue on Android 10+)
                val edgeIps = resolveCloudflareEdgeIps()
                // The bridge listens on 0.0.0.0, so the loopback address always reaches it
                val localUrl = "http://127.0.0.1:$port"
                fun base(ipVersion: String): MutableList<String> {
                    val c = mutableListOf(binaryPath, "tunnel", "--edge-ip-version", ipVersion, "--grace-period", "15s", "--no-autoupdate", "--retries", "99")
                    for (ip in edgeIps.take(4)) c.addAll(listOf("--edge", ip))
                    return c
                }

                // Each attempt: a command, the public link it should end up with (null = read it from cloudflared),
                // and the metrics port whose /quicktunnel endpoint reports the link
                class Attempt(val label: String, val cmd: List<String>, val url: String?, val metricsPort: Int = 0)
                val attempts = ArrayList<() -> Attempt?>()
                if (!quick && token != null) {
                    attempts += { Attempt("named", base("4").also { it.addAll(listOf("--url", localUrl, "run", "--token", token)) }, publicUrl) }
                } else {
                    // A free quick tunnel gets a new random link every time (Cloudflare does not keep them): nothing is reused
                    runCatching { File(workDir, "quick-tunnel.json").delete() }
                    // 1) Create the quick tunnel ourselves (this app's DNS works on Android; cloudflared's own lookup does not), then run it
                    attempts += {
                        (createQuickTunnel(workDir) ?: run { Thread.sleep(1500); createQuickTunnel(workDir) })?.let { q ->
                            Attempt("quick (api)", base("4").also { it.addAll(listOf("--url", localUrl, "run", "--cred-file", q.credsFile, q.id)) }, "https://${q.hostname}")
                        }
                    }
                    // 2) cloudflared's own quick tunnel, started the way pencarimovie-server does it: ingress config file,
                    //    metrics endpoint (its /quicktunnel answer is the live link), transport auto, many retries
                    val metrics = freePort()
                    val cfg = writeIngressConfig(workDir, localUrl)
                    attempts += {
                        Attempt(
                            "quick (cloudflared)",
                            base("auto").also { it.addAll(listOf("--url", localUrl, "--config", cfg.absolutePath, "--metrics", "127.0.0.1:$metrics")) },
                            null, metrics,
                        )
                    }
                }

                for ((idx, mk) in attempts.withIndex()) {
                    val at = mk() ?: continue
                    // Preparing an attempt can take half a minute (it asks Cloudflare for a tunnel). Stopped in that time - Stremio
                    // Mode switched off, the server stopped - cloudflared was still started afterwards and nothing ever ended it:
                    // the bridge stayed reachable from the internet while the app showed the tunnel as off.
                    if (!isActive) break
                    val pb = ProcessBuilder(at.cmd)
                    pb.redirectErrorStream(true)
                    applyTunnelEnvironment(pb, workDir)
                    val process = pb.start()
                    val current = synchronized(this@CloudflaredManager) {
                        (isActive && tunnelScope === scope).also { if (it) tunnelProcess = process }
                    }
                    if (!current) { runCatching { process.kill() }; break }
                    val registered = java.util.concurrent.atomic.AtomicBoolean(false)
                    val last = idx == attempts.lastIndex
                    ServerState.info("Cloudflare tunnel attempt: ${at.label}")

                    var announced: String? = null
                    fun announce(url: String) {
                        registered.set(true)
                        // The same link is seen again (the metrics poller, then the log line): once it is announced and replaced by
                        // the fixed link, "!= url" held again and a second registration loop was started for it (and the shown
                        // address went back to the temporary one for a while).
                        if (announced == url) return
                        announced = url
                        if (ServerState.activeTunnelUrl.value != url) {
                            ServerState.directTunnelUrl = url
                            ServerState.activeTunnelUrl.value = url
                            ServerState.info("🚀 Cloudflare tunnel ready: $url  (Stremio add-on: $url/manifest.json)")
                            // A free temporary link gets a new address every time the tunnel starts again (after a restart by the
                            // tunnel check, too): the player still calls the old one and gets "Error 1033". Said plainly, once.
                            val before = lastQuickUrl
                            if (quick && QUICK_URL.matches(url)) {
                                lastQuickUrl = url
                                if (before != null && before != url && !StableLink.enabled) {
                                    ServerState.warn("⚠️ The tunnel address CHANGED: $before → $url. The old address no longer works - " +
                                        "install the add-on again in your player with $url/manifest.json, or turn on Stable Link in Settings " +
                                        "for one address that stays the same.")
                                }
                            }
                            // A temporary link gets a fixed address that redirects to it (opt-in, see StableLink)
                            if (quick && StableLink.enabled && QUICK_URL.matches(url)) {
                                currentQuickUrl = url
                                launch(Dispatchers.IO) {
                                    val fixed = StableLink.register(url)
                                    if (fixed != null && ServerState.activeTunnelUrl.value == url) {
                                        ServerState.activeTunnelUrl.value = fixed
                                        ServerState.info("🔗 Fixed link: $fixed  (Stremio add-on: $fixed/manifest.json) - redirects to $url")
                                    }
                                    // A new tunnel link is registered above. While this one runs, the relay is told again:
                                    // every 15 minutes until it has taken the link, then every 5 minutes (a safety round in
                                    // case the entry was lost or overwritten)
                                    var ok = fixed != null
                                    while (isActive && process.running() && currentQuickUrl == url) {
                                        delay(if (ok) StableLink.relay.refreshEveryMs else 15 * 60_000L)
                                        if (!isActive || !process.running() || currentQuickUrl != url) break
                                        val again = StableLink.refresh(url)
                                        ok = again != null
                                        val shown = ServerState.activeTunnelUrl.value
                                        if (again != null && shown == url) {
                                            ServerState.activeTunnelUrl.value = again
                                            ServerState.info("🔗 Fixed link: $again  (Stremio add-on: $again/manifest.json) - redirects to $url")
                                        } else if (again == null && shown != url && shown == StableLink.url) {
                                            ServerState.warn("Fixed link: the relay did not take the new registration - it may still lead to an older tunnel; trying again in 15 minutes")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // An attempt that has not connected after 40 s is given up so the next one can try
                    val watchdog = launch {
                        delay(if (at.label.contains("saved")) 25_000 else 40_000)
                        if (!registered.get() && !last) {
                            ServerState.warn("Cloudflare tunnel (${at.label}) did not connect in time - trying another way")
                            runCatching { process.kill() }
                        }
                    }
                    // pencarimovie-server reads the link from cloudflared's metrics endpoint instead of scraping the log
                    val poller = if (at.metricsPort > 0 && at.url == null) launch {
                        while (isActive && process.running()) {
                            delay(500)
                            readQuickTunnelUrl(at.metricsPort)?.let { announce(it); return@launch }
                        }
                    } else null

                    val reader = BufferedReader(InputStreamReader(process.inputStream))
                    var line: String?
                    while (isActive && process.running()) {
                        line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        // The token is never echoed by cloudflared, but keep it out of the log regardless
                        ServerState.info("[cloudflared] ${if (token != null) line.replace(token, "***") else line}")
                        val quickUrl = QUICK_URL.find(line)?.value
                        if (quickUrl != null && at.url == null) {
                            announce(quickUrl)
                        } else if (line.contains("Registered tunnel connection") || (line.contains("Connection ") && line.contains("registered"))) {
                            registered.set(true)
                            val u = at.url
                            if (u != null) announce(u)
                        } else if (!quick && (line.contains("Unauthorized", ignoreCase = true) || line.contains("invalid token", ignoreCase = true))) {
                            ServerState.error("Cloudflare rejected the tunnel token — check it in Settings")
                        }
                    }
                    watchdog.cancel()
                    poller?.cancel()
                    runCatching { reader.close() }
                    val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
                    ServerState.info("Cloudflared process exited with code $exitCode")
                    if (!isActive || registered.get()) break // stopped on purpose, or it ran and later ended
                    ServerState.activeTunnelUrl.value = null; ServerState.directTunnelUrl = null
                }
            } catch (e: CancellationException) {
                // Expected when tunnel is stopped
            } catch (e: Exception) {
                ServerState.error("Cloudflared tunnel error: ${e.message}")
            } finally {
                // Only its own link: a tunnel that was stopped while it was still being set up (that takes up to half a minute) ended
                // after the next one had started, and took the link of that one away
                synchronized(this@CloudflaredManager) {
                    if (tunnelScope === scope || tunnelScope == null) { ServerState.activeTunnelUrl.value = null; ServerState.directTunnelUrl = null }
                }
            }
        }
        return true
    }

    private fun freePort(): Int = runCatching {
        java.net.ServerSocket(0, 0, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }.getOrDefault(20241)

    /** Minimal ingress file for a quick tunnel (same settings pencarimovie-server writes). */
    private fun writeIngressConfig(dir: File, localUrl: String): File {
        val f = File(dir, "quick-ingress.yml")
        f.writeText(
            "ingress:\n" +
                "  - service: $localUrl\n" +
                "    originRequest:\n" +
                "      connectTimeout: 10s\n" +
                "      tcpKeepAlive: 30s\n" +
                "      keepAliveTimeout: 90s\n" +
                "      keepAliveConnections: 100\n" +
                "      noTLSVerify: true\n" +
                "      http2Origin: false\n"
        )
        return f
    }

    /**
     * Environment cloudflared needs on Android, where there is no /etc/ssl and no HOME:
     * transport auto (QUIC, falling back to HTTP/2), a writable HOME, and the system CA store.
     */
    private fun applyTunnelEnvironment(pb: ProcessBuilder, workDir: File) {
        val env = pb.environment()
        env["TUNNEL_TRANSPORT_PROTOCOL"] = "auto"
        val home = env["HOME"]
        if (home.isNullOrBlank() || !File(home).canWrite()) env["HOME"] = workDir.absolutePath
        if (env["SSL_CERT_DIR"].isNullOrBlank()) {
            listOf("/system/etc/security/cacerts", "/etc/ssl/certs").firstOrNull { File(it).isDirectory }?.let { env["SSL_CERT_DIR"] = it }
        }
        if (env["SSL_CERT_FILE"].isNullOrBlank()) {
            listOf("/etc/ssl/certs/ca-certificates.crt", "/etc/ssl/cert.pem").firstOrNull { File(it).isFile }?.let { env["SSL_CERT_FILE"] = it }
        }
    }

    /** The quick-tunnel link from cloudflared's local metrics server (`/quicktunnel` -> {"hostname":"x.trycloudflare.com"}). */
    private fun readQuickTunnelUrl(metricsPort: Int): String? = try {
        val conn = java.net.URL("http://127.0.0.1:$metricsPort/quicktunnel").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 1000
        conn.readTimeout = 1000
        val body = try { conn.inputStream.bufferedReader().use { it.readText() } } finally { conn.disconnect() }
        QUICK_HOST.find(body)?.value?.let { "https://$it" }
    } catch (_: Exception) {
        null
    }

    private class QuickTunnel(val id: String, val hostname: String, val credsFile: String)

    /**
     * Asks Cloudflare for a free quick tunnel (the same call `cloudflared tunnel --url` makes) and writes its
     * credentials file. Done here because Android's cloudflared cannot resolve api.trycloudflare.com by itself.
     */
    private fun createQuickTunnel(dir: File): QuickTunnel? = try {
        // The app's own resolver (system DNS, then DoH) - the one extensions use when the phone's DNS is flaky
        val dns = runCatching { Class.forName("com.cncverse.stremiobridge.network.AdaptiveHostDns").getField("INSTANCE").get(null) as okhttp3.Dns }
            .getOrDefault(okhttp3.Dns.SYSTEM)
        val client = okhttp3.OkHttpClient.Builder().dns(dns).callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build()
        val req = okhttp3.Request.Builder().url("https://api.trycloudflare.com/tunnel")
            .header("User-Agent", "cloudflared/2024.1.0")
            .post("".toRequestBody("application/json".toMediaType())).build()
        try { client.newCall(req).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) { ServerState.warn("Quick tunnel request failed: HTTP ${r.code}"); null }
            else {
                val res = kotlinx.serialization.json.Json.parseToJsonElement(body).jsonObject["result"]?.jsonObject
                fun f(k: String) = res?.get(k)?.jsonPrimitive?.contentOrNull
                val id = f("id"); val host = f("hostname"); val tag = f("account_tag"); val secret = f("secret")
                if (id == null || host == null || tag == null || secret == null) { ServerState.warn("Quick tunnel answer incomplete"); null }
                else {
                    val creds = File(dir, "quick-tunnel.json")
                    creds.writeText("{\"AccountTag\":\"$tag\",\"TunnelSecret\":\"$secret\",\"TunnelID\":\"$id\",\"Hostname\":\"$host\"}")
                    QuickTunnel(id, host, creds.absolutePath)
                }
            }
        } } finally {
            // a client of its own for one request: its threads and connection are given back at once
            runCatching { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
        }
    } catch (e: Exception) {
        ServerState.warn("Quick tunnel request error: ${e.message}")
        null
    }

    /**
     * Stopped on purpose (a switch, a new token): the guard stops too. [withBridge]: only because the bridge stops - Stremio Mode
     * stays as the user set it, also when the guard had it switched off for a moment just now (it was off after the next start then).
     */
    fun stopTunnel(withBridge: Boolean = false) {
        guardJob?.cancel()
        guardJob = null
        val wasSwitching = switching
        switching = false
        stopInternal()
        if (withBridge && wasSwitching) ServerState.isStremioMode.value = true
    }

    @Synchronized
    private fun stopInternal() {
        val ran = tunnelScope != null || tunnelProcess != null
        tunnelScope?.cancel()
        tunnelScope = null

        try {
            tunnelProcess?.let { process ->
                if (process.running()) {
                    process.destroy()
                    if (process.running()) {
                        process.kill()
                    }
                }
            }
        } catch (e: Exception) {
            ServerState.warn("Error stopping cloudflared process: ${e.message}")
        } finally {
            tunnelProcess = null
            ServerState.activeTunnelUrl.value = null; ServerState.directTunnelUrl = null
            if (ran) ServerState.info("Cloudflare Tunnel stopped")
        }
    }
}

// Process.isAlive, waitFor(time) and destroyForcibly came with Android 8: on 6 and 7 the tunnel stopped at the first of them.
private fun Process.running(): Boolean = try { exitValue(); false } catch (_: IllegalThreadStateException) { true }

private fun Process.kill() { try { destroyForcibly() } catch (_: LinkageError) { destroy() } }

private fun Process.endsWithin(ms: Long): Boolean {
    val until = System.nanoTime() + ms * 1_000_000
    while (running()) { if (System.nanoTime() > until) return false; Thread.sleep(40) }
    return true
}
