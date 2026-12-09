package com.cncverse.stremiobridge.server

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

actual object NodeRunner {
    actual fun start(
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
        // Read output in background
        Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        onOutput(line!!)
                    }
                }
            } catch (_: Exception) {}
        }, "node-output-reader").apply { isDaemon = true; start() }
        return NodeHandle(process)
    }

    actual fun isAvailable(): Boolean {
        return try {
            val p = ProcessBuilder("node", "--version").start()
            p.waitFor(5, TimeUnit.SECONDS)
            p.exitValue() == 0
        } catch (_: Exception) { false }
    }

    actual fun payloadDir(): File =
        File(System.getProperty("java.io.tmpdir"), "fantastic-decrypt").apply { mkdirs() }
}

actual class NodeHandle(private val process: Process) {
    actual val isAlive: Boolean get() = process.isAlive
    actual fun stop() {
        try {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        } catch (_: Exception) {}
    }
}
