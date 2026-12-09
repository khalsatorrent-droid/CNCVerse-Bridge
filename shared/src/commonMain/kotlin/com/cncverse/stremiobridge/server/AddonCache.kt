package com.cncverse.stremiobridge.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Short-lived cache for addon JSON responses, with in-flight request coalescing.
 *
 * Eclipse fires the same request 3–5 times in a row for a single user action (confirmed in
 * bridge logs: every search query appeared 3× within ~8 seconds, some 5×). Without caching,
 * each repeat hit the upstream API again, which made lookups slow and got responses
 * throttled or truncated by the upstream CDN.
 *
 * Two mechanisms:
 *   - **Coalescing**: concurrent callers for the same key await a single upstream call.
 *   - **TTL cache**: sequential repeats within the TTL reuse the stored result.
 *
 * Failures are never cached — if the loader throws, or returns a result the `cacheable`
 * predicate rejects, the entry is dropped so the next call retries upstream.
 */
object AddonCache {

    /**
     * For search and album metadata: long enough to absorb a client's retry burst, short
     * enough that results stay fresh.
     */
    const val METADATA_TTL_MS = 5 * 60 * 1000L

    /**
     * For stream lookups. Deliberately short: these resolve to signed CDN URLs that carry
     * their own expiry (CyanDL's embed a unix timestamp), so the aim is only to absorb the
     * immediate retry burst, never to hand back a URL that has since expired.
     */
    const val STREAM_TTL_MS = 60 * 1000L

    /** Kept as the default so callers that don't care get metadata behaviour. */
    const val DEFAULT_TTL_MS = METADATA_TTL_MS

    /** Max distinct queries held; oldest are evicted first. */
    private const val MAX_ENTRIES = 200

    private class Entry {
        val deferred: CompletableDeferred<String> = CompletableDeferred()

        @Volatile
        var expiresAt: Long = 0L
    }

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Returns the cached result for [key], or runs [loader] and stores its result.
     *
     * @param cacheable decides whether a successful result is worth storing. The default
     *   rejects payloads carrying an `"error"` field, so a failed upstream call is not
     *   served from cache for the rest of the TTL.
     */
    suspend fun get(
        key: String,
        ttlMillis: Long = DEFAULT_TTL_MS,
        cacheable: (String) -> Boolean = ::isNotErrorPayload,
        loader: suspend () -> String,
    ): String {
        val now = System.currentTimeMillis()
        var owned: Entry? = null

        val entry = mutex.withLock {
            val existing = entries[key]
            // Reuse an entry that is still loading, or that is loaded and unexpired.
            if (existing != null && (!existing.deferred.isCompleted || existing.expiresAt > now)) {
                existing
            } else {
                val fresh = Entry()
                entries.remove(key)
                entries[key] = fresh
                evictOldestIfNeeded()
                owned = fresh
                fresh
            }
        }

        val mine = owned
            ?: return entry.deferred.await()  // someone else is loading or already did

        // We own this entry: do the actual work.
        return try {
            val value = loader()
            if (cacheable(value)) {
                mine.expiresAt = System.currentTimeMillis() + ttlMillis
            } else {
                drop(key, mine)
            }
            mine.deferred.complete(value)
            value
        } catch (e: Throwable) {
            // Covers CancellationException too: the entry is dropped and the exception is
            // handed to every waiter, so none of them is left hanging on this deferred.
            drop(key, mine)
            mine.deferred.completeExceptionally(e)
            throw e
        }
    }

    /** Clears every cached entry. */
    suspend fun clear() = mutex.withLock { entries.clear() }

    private suspend fun drop(key: String, entry: Entry) = mutex.withLock {
        if (entries[key] === entry) entries.remove(key)
    }

    /** Called while [mutex] is held. */
    private fun evictOldestIfNeeded() {
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    /** True unless the payload looks like one of the addons' error responses. */
    private fun isNotErrorPayload(payload: String): Boolean =
        !payload.contains("\"error\"")
}
