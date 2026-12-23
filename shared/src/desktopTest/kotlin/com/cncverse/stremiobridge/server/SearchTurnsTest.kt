package com.cncverse.stremiobridge.server

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class SearchTurnsTest {
    @Test
    fun aSiteThatHangsDoesNotHoldTheQueue() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val turns = SearchTurns(scope, slots = 2, spare = 2)
        val hanging = List(2) { scope.async { turns.withTurn { delay(20_000) } } }
        delay(200)
        val t0 = System.currentTimeMillis()
        List(4) { scope.async { turns.withTurn { delay(50) } } }.awaitAll()
        val took = System.currentTimeMillis() - t0
        assertTrue(took < 5_000, "took $took ms")
        assertEquals(0, turns.queued)
        hanging.forEach { it.cancel() }
    }

    @Test
    fun neverMoreThanSlotsAndSpare() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val turns = SearchTurns(scope, slots = 2, spare = 1)
        val now = AtomicInteger(); val most = AtomicInteger()
        val all = List(6) { scope.async { turns.withTurn { most.accumulateAndGet(now.incrementAndGet(), ::maxOf); delay(3_800); now.decrementAndGet() } } }
        assertTrue(withTimeoutOrNull(20_000) { all.awaitAll(); true } == true)
        assertEquals(3, most.get())
        // every turn was given back: two can still run at once, and a stopped one frees its turn too
        val stopped = scope.async { turns.withTurn { delay(10_000) } }
        delay(100); stopped.cancel(); delay(100)
        assertTrue(withTimeoutOrNull(1_000) { List(2) { scope.async { turns.withTurn { delay(100) } } }.awaitAll(); true } == true)
    }
}
