package com.afterdark.cloudstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AfterDarkEmbeddedTorTest {
    @Test
    fun torIsPermittedOnlyForExplicitPublishedHttpsOrigins() {
        AfterDarkEmbeddedTor.allowOrigin("https://gostrm.mom")
        assertTrue(AfterDarkEmbeddedTor.permits("https://gostrm.mom/api/explore/films"))
        assertFalse(AfterDarkEmbeddedTor.permits("http://gostrm.mom/"))
        assertFalse(AfterDarkEmbeddedTor.permits("https://gostrm.mom:8443/"))
        assertFalse(AfterDarkEmbeddedTor.permits("https://evil.example/"))
        assertFalse(AfterDarkEmbeddedTor.permits("https://gostrm.mom.evil.example/"))
        assertFalse(AfterDarkEmbeddedTor.permits("https://user:pass@gostrm.mom/"))
        assertFalse(AfterDarkEmbeddedTor.permits("https://api.themoviedb.org/3/movie"))
        AfterDarkEmbeddedTor.resetRouting()
    }

    @Test
    fun groupSequenceDoesNotWrapOrResetAcrossRetries() {
        val routes = AfterDarkTorRouteState()
        val groups = (1..6).flatMap {
            routes.reset()
            (1..30).map { routes.allocate() }
        }
        assertEquals((1L..180L).toList(), groups)
    }

    @Test
    fun preferenceIsHostSpecificAndInvalidationDoesNotResurrectOldGroup() {
        val routes = AfterDarkTorRouteState()
        val host = "gostrm.mom"
        val group = routes.allocate()
        routes.remember(host, group, routes.snapshot(host))
        val snapshot = routes.snapshot(host)
        assertEquals(group, snapshot.preferredGroup)
        assertNull(routes.snapshot("other.example").preferredGroup)
        routes.forget(host, group, snapshot)
        routes.remember(host, group, snapshot)
        assertNull(routes.snapshot(host).preferredGroup)
    }

    @Test
    fun resetDiscardsInFlightPreferenceButKeepsSequence() {
        val routes = AfterDarkTorRouteState()
        val host = "gostrm.mom"
        val snapshot = routes.snapshot(host)
        val first = routes.allocate()
        routes.reset()
        routes.remember(host, first, snapshot)
        assertNull(routes.snapshot(host).preferredGroup)
        val next = routes.allocate()
        assertTrue(next > first)
        routes.remember(host, next, routes.snapshot(host))
        assertEquals(next, routes.snapshot(host).preferredGroup)
    }
}
