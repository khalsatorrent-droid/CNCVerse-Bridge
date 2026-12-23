package com.cncverse.stremiobridge.server

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * The turns of one search: [slots] extensions at a time. An extension that is still busy after [SLOW_MS] is waiting for its site, not
 * working: its turn goes to the next one and it carries on next to them, at most [spare] of such at a time. Sites that hang used to
 * keep the good ones behind them in the queue for half a minute.
 */
internal class SearchTurns(private val scope: CoroutineScope, slots: Int, spare: Int) {
    private val turns = Semaphore(slots)
    private val aside = Semaphore(spare)
    private val waiting = AtomicInteger()

    /** Extensions that have not had their turn yet. */
    val queued: Int get() = waiting.get()

    suspend fun <T> withTurn(block: suspend () -> T): T {
        waiting.incrementAndGet()
        try { turns.acquire() } finally { waiting.decrementAndGet() }
        // 0 = has a turn, 1 = moved aside, 2 = finished
        val state = AtomicInteger(0)
        val mover = scope.launch {
            delay(SLOW_MS)
            while (state.get() == 0) {
                if (waiting.get() > 0 && aside.tryAcquire()) {
                    if (state.compareAndSet(0, 1)) turns.release() else aside.release()
                    return@launch
                }
                delay(500)
            }
        }
        try { return block() } finally {
            mover.cancel()
            when (state.getAndSet(2)) { 0 -> turns.release(); 1 -> aside.release() }
        }
    }

    companion object { const val SLOW_MS = 2_000L }
}

/** Marks that an extension has matched the title and is getting its links ([linking]): worth waiting for. */
internal class SearchStage : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SearchStage>
    @Volatile var startedAt = 0L
    @Volatile var linking = false
    @Volatile var done = false
}
