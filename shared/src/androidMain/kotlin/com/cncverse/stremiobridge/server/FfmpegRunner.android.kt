package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.ServerState.info
import com.cncverse.stremiobridge.state.ServerState.error

/**
 * Android implementation: uses bundled ffmpeg-kit (dev.ffmpegkit-maintained:ffmpeg-kit-free).
 * Falls back to system ffmpeg if ffmpeg-kit is unavailable.
 */
actual object FfmpegRunner {
    actual fun execute(vararg args: String): Boolean {
        // Try ffmpeg-kit first
        if (tryFfmpegKit(args)) return true
        // Fall back to system ffmpeg
        return trySystemFfmpeg(args)
    }

    actual fun isAvailable(): Boolean {
        if (isFfmpegKitAvailable()) return true
        return try {
            val p = ProcessBuilder("ffmpeg", "-version").start()
            p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            p.exitValue() == 0
        } catch (_: Exception) { false }
    }

    private fun isFfmpegKitAvailable(): Boolean {
        return try {
            Class.forName("com.arthenica.ffmpegkit.FFmpegKit")
            true
        } catch (_: ClassNotFoundException) { false }
    }

    private fun tryFfmpegKit(args: Array<out String>): Boolean {
        if (!isFfmpegKitAvailable()) return false
        return try {
            info("[FfmpegRunner] Using bundled ffmpeg-kit")
            val cmdStr = args.joinToString(" ") { if (it.contains(" ")) "\"$it\"" else it }
            // Use reflection to call FFmpegKit.execute(String)
            val ffmpegKitClass = Class.forName("com.arthenica.ffmpegkit.FFmpegKit")
            val executeMethod = ffmpegKitClass.getMethod("execute", String::class.java)
            val session = executeMethod.invoke(null, cmdStr)
            // Check return code: session.getReturnCode().isValueSuccess()
            val getReturnCode = session.javaClass.getMethod("getReturnCode")
            val returnCode = getReturnCode.invoke(session)
            val isSuccess = returnCode.javaClass.getMethod("isValueSuccess")
            isSuccess.invoke(returnCode) as Boolean
        } catch (e: Exception) {
            error("[FfmpegRunner] ffmpeg-kit failed: ${e.message}")
            false
        }
    }

    actual fun ffmpegPath(): String? {
        // ffmpeg-kit bundles the ffmpeg binary in the app's native lib dir
        if (isFfmpegKitAvailable()) {
            try {
                // FFmpegKitConfig.getFFmpegPath() returns the bundled binary path
                val configClass = Class.forName("com.arthenica.ffmpegkit.FFmpegKitConfig")
                val getPath = configClass.getMethod("getFFmpegPath")
                val path = getPath.invoke(null) as? String
                if (path != null) {
                    info("[FfmpegRunner] ffmpeg binary path: $path")
                    return path
                }
            } catch (e: Exception) {
                error("[FfmpegRunner] failed to get ffmpeg path from ffmpeg-kit: ${e.message}")
            }
        }
        // Fall back to system ffmpeg
        return if (isAvailable()) "ffmpeg" else null
    }

    private fun trySystemFfmpeg(args: Array<out String>): Boolean {
        return try {
            val cmd = mutableListOf("ffmpeg")
            cmd.addAll(args)
            val p = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)
            p.exitValue() == 0
        } catch (_: Exception) { false }
    }
}
