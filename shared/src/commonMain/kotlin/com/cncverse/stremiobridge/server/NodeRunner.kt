package com.cncverse.stremiobridge.server

import java.io.File

/**
 * Platform abstraction for running Node.js scripts.
 * Android: uses embedded node-bridge (libnode.so bundled in APK)
 * Desktop: uses system-installed Node.js via ProcessBuilder
 */
expect object NodeRunner {
    /**
     * Start a Node.js script in the background.
     * @param scriptFile the .mjs/.js file to run
     * @param args additional CLI arguments
     * @param workingDir working directory for the process
     * @param onOutput callback for stdout/stderr lines
     * @return a handle to stop the running script
     */
    fun start(
        scriptFile: File,
        args: List<String>,
        workingDir: File,
        onOutput: (String) -> Unit
    ): NodeHandle

    /** Check if Node.js is available on this platform */
    fun isAvailable(): Boolean
}

/** Handle to a running Node.js instance */
expect class NodeHandle {
    /** Whether the Node.js process/thread is still running */
    val isAlive: Boolean
    /** Stop the Node.js instance */
    fun stop()
}
