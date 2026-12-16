package com.afterdark.cloudstream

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
}
