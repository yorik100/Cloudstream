package com.flemmix.cloudstream

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Nonblocking native HTTP work queue. Calling enqueue NEVER waits for a slot.
 * The fiche WebView can continue resolving and clicking other reader buttons
 * while at most [maxConcurrent] native extractors work on Dispatchers.IO.
 * All tasks are children of loadLinks and are cancelled with that request.
 */
internal class FlemmixParallelNative(
    private val scope: CoroutineScope,
    maxConcurrent: Int = 3,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onError: (Throwable) -> Unit = {},
) {
    private val slots = Semaphore(maxConcurrent.coerceAtLeast(1))
    private val keys = ConcurrentHashMap.newKeySet<String>()
    private val jobs = CopyOnWriteArrayList<Job>()
    private val queuedCount = AtomicInteger(0)
    private val finishedCount = AtomicInteger(0)

    val queued: Int get() = queuedCount.get()
    val finished: Int get() = finishedCount.get()

    fun enqueue(identity: String, work: suspend () -> Unit): Boolean {
        if (identity.isBlank() || !keys.add(identity)) return false
        queuedCount.incrementAndGet()
        jobs += scope.launch(dispatcher) {
            try {
                slots.withPermit { work() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A failed extractor must never cancel the fiche collector or
                // other native jobs through structured concurrency.
                runCatching { onError(error) }
            } catch (error: LinkageError) {
                runCatching { onError(error) }
            } finally {
                finishedCount.incrementAndGet()
            }
        }
        return true
    }

    suspend fun await(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        jobs.toList().joinAll()
        true
    } ?: false

    fun cancel() = jobs.forEach { if (it.isActive) it.cancel() }
}
