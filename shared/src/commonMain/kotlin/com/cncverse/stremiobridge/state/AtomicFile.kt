package com.cncverse.stremiobridge.state

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Saves [text] so that the file always holds either the old text or the new one.
 *
 * `writeText` empties the file first and then fills it. Android closes this app whenever it likes (and a crash or a flat battery
 * does the same): closed in between, the file was left empty or cut off, it could not be read at the next start, and what it
 * held - the installed extensions, the stream settings, the profiles - silently went back to nothing. Here the text goes to a
 * file of its own first and takes the real file's place in one step.
 */
fun File.writeTextAtomic(text: String) {
    // a name of its own: two saves at the same moment must not write into one temporary file
    val tmp = File(parentFile, "$name.${System.nanoTime()}.tmp")
    try {
        tmp.writeText(text)
        replaceWith(tmp)
    } finally {
        if (tmp.exists()) runCatching { tmp.delete() }
    }
}

/**
 * [tmp] takes this file's place in one step. Android and Linux do that with a plain rename. `java.nio.file` is only the second
 * choice (Windows, where a rename does not replace a file): Android 6 and 7 do not have it at all, and every save there - the
 * settings, the installed extensions, the downloads - ended with "class not found".
 */
fun File.replaceWith(tmp: File) {
    if (tmp.renameTo(this)) return
    val moved = runCatching { NioMove.move(tmp, this) }
    if (moved.isSuccess) return
    if (moved.exceptionOrNull() !is LinkageError) moved.getOrThrow()
    tmp.copyTo(this, overwrite = true)
    tmp.delete()
}

/** (a class of its own, so that it is only looked at when it is needed) */
private object NioMove {
    fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
