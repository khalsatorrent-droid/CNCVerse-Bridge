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

    /**
     * Whether to answer now. [searchedMs]: how long the extensions have been searching, [withLinks]: how many of them have given a
     * link, [quietMs]: how long ago the last new link came.
     *
     * Links arrive one by one, so "4 extensions have links" alone is true when each has given its first one: the answer went out
     * with 22 links while the same extensions handed over 289 in the seconds after it. The flow has to pause as well.
     */
    fun answerNow(searchedMs: Long, withLinks: Int, quietMs: Long): Boolean = when {
        withLinks <= 0 -> false
        searchedMs >= FULL_MS -> true
        quietMs < QUIET_MS -> false
        searchedMs >= 15_000L -> withLinks >= 2
        searchedMs >= 8_000L -> withLinks >= 4
        else -> false
    }

    private fun keyOf(s: StremioStream): String? = s.url ?: s.infoHash ?: s.externalUrl

    /** The links of [live] that are not in [listed], each once. */
    fun newSince(listed: List<StremioStream>, live: List<StremioStream>): List<StremioStream> {
        val have = listed.mapNotNullTo(HashSet()) { keyOf(it) }
        return live.filter { s -> keyOf(s)?.let { have.add(it) } ?: false }
    }
}
