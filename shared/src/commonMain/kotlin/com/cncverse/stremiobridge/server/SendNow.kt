package com.cncverse.stremiobridge.server

import java.io.InputStream
import java.io.OutputStream

/**
 * Copies a stream to a player as it comes in. A plain copyTo leaves the sending to the server, which collects about 1 MB first:
 * seconds of waiting with a slow host, half a minute with music.
 */
internal fun InputStream.sendTo(out: OutputStream) {
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        out.flush()
    }
}
