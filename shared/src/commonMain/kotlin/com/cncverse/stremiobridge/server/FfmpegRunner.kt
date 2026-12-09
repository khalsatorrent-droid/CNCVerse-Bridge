package com.cncverse.stremiobridge.server

/**
 * Platform abstraction for running FFmpeg commands.
 * Android: uses bundled ffmpeg-kit
 * Desktop: uses system-installed ffmpeg via ProcessBuilder
 */
expect object FfmpegRunner {
    /** Run an ffmpeg command. Returns true on success. */
    fun execute(vararg args: String): Boolean

    /** Check if FFmpeg is available on this platform */
    fun isAvailable(): Boolean

    /**
     * Returns the path to the ffmpeg binary, or null if unavailable.
     * On Android with ffmpeg-kit, returns the bundled binary path.
     * On desktop, returns "ffmpeg" (relies on PATH).
     * Used by the Node.js decrypt server to invoke ffmpeg for remuxing.
     */
    fun ffmpegPath(): String?
}
