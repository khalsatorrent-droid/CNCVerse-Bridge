package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.repo.AndroidContextHolder
import com.cncverse.stremiobridge.state.ServerState.info
import com.cncverse.stremiobridge.state.ServerState.warn
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.fellow99.nodebridge.NodeRuntime
import org.fellow99.nodebridge.NodeRuntimeOptions

/**
 * Android implementation: runs the decrypt server on the Node.js runtime embedded in the
 * APK by node-bridge (libnode.so from io.github.fellow99:node-runtime, arm64-v8a only).
 *
 * These calls are deliberately **direct, not reflective**. An earlier version looked the
 * node-bridge API up by reflection to avoid a compile-time dependency, and every guess it
 * made was wrong in a way nothing caught until runtime:
 *
 *   - `NodeRuntime.getInstance` was fetched with `getMethod(...)` on the `NodeRuntime`
 *     class and invoked statically. In Kotlin that call goes through the companion object,
 *     so the lookup threw NoSuchMethodException —
 *     "org.fellow99.nodebridge.NodeRuntime.getInstance [class android.content.Context]".
 *   - `NodeRuntimeOptions` was built from `constructors.first()`, an arbitrary pick among
 *     the several constructors a Kotlin class with default arguments generates.
 *   - `start` was looked up as a non-suspend method; a suspend function carries an extra
 *     Continuation parameter in its JVM signature, so that lookup could not match either.
 *
 * Every one of those failures was swallowed and fell through to a system `node` binary,
 * which does not exist on Android — so playback died with "Cannot run program node:
 * error=2, No such file or directory" and the real cause never surfaced. The dependency is
 * declared for androidMain, so calling the API directly costs nothing and lets the
 * compiler check what reflection could not.
 */
actual object NodeRunner {

    /**
     * node::Start can only be called once per process, so the embedded runtime gets exactly
     * one attempt per app launch. After that there is no second chance without a restart.
     */
    @Volatile private var startAttempted = false

    @Volatile private var runtime: NodeRuntime? = null

    @Volatile private var running = false

    private val scope = CoroutineScope(Dispatchers.IO)

    actual fun start(
        scriptFile: File,
        args: List<String>,
        workingDir: File,
        onOutput: (String) -> Unit
    ): NodeHandle {
        if (startAttempted) {
            // Re-entering after the one permitted attempt. Say so plainly rather than
            // quietly retrying something that cannot succeed — the previous build burned
            // 35 identical attempts in one session without ever explaining why.
            throw IllegalStateException(
                "Embedded Node.js has already been started once in this process and cannot " +
                    "be restarted (node::Start is one-shot). Restart the app to try again."
            )
        }
        startAttempted = true

        val context = if (AndroidContextHolder::appContext.isInitialized) {
            AndroidContextHolder.appContext
        } else {
            throw IllegalStateException("Android context not available; cannot start Node.js")
        }

        // node-bridge resolves its entry scripts relative to the payload directory, so the
        // bootstrap must sit alongside the server script and its .wasm files.
        val payload = scriptFile.parentFile
            ?: throw IllegalStateException("Script has no parent directory: $scriptFile")

        val bootstrap = File(payload, BOOTSTRAP_NAME)
        bootstrap.writeText(buildBootstrap(scriptFile.name, args, workingDir))
        info("[NodeRunner] wrote bootstrap ${bootstrap.absolutePath} (${bootstrap.length()} bytes)")

        val rt = NodeRuntime.getInstance(context)
        runtime = rt

        // Surface every lifecycle transition — this is the only window into whether the
        // embedded runtime actually came up on a device.
        scope.launch {
            try {
                rt.state.collect { state ->
                    val s = state.toString()
                    info("[NodeRunner] node state: $s")
                    when {
                        s.contains("Running") -> running = true
                        s.contains("Exited") || s.contains("Failed") -> running = false
                    }
                }
            } catch (e: Throwable) {
                warn("[NodeRunner] stopped observing node state: ${e.message}")
            }
        }

        info("[NodeRunner] starting embedded Node.js (entry=$BOOTSTRAP_NAME, appEntry=${scriptFile.name})")

        // runBlocking so this compiles and behaves whether or not start() is suspend.
        val result = runBlocking {
            rt.start(
                NodeRuntimeOptions(
                    entry = BOOTSTRAP_NAME,
                    appEntry = scriptFile.name,
                    env = mapOf(
                        "FANTASTIC_CWD" to workingDir.absolutePath,
                    ),
                )
            )
        }

        if (!result.ok) {
            running = false
            throw IllegalStateException(
                "Embedded Node.js failed to start: state=${result.state} message=${result.message}"
            )
        }

        running = true
        info("[NodeRunner] embedded Node.js started: state=${result.state}")
        onOutput("embedded Node.js runtime started")

        return NodeHandle(runtimeRunning = { running })
    }

    actual fun isAvailable(): Boolean = !startAttempted || running

    actual fun payloadDir(): File {
        // filesDir, not cacheDir: node-bridge loads its entry from the app's files
        // directory, and the OS can evict cacheDir contents under a running process.
        if (!AndroidContextHolder::appContext.isInitialized) {
            return File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp", PAYLOAD_DIR_NAME)
                .apply { mkdirs() }
        }
        return File(AndroidContextHolder.appContext.filesDir, PAYLOAD_DIR_NAME).apply { mkdirs() }
    }

    /**
     * The entry script node-bridge runs. It restores the argv and working directory the
     * decrypt server expects from a normal `node script.mjs --flag value` invocation,
     * then hands over to the server itself.
     */
    private fun buildBootstrap(appEntryName: String, args: List<String>, workingDir: File): String {
        val argvLiterals = (listOf("node", appEntryName) + args)
            .joinToString(", ") { jsString(it) }
        return """
            // Generated by NodeRunner.android.kt — do not edit.
            // node-bridge runs this file; it recreates the CLI environment that
            // decrypt-server.mjs parses its options from, then imports it.
            process.argv = [$argvLiterals];
            try {
              process.chdir(${jsString(workingDir.absolutePath)});
            } catch (e) {
              console.error('bootstrap: chdir failed: ' + e.message);
            }
            await import(${jsString("./$appEntryName")});
        """.trimIndent() + "\n"
    }

    /** Quotes a string so it is safe to embed in generated JavaScript. */
    private fun jsString(value: String): String {
        val sb = StringBuilder("\"")
        for (c in value) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append("\"").toString()
    }

    private const val BOOTSTRAP_NAME = "bootstrap.mjs"
    private const val PAYLOAD_DIR_NAME = "fantastic-decrypt"
}

actual class NodeHandle(private val runtimeRunning: () -> Boolean) {

    actual val isAlive: Boolean
        get() = runtimeRunning()

    actual fun stop() {
        // node-bridge cannot stop and restart the runtime: node::Start is one-shot per
        // process. The runtime goes away when the script exits or the app process dies.
        info("[NodeRunner] stop() requested; embedded Node.js runs until the app process exits")
    }
}
