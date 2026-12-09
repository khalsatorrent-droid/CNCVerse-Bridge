package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.repo.AndroidContextHolder
import com.cncverse.stremiobridge.state.ServerState.info
import com.cncverse.stremiobridge.state.ServerState.error
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Android implementation: uses node-bridge (io.github.fellow99:node-bridge)
 * which embeds libnode.so directly in the APK — no system Node.js needed.
 *
 * Falls back to system Node.js via ProcessBuilder if node-bridge is unavailable.
 */
actual object NodeRunner {

    actual fun start(
        scriptFile: File,
        args: List<String>,
        workingDir: File,
        onOutput: (String) -> Unit
    ): NodeHandle {
        // Try embedded Node.js first (node-bridge)
        val embeddedHandle = tryStartEmbedded(scriptFile, args, workingDir, onOutput)
        if (embeddedHandle != null) return embeddedHandle

        // Fall back to system Node.js
        info("[NodeRunner] Embedded Node.js unavailable, trying system node…")
        return startWithProcessBuilder(scriptFile, args, workingDir, onOutput)
    }

    actual fun isAvailable(): Boolean {
        // Embedded Node.js is always available on arm64 devices
        if (isEmbeddedAvailable()) return true
        // Check system Node.js as fallback
        return try {
            val p = ProcessBuilder("node", "--version").start()
            p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            p.exitValue() == 0
        } catch (_: Exception) { false }
    }

    // ── Embedded Node.js (node-bridge) ──────────────────────────────────

    private fun isEmbeddedAvailable(): Boolean {
        return try {
            Class.forName("org.fellow99.nodebridge.NodeRuntime")
            true
        } catch (_: ClassNotFoundException) { false }
    }

    private fun tryStartEmbedded(
        scriptFile: File,
        args: List<String>,
        workingDir: File,
        onOutput: (String) -> Unit
    ): NodeHandle? {
        if (!isEmbeddedAvailable()) return null
        try {
            info("[NodeRunner] Starting embedded Node.js with node-bridge…")
            return EmbeddedNodeHandle.start(scriptFile, args, workingDir, onOutput)
        } catch (e: Exception) {
            error("[NodeRunner] Embedded Node.js failed: ${e.message}")
            return null
        }
    }

    // ── System Node.js fallback ─────────────────────────────────────────

    private fun startWithProcessBuilder(
        scriptFile: File,
        args: List<String>,
        workingDir: File,
        onOutput: (String) -> Unit
    ): NodeHandle {
        val cmd = mutableListOf("node", scriptFile.absolutePath)
        cmd.addAll(args)
        val pb = ProcessBuilder(cmd)
        pb.directory(workingDir)
        pb.redirectErrorStream(true)
        val process = pb.start()

        Thread({
            try {
                java.io.BufferedReader(java.io.InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        onOutput(line!!)
                    }
                }
            } catch (_: Exception) {}
        }, "node-output-reader").apply { isDaemon = true; start() }

        return NodeHandle(process = process, embeddedHandle = null)
    }
}

/**
 * Wraps org.fellow99.nodebridge.NodeRuntime via reflection to avoid hard compile-time
 * dependency — the library may not be present on all build variants.
 */
private object EmbeddedNodeHandle {
    fun start(
        scriptFile: File,
        args: List<String>,
        workingDir: File,
        onOutput: (String) -> Unit
    ): NodeHandle {
        val context = AndroidContextHolder.appContext
            ?: throw IllegalStateException("Android context not available")

        // Build the script content that node-bridge will execute.
        // node-bridge uses entry/appEntry pattern, but we need to run our decrypt-server.mjs.
        // We'll create a bootstrap script that requires our actual script.
        val bootstrapDir = File(context.filesDir, "node-bridge-bootstrap")
        bootstrapDir.mkdirs()

        // Build CLI args string for the script
        val argsStr = args.joinToString(" ") { "\"$it\"" }

        // Create a bootstrap that sets process.argv and loads our script
        val bootstrap = File(bootstrapDir, "bootstrap.mjs")
        bootstrap.writeText("""
            // Bootstrap for node-bridge: load the Fantastic decrypt server
            process.argv = ['node', '${scriptFile.absolutePath.replace("'", "\\'")}', ${
                args.joinToString(", ") { "'${it.replace("'", "\\'")}'" }
            }];
            process.chdir('${workingDir.absolutePath.replace("'", "\\'")}');
            await import('${scriptFile.toURI()}');
        """.trimIndent())

        // Use NodeRuntime API
        val rtClass = Class.forName("org.fellow99.nodebridge.NodeRuntime")
        val getInstance = rtClass.getMethod("getInstance", android.content.Context::class.java)
        val rt = getInstance.invoke(null, context)

        // Build NodeRuntimeOptions
        val optClass = Class.forName("org.fellow99.nodebridge.NodeRuntimeOptions")
        val optConstructor = optClass.constructors.first()
        // NodeRuntimeOptions(entry, appEntry, env)
        val options = optConstructor.newInstance(
            bootstrap.absolutePath,     // entry
            null,                       // appEntry
            mapOf<String, String>()     // env
        )

        // Start Node.js runtime
        val startMethod = rt.javaClass.getMethod("start", optClass)
        val result = runBlocking { startMethod.invoke(rt, options) }

        onOutput("[Fantastic] Embedded Node.js started via node-bridge")

        return NodeHandle(process = null, embeddedHandle = rt)
    }
}

actual class NodeHandle(
    private val process: Process?,
    private val embeddedHandle: Any?    // NodeRuntime instance for embedded
) {
    actual val isAlive: Boolean
        get() {
            if (process != null) return process.isAlive
            if (embeddedHandle != null) {
                return try {
                    // Check NodeRuntime state
                    val stateField = embeddedHandle.javaClass.getMethod("getState")
                    val stateFlow = stateField.invoke(embeddedHandle)
                    // StateFlow.value
                    val value = stateFlow.javaClass.getMethod("getValue").invoke(stateFlow)
                    value.toString() == "Running"
                } catch (_: Exception) { false }
            }
            return false
        }

    actual fun stop() {
        process?.let { p ->
            try {
                p.destroyForcibly()
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Exception) {}
        }
        // node-bridge doesn't support stopping (node::Start can only run once per process)
        // The runtime will stop when the script exits or the app process dies
    }
}
