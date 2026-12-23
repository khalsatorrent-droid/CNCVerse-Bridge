package com.cncverse.stremiobridge.server

/**
 * Where in a file the viewer is, told from the connections a player has open: some players read with one long connection, others
 * with many short ones, several at a time, and many leave old connections open that they never read again.
 *
 * A reader is [its position, when it last moved, how many bytes all readers of the file had been given by then, 1 = set aside].
 * Set aside: the same player has just asked for a place far away. It mostly has closed this connection, which shows only when
 * something is sent on it again.
 */
internal object PlayHead {
    private const val MB = 1024L * 1024
    /** The other connections were given this much since a reader last moved: the player has left it, it only is still open. */
    const val MOVED_ON = 8 * MB
    const val ACTIVE_MS = 60_000L

    fun reader(pos: Long, now: Long, out: Long) = longArrayOf(pos, now, out, 0L)

    fun isLeft(r: LongArray, out: Long): Boolean = out - r[2] > MOVED_ON

    /**
     * The lowest position a player is reading at. A paused player does not read, but its connection stays open: that position
     * counts too, as long as the player was not given anything much elsewhere. Between two short requests nothing is being read:
     * then it is where the last one of them ended ([lastPlayed]) - not the oldest connection that happens to be open still.
     */
    fun position(readers: Collection<LongArray>, out: Long, now: Long, lastPlayed: Long, lastRead: Long, countAside: Boolean = false): Long {
        var low = Long.MAX_VALUE
        var open = Long.MAX_VALUE
        // (only while there is another one to look after)
        val skipAside = !countAside && readers.any { it[3] == 0L && !isLeft(it, out) }
        for (r in readers) {
            if (isLeft(r, out) || skipAside && r[3] != 0L) continue
            if (r[0] < open) open = r[0]
            if (now - r[1] < ACTIVE_MS && r[0] < low) low = r[0]
        }
        return if (low != Long.MAX_VALUE) low else if (open != Long.MAX_VALUE) open else if (lastPlayed >= 0) lastPlayed else lastRead
    }

    /** Where the last request that belonged to the playback ended. A short read elsewhere (the index at the end) is not playback. */
    class LastPlayed {
        @Volatile private var played = -1L
        @Volatile private var lowest = -1L
        /**
         * Before anything was really played: the lowest place looked at, never the index at the end - everything before that would
         * count as watched and be deleted. -1 = no request has ended yet.
         */
        val at: Long get() = if (played >= 0) played else lowest
        private var otherAt = -1L
        private var otherBytes = 0L

        /** A connection that was given [from, to) has ended. */
        @Synchronized fun ended(from: Long, to: Long) {
            if (to <= from) return
            if (lowest < 0 || to < lowest) lowest = to
            if (played >= 0 && near(from, played)) { played = to; otherBytes = 0L; otherAt = -1L; return }
            otherBytes = (if (otherAt >= 0 && near(from, otherAt)) otherBytes else 0L) + (to - from)
            otherAt = to
            if (otherBytes >= 4 * MB) { played = to; otherBytes = 0L; otherAt = -1L }
        }

        private fun near(a: Long, b: Long) = kotlin.math.abs(a - b) <= 64 * MB
    }
}
