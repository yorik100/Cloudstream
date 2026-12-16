package com.afterdark.cloudstream

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AfterDarkWebPolicyTest {
    private val movie = PlaybackRequest(1137888, "movie", "L'Homme à la hotte")
    private val show = PlaybackRequest(615, "tv", "Futurama", season = 3, episode = 2)
    private val origin = "https://gostrm.mom"
    private val agent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

    @Test fun exactAgentAndRoutesAreUsedForEveryVisit() {
        assertEquals(agent, AfterDarkWebPolicy.USER_AGENT)
        assertEquals("$origin/watch/movie-1137888", movie.watchUrl(origin))
        assertEquals("$origin/watch/tv-615?s=3&e=2", show.watchUrl(origin))
        for (request in listOf(movie,show,show.copy(season = 0))) {
            val url = request.watchUrl(origin)
            assertEquals(request,AfterDarkWebPolicy.playback(request.encode()))
            assertEquals(url,AfterDarkWebPolicy.playback(url)?.watchUrl(origin))
            assertTrue(AfterDarkWebPolicy.target(url,request))
            assertTrue(AfterDarkWebScript.build(request,true).contains(agent))
        }
        assertTrue(AfterDarkWebScript.build(null,false).contains(agent))
    }

    @Test fun onlyExactOriginAndRequestedEpisodeMatch() {
        assertTrue(AfterDarkWebPolicy.target("$origin/watch/tv-615?e=2&s=3",show))
        for (url in listOf(
            "$origin/watch/tv-615?s=3&e=3", "$origin/watch/tv-615?s=3&e=2&s=4",
            "$origin/watch/tv-615?s=3&e=2&%65=2", "$origin/watch/tv-615?s=3",
            "$origin/watch/tv-615", "$origin/watch/tv-616?s=3&e=2",
            "https://gostrm.mom.example/watch/tv-615?s=3&e=2",
            "https://gostrm.mom:8443/watch/tv-615?s=3&e=2",
            "https://u@gostrm.mom/watch/tv-615?s=3&e=2"
        )) assertFalse(url, AfterDarkWebPolicy.target(url, show))
        assertFalse(AfterDarkWebPolicy.target("$origin/watch/movie-1137888?s=3",movie))
        assertNull(AfterDarkWebPolicy.playback("$origin/watch/tv-615"))
        assertNull(AfterDarkWebPolicy.playback("$origin/watch/tv-615?s=3&e=0"))
        assertNull(AfterDarkWebPolicy.playback("https://bad.example/watch/movie-1137888"))
        assertNull(AfterDarkWebPolicy.playback(show.copy(season = null).encode()))
    }

    @Test fun ignoreUnsafeLinksAdsAndNonMedia() {
        for (url in listOf(
            "http://cdn.example/movie.mp4","https://127.0.0.1/x.mp4","https://localhost/a.mpd",
            "https://user:pass@cdn.example/b.m3u8","https://cdn.internal/a.mp4","file:///tmp/file.mp4",
            "https://cdn.example/a.ts","https://cdn.example/segment12.mp4","https://cdn.example/init.mp4",
            "https://ads.example/preroll.mp4","https://cdn.example/preview/one.m3u8",
            "https://cdn.example/a.js?fake=.mp4", "blob:https://gostrm.mom/demo",
            "$origin/watch/movie-1137888","$origin/api/streams?type=movie&tmdb=1137888"
        )) assertNull(url, AfterDarkWebPolicy.observed(url,movie))
        assertNotNull(AfterDarkWebPolicy.observed("https://cdn.example/opaque",movie,fromVideo = true))
    }

    @Test fun preserveSignedUrlAndIsolateTheWebViewSession() {
        val link = "https://cdn.example/MASTER.M3U8?sig=a%2Bb&expires=100"
        val headers = mapOf(
            "Cookie" to "test=1", "AUTHORIZATION" to "Bearer test", "X-Play-Grant" to "test",
            "Range" to "bytes=0-", "User-Agent" to "wrong", "Referer" to show.watchUrl(origin),
            "Origin" to origin
        )
        val source = requireNotNull(AfterDarkWebPolicy.observed(link,show,headers))
        assertEquals(link,source.url)
        assertEquals("m3u8",source.type)
        assertEquals(mapOf("User-Agent" to agent,"Origin" to origin),source.headers)
        assertEquals(show.watchUrl(origin),source.referer)
        assertEquals("mpd",AfterDarkWebPolicy.observed("https://cdn.example/video.mpd",movie)?.type)
    }

    @Test fun metadataLanguagesAndSubtitlesSurviveFiltering() {
        val body = """
            {"source":"Alpha","streams":[{"name":"Test","url":"/media/one.mp4","headers":{"Cookie":"bad"},"type":"mp4","language":"vf","subtitles":[{"label":"fr","url":"/subtitle.vtt","headers":{"Authorization":"bad"}}]}]}
            {"source":"Beta","streams":[{"url":"https://player.example/embed/xyz","language":"vostfr","type":"embed"},{"url":"https://ads.example/banner.mp4","type":"mp4"}]}
        """.trimIndent()
        val sources = AfterDarkWebPolicy.fromStreams(body, show)
        assertEquals(listOf("VF","VOSTFR"), sources.map { it.language })
        assertEquals("$origin/media/one.mp4",sources.first().url)
        assertEquals("$origin/subtitle.vtt",sources.first().subtitles.single().url)
        assertEquals(mapOf("User-Agent" to agent),sources.first().headers)
        assertEquals(mapOf("User-Agent" to agent),sources.first().subtitles.single().headers)
        assertTrue(AfterDarkSourcePolicy.isEmbed(sources.last()))
    }

    @Test fun failedWatchCanInvalidateTheSuccessfulValidation() = runBlocking {
        val home = AfterDarkHomeRequests<String, String>(ttlMs = 600_000L)
        assertEquals("ok", home.get(origin) { "ok" })
        assertEquals("ok", home.get(origin) { error("duplicate") })
        home.invalidate(origin)
        assertEquals("fresh", home.get(origin) { "fresh" })
    }
}
