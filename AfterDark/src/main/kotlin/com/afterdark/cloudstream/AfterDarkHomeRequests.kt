package com.afterdark.cloudstream

import kotlinx.coroutines.CompletableDeferred

/** Coalesce identical home requests, and retain only successful results briefly. */
internal class AfterDarkHomeRequests<K : Any, V : Any>(
    private val ttlMs: Long = 120_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Cached<V>(val value: V, val atMs: Long)
    private val lock = Any()
    private val cached = mutableMapOf<K, Cached<V>>()
    private val inFlight = mutableMapOf<K, CompletableDeferred<V>>()

    fun invalidate(key: K) {
        synchronized(lock) { cached.remove(key) }
    }

    suspend fun get(
        key: K,
        cacheIf: (V) -> Boolean = { true },
        load: suspend () -> V,
    ): V {
        val (request, leader) = synchronized(lock) {
            val now = nowMs()
            cached.entries.removeAll { now - it.value.atMs >= ttlMs }
            cached[key]?.let { return it.value }
            val existing = inFlight[key]
            if (existing != null) existing to false
            else CompletableDeferred<V>().also { inFlight[key] = it } to true
        }
        if (!leader) return request.await()

        // The initiating caller owns the work; do not launch an orphaned request.
        // Waiting callers can cancel independently without cancelling the leader.
        try {
            val value = load()
            synchronized(lock) {
                if (cacheIf(value)) cached[key] = Cached(value, nowMs())
                inFlight.remove(key)
            }
            request.complete(value)
            return value
        } catch (error: Throwable) {
            synchronized(lock) {
                inFlight.remove(key)
            }
            request.completeExceptionally(error)
            throw error
        }
    }
}
