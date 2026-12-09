package com.cncverse.stremiobridge.server

import java.util.concurrent.TimeUnit

actual object FfmpegRunner {
    actual fun execute(vararg args: String): Boolean {
        return try {
            val cmd = mutableListOf("ffmpeg")
            cmd.addAll(args)
            val p = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            p.waitFor(60, TimeUnit.SECONDS)
            p.exitValue() == 0
        } catch (_: Exception) { false }
    }

    actual fun isAvailable(): Boolean {
        return try {
            val p = ProcessBuilder("ffmpeg", "-version").start()
            p.waitFor(5, TimeUnit.SECONDS)
            p.exitValue() == 0
        } catch (_: Exception) { false }
    }

    actual fun ffmpegPath(): String? {
        return if (isAvailable()) "ffmpeg" else null
    }
}
