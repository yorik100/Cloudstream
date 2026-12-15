package com.afterdark.cloudstream

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AfterDarkHomeRequestsTest {
    @Test fun identicalRequestsShareOneLoadAndCacheExpires() = runBlocking {
        var now = 0L
        var calls = 0
        val home = AfterDarkHomeRequests<String, String>(nowMs = { now })
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            home.get("films") { calls++; release.await(); "films" }
        }
        val duplicates = List(12) {
            async(start = CoroutineStart.UNDISPATCHED) { home.get("films") { error("duplicate") } }
        }
        // The other section does not wait behind the films request.
        assertEquals("series", home.get("series") { calls++; "series" })
        assertEquals(2, calls)
        release.complete(Unit)
        assertEquals("films", first.await())
        duplicates.forEach { assertEquals("films", it.await()) }
        now = 119_999L
        assertEquals("films", home.get("films") { error("cache miss") })
        now = 120_000L
        assertEquals("fresh", home.get("films") { calls++; "fresh" })
        assertEquals(3, calls)
    }

    @Test fun failuresAndRejectedResultsAreNotCached() = runBlocking {
        val home = AfterDarkHomeRequests<String, String>()
        assertTrue(runCatching { home.get("films") { error("failed") } }.isFailure)
        assertEquals("old origin", home.get("films", cacheIf = { false }) { "old origin" })
        assertEquals("fresh", home.get("films") { "fresh" })
        assertEquals("different origin", home.get("other/films") { "different origin" })
    }

    @Test fun cancellingFollowerDoesNotCancelLeader() = runBlocking {
        val home = AfterDarkHomeRequests<String, String>()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            home.get("films") { release.await(); "ok" }
        }
        val follower = async(start = CoroutineStart.UNDISPATCHED) {
            home.get("films") { error("duplicate") }
        }
        follower.cancel()
        release.complete(Unit)
        assertEquals("ok", first.await())
        assertEquals("ok", home.get("films") { error("cache miss") })
    }
}
