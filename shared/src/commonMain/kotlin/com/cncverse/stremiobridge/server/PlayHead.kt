package com.cncverse.stremiobridge.server

/**
 * Where in a file the viewer is, told from the connections a player has open: some players read with one long connection, others
 * with many short ones, several at a time, and many leave old connections open that they never read again.
 *
 * A reader is [its position, when it last moved, how many bytes all readers of the file had been given by then, 1 = set aside,
 * where it began].
 * Set aside: the same player has just asked for a place far away. It mostly has closed this connection, which shows only when
 * something is sent on it again.
 */
internal object PlayHead {
    private const val MB = 1024L * 1024
    /** The other connections were given this much since a reader last moved: the player has left it, it only is still open. */
    const val MOVED_ON = 8 * MB
    const val ACTIVE_MS = 60_000L

    fun reader(pos: Long, now: Long, out: Long) = longArrayOf(pos, now, out, 0L, pos)

    /**
     * Whether somebody really plays at [pos]: a connection there was given 8 MB, or the last requests were there ([played]). A look
     * at the index at the end is no reason to delete everything before it as watched.
     */
    fun isPlaying(readers: Collection<LongArray>, pos: Long, played: Long): Boolean =
        played >= 0 && kotlin.math.abs(played - pos) <= 64 * MB || readers.any { it[0] - it[4] >= MOVED_ON && kotlin.math.abs(it[0] - pos) <= 64 * MB }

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

    /**
     * Whether a file is being watched near its end (the last fifth), told from the places asked about every few seconds. Many players
     * read the index at the end of a file before they start: that counted as "80 % watched", and the next episode was looked for
     * while the first one was still trying to begin. So somebody has to stay there for a minute and read on.
     */
    class NearEnd {
        private var since = 0L
        private var from = 0L
        @Synchronized fun reached(pos: Long, total: Long, now: Long): Boolean {
            if (total <= 0 || pos <= 0 || pos >= total || pos < total * 8 / 10) { since = 0L; return false }
            if (since == 0L) { since = now; from = pos; return false }
            // begun in the last hundredth: that is the index, or the credits are already running
            if (from >= total - total / 100) { if (pos < from) from = pos; return false }
            return now - since >= STAY_MS && pos - from >= minOf(4 * MB, total / 100)
        }
        companion object { const val STAY_MS = 60_000L }
    }

    /** Where the last request that belonged to the playback ended. A short read elsewhere (the index at the end) is not playback. */
    class LastPlayed {
        /** -1 = nothing was really played yet. */
        @Volatile var played = -1L; private set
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
