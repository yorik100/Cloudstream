package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkGuestEmbedRouteTest {
    @Test fun movieRouteMatchesTvApkEmbedConversion() {
        val request = PlaybackRequest(771, "movie", "Test")
        assertEquals("/api/films?id=771&idType=tmdb", AfterDarkTvEmbeddedSources.publicEmbedPath(request))
        assertEquals(AfterDarkEmbedApiProtocol.moviezCataloguePath("https://gostrm.mom/embed/movie-771"),
            AfterDarkTvEmbeddedSources.publicEmbedPath(request))
    }

    @Test fun requestedEpisodeAndSpecialsAreNotChanged() {
        val request = PlaybackRequest(615, "tv", "Test", season = 3, episode = 2)
        assertEquals("/api/series?id=615&idType=tmdb&sa=3&epi=2",
            AfterDarkTvEmbeddedSources.publicEmbedPath(request))
        val special = PlaybackRequest(615, "tv", "Test", season = 0, episode = 1)
        assertEquals("/api/series?id=615&idType=tmdb&sa=0&epi=1",
            AfterDarkTvEmbeddedSources.publicEmbedPath(special))
    }

    @Test fun unsafeTmdbIdsCannotConstructPublicRoute() {
        assertTrue(runCatching { AfterDarkTvEmbeddedSources.publicEmbedPath(
            PlaybackRequest(0, "movie", "Bad")) }.isFailure)
    }

    @Test fun protocolAcceptsNetworkPathOnlyForPublicHttps() {
        assertEquals("https://cdn.example/film.m3u8",
            AfterDarkEmbedApiProtocol.safeUrl("//cdn.example/film.m3u8", "https://gostrm.mom"))
        assertNull(AfterDarkEmbedApiProtocol.safeUrl("//127.0.0.1/a.m3u8", "https://gostrm.mom"))
    }
}
