package com.cncverse.stremiobridge.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException

/**
 * The answer to this request, without holding up the caller. When the caller is cancelled meanwhile (the player hung up, the server
 * stopped) the request is ended too, and an answer that still arrives is closed. `withContext(IO) { execute() }` did neither: it
 * waited for the host to the end, and then dropped the open answer - its connection was never given back.
 */
internal suspend fun okhttp3.Call.answer(): okhttp3.Response = suspendCancellableCoroutine { waiting ->
    waiting.invokeOnCancellation { runCatching { cancel() } }
    Dispatchers.IO.asExecutor().execute {
        val r = try { execute() } catch (t: Throwable) {
            if (waiting.isActive) waiting.resumeWithException(t)
            return@execute
        }
        waiting.resume(r) { _, late, _ -> late.close() }
    }
}
