package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioStream

/**
 * When a movie / series search answers although extensions are still searching, and which links that answer carries.
 * (Anime keeps its own, earlier rule.)
 */
internal object AnswerTiming {
    /** No new link for this long: the extensions that are fast have handed over what they have. */
    const val QUIET_MS = 2_500L
    /** Something was found and this much time has passed: answer, also while links keep coming. */
    const val FULL_MS = 22_000L
    /** So many links are enough after this long, although more keep coming (263 links of 7 extensions had to wait for the 22 s). */
    const val PLENTY = 150
    const val PLENTY_MS = 15_000L

    /**
     * Whether to answer now. [searchedMs]: how long the extensions have been searching, [withLinks]: how many of them have given a
     * link, [quietMs]: how long ago the last new link came.
     *
     * Links arrive one by one, so "4 extensions have links" alone is true when each has given its first one: the answer went out
     * with 22 links while the same extensions handed over 289 in the seconds after it. The flow has to pause as well.
     */
    fun answerNow(searchedMs: Long, withLinks: Int, quietMs: Long, links: Int = 0): Boolean = when {
        withLinks <= 0 -> false
        searchedMs >= FULL_MS -> true
        // plenty to choose from, from several extensions: what else comes joins the list afterwards
        searchedMs >= PLENTY_MS && links >= PLENTY && withLinks >= 5 -> true
        quietMs < QUIET_MS -> false
        searchedMs >= 15_000L -> withLinks >= 2
        searchedMs >= 8_000L -> withLinks >= 4
        else -> false
    }

    /**
     * Nothing worth waiting for is left: every extension has had its turn, none that matched the title is still handing over links,
     * and the others have been searching for a while without a match. What they still find joins the list afterwards.
     */
    fun nothingPromisingLeft(searchedMs: Long, withLinks: Int, quietMs: Long, queued: Int, linking: Int, youngestSearchMs: Long): Boolean =
        queued == 0 && linking == 0 && when {
            withLinks >= 3 -> searchedMs >= 3_000L && quietMs >= 1_000L && youngestSearchMs >= 6_000L
            // only one or two have the title: the slow ones get longer, their links count for more
            withLinks >= 1 -> searchedMs >= 12_000L && quietMs >= 2_500L && youngestSearchMs >= 9_000L
            else -> false
        }

    /**
     * "Show results once, after all extensions answered": whether the extensions still busy are only sites that hang. Every extension
     * has had its turn, the ones that have the title have handed over their links, and the others have been looking for it for
     * [HANGING_MS] without a match. Without this the list came at the 32 s limit nearly every time, although nothing was added to it
     * for the last ten to twenty seconds: in a long list of extensions there is always one whose site does not answer.
     */
    fun onlyHangingLeft(withLinks: Int, quietMs: Long, queued: Int, linking: Int, youngestSearchMs: Long): Boolean =
        withLinks > 0 && queued == 0 && linking == 0 && quietMs >= QUIET_MS && youngestSearchMs >= HANGING_MS
    const val HANGING_MS = 10_000L

    /** Anime: from 8 s on once the flow pauses, at 16 s in any case (it used to be 4 s after the first link, with a few of the links). */
    fun answerAnime(searchedMs: Long, withLinks: Int, sinceFirstMs: Long, quietMs: Long): Boolean = when {
        withLinks <= 0 || sinceFirstMs < 3_000L -> false
        searchedMs >= 16_000L -> true
        searchedMs >= 12_000L -> quietMs >= 1_500L
        searchedMs >= 8_000L -> quietMs >= QUIET_MS || (withLinks >= 6 && quietMs >= 1_200L)
        else -> false
    }

    private fun keyOf(s: StremioStream): String? = s.url ?: s.infoHash ?: s.externalUrl

    /** The links of [live] that are not in [listed], each once. */
    fun newSince(listed: List<StremioStream>, live: List<StremioStream>): List<StremioStream> {
        val have = listed.mapNotNullTo(HashSet()) { keyOf(it) }
        return live.filter { s -> keyOf(s)?.let { have.add(it) } ?: false }
    }
}
