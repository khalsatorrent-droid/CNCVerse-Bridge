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

    /**
     * Whether [execute] can run ffmpeg at all. True when ffmpeg-kit is bundled, which is
     * the normal case on Android.
     *
     * This is a different question from [ffmpegPath], which asks for an executable another
     * process could invoke and is always null here. The two used to be conflated, so the
     * log reported "ffmpeg=ffmpeg (available)" on a device that had no runnable ffmpeg
     * binary whatsoever.
     */
    actual fun isAvailable(): Boolean = isFfmpegKitAvailable()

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

    /**
     * Always null on Android.
     *
     * ffmpeg-kit is a JNI wrapper: it compiles FFmpeg as a shared library and runs it
     * in-process through a Java API. It does **not** ship a standalone `ffmpeg`
     * executable, so there is no path for another process to exec — which is why the
     * previous attempt at `FFmpegKitConfig.getFFmpegPath()` threw NoSuchMethodException.
     * Android has no system ffmpeg either, so claiming "ffmpeg" here just handed the
     * decrypt server a command that fails with ENOENT.
     *
     * Remuxing on Android therefore has to go through [execute], not through a path.
     */
    actual fun ffmpegPath(): String? = null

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
