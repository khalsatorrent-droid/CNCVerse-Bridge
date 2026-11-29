package com.cncverse.stremiobridge.state

/** Whether an extension earns its place, for the report card. */
data class Verdict(val label: String, val reason: String, val removable: Boolean, val level: Int)

object Usefulness {
    private const val DAY = 24L * 60 * 60 * 1000
    /** Answers with its links needed before "others always had links too" is believed. */
    const val MIN_ANSWERS = 5

    /**
     * level: 3 needed, 2 useful, 1 not enough data yet, 0 removable. [installedFor] = ms since it was first seen.
     * Asks for titles an extension does not have are not counted against its hit rate, but an extension that never has any
     * title it is asked for is of no use either.
     */
    fun of(st: StreamTracker.Stat?, installedFor: Long): Verdict {
        val total = st?.totalRequests ?: 0
        val noMatch = st?.noMatch ?: 0
        val asked = (total - noMatch).coerceAtLeast(0)
        val ok = st?.successRequests ?: 0
        val pct = if (asked > 0) ok * 100 / asked else 0
        val days = installedFor / DAY
        if (total == 0) return if (days >= 7) Verdict("Unused", "Not asked once in $days days: none of what you watch reaches it", true, 0)
            else Verdict("New", "Not asked yet", false, 1)
        if (asked == 0 && noMatch >= 5) return Verdict("No titles", "Had none of the $noMatch titles it was asked for", true, 0)
        if (asked < 3) return Verdict("New", "Asked only $asked time(s) - not enough to judge", false, 1)
        val st0 = st!!
        if (pct < 10) return Verdict("Dead", "Links only $pct% of the times it had the title", true, 0)
        if (st0.linksFound > 0 && st0.linksShown == 0 && st0.answers == 0 && ok >= 3)
            return Verdict("All hidden", "Finds links, but your stream settings or duplicates remove every one of them", true, 0)
        if (st0.soleSource > 0)
            return Verdict("Needed", "Only source of links ${st0.soleSource} time(s): without it nothing would have played", false, 3)
        if (st0.answers >= MIN_ANSWERS) {
            val dupPct = if (st0.linksFound > 0) st0.linksDuplicate * 100 / st0.linksFound else 0
            if (st0.firstPick == 0) return Verdict("Duplicate",
                "In ${st0.answers} answers other extensions always had links too and its link was never first" +
                    (if (dupPct >= 50) "; $dupPct% of its links were the same as another's" else ""), true, 0)
            if (pct < 35) return Verdict("Weak", "Links $pct% of the time and others always had links too", true, 0)
            return Verdict("Backup", "Others always had links too, but its link was first ${st0.firstPick} time(s)", false, 2)
        }
        if (pct < 35) return Verdict("Weak", "Links only $pct% of the times it had the title", false, 1)
        return Verdict("Useful", "Gives links; not yet seen as the only source", false, 2)
    }
}
