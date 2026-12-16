package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkEmbedApiProtocolTest {
    @Test fun resolvesFilecodeFromPublicEmbedPath() {
        assertEquals("abc123", AfterDarkEmbedApiProtocol.fileCode("https://video.example/e/abc123"))
        assertEquals("abc123", AfterDarkEmbedApiProtocol.fileCode("https://video.example/embed-abc123.html"))
        assertNull(AfterDarkEmbedApiProtocol.fileCode("https://video.example/not-embed/abc123"))
    }

    @Test fun derivesMoviezJsonEndpointOnSameHost() {
        assertEquals("/api/films?id=771&idType=tmdb",
            AfterDarkEmbedApiProtocol.moviezCataloguePath("https://video.example/embed/movie-771"))
        assertEquals("/api/series?id=1399&idType=tmdb&sa=2&epi=3",
            AfterDarkEmbedApiProtocol.moviezCataloguePath("https://video.example/embed/serie-1399?sa=2&epi=3"))
        assertNull(AfterDarkEmbedApiProtocol.moviezCataloguePath("https://video.example/elsewhere/movie-771"))
    }

    @Test fun blocksLocalAndUnsafeMediaAddresses() {
        assertNull(AfterDarkEmbedApiProtocol.safeUrl("http://video.example/a.m3u8", "https://example.com"))
        assertNull(AfterDarkEmbedApiProtocol.safeUrl("https://127.0.0.1/a.m3u8", "https://example.com"))
        assertNull(AfterDarkEmbedApiProtocol.safeUrl("https://localhost/a.m3u8", "https://example.com"))
        assertNull(AfterDarkEmbedApiProtocol.safeUrl("title of an episode", "https://example.com"))
        assertEquals("https://video.example/a.m3u8",
            AfterDarkEmbedApiProtocol.safeUrl("https://video.example/a.m3u8", "https://example.com"))
    }

    @Test fun followsNestedPublicGuestSourceGroups() {
        val json = """{"links":{"vf":[{"name":"Serveur VF","url":"https://player.example/embed/movie-771"}],"vostfr":[{"name":"VO","url":"//cdn.example/movie.m3u8"}]}}"""
        val sources = AfterDarkEmbedApiProtocol.parse(json, "https://api.gstrm.mom", PlaybackRequest(771, "movie", "Film"))
        assertEquals(2, sources.size)
        assertTrue(sources.any { it.url == "https://player.example/embed/movie-771" })
        assertTrue(sources.any { it.url == "https://cdn.example/movie.m3u8" })
    }

    @Test fun forwardsOnlySameOriginServerIssuedPlaybackGrant() {
        val token = "server-issued-guest-token-123"
        val json = """{"streams":[{"url":"https://api.gstrm.mom/api/stream/demo.m3u8","headers":{"X-Play-Grant":"$token"}},{"url":"https://external.example/movie.m3u8","headers":{"X-Play-Grant":"$token"}}]}"""
        val sources = AfterDarkEmbedApiProtocol.parse(json, "https://api.gstrm.mom")
        assertEquals(2, sources.size)
        assertEquals(token, sources.first { it.url.startsWith("https://api.gstrm.mom/") }.headers["X-Play-Grant"])
        assertTrue(sources.first { it.url.startsWith("https://external.example/") }.headers.keys.none { it.equals("X-Play-Grant", true) })
    }
}
