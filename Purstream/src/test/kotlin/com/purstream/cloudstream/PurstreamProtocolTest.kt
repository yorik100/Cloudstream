package com.purstream.cloudstream

import com.purstream.cloudstream.PurstreamDomainResolver as Domain
import com.purstream.cloudstream.PurstreamProtocol as Site
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PurstreamProtocolTest {
    private val film = Site.Ref(16991, false)
    private val series = Site.Ref(3757, true)
    private val movieJson = """{"id":16991,"type":"movie","title":"The Uprising","release_date":"2026-09-10"}"""
    private val tvJson = """{"id":3757,"type":"tv","title":"Futurama","releaseDate":"1999 - 2026"}"""

    @Test fun filmLink() {
        val path = "/movie/16991-the-uprising"
        assertEquals(path, film.detailPath("The Uprising"))
        assertEquals(film, Site.ref(Domain.DEFAULT + path))
        val expected = "/watch/eyJ0eXBlIjoibW92aWUiLCJpZCI6MTY5OTF9"
        assertEquals(expected, Site.Watch(film).path())
        assertEquals("/stream/16991", Site.watch(Domain.DEFAULT + expected)?.streamPath())
    }

    @Test fun episodeLinkAfterDomainChange() {
        val path = "/serie/3757-futurama"
        assertEquals(path, series.detailPath("Futurama"))
        assertEquals(series, Site.ref("https://purstream.example$path?ref=abc"))
        val expected = "/watch/eyJ0eXBlIjoidHYiLCJpZCI6Mzc1Nywic2Vhc29uIjoxLCJlcGlzb2RlIjoxfQ%3D%3D"
        assertEquals(expected, Site.Watch(series, 1, 1).path())
        val watch = Site.watch("https://purstream.example$expected")
        assertEquals("/stream/3757/episode?season=1&episode=1", watch?.streamPath())
        assertEquals(watch, Site.watch(expected.replace("%3D", "=")))
    }

    @Test fun rejectInvalidLinks() {
        assertNull(Site.ref("/serie/0"))
        assertNull(Site.ref("/unknown/42"))
        assertNull(Site.watch("/watch/abc"))
        assertNull(Site.watch("/movie/16991"))
        assertThrows(IllegalArgumentException::class.java) { Site.Watch(series, 1, 0) }
        assertThrows(IllegalArgumentException::class.java) { Site.Watch(film, 1, 2) }
    }

    @Test fun queryIsOneUrlSegment() {
        assertNull(Site.searchPath("  "))
        assertNull(Site.searchPath(".."))
        assertEquals("/search-bar/search/%C3%89t%C3%A9%20%2F%20A%2BB%3F", Site.searchPath(" Été / A+B? "))
        assertEquals("https://api.purstream.now/api/v1", Site.apiBase(Domain.DEFAULT))
    }

    @Test fun searchKeepsMoviesAndSeriesInOrder() {
        val group = """{"movies":{"items":[$tvJson,$movieJson,$tvJson,{},null]},"categories":{"items":[$tvJson]}}"""
        val response = Site.items("""{"type":"success","data":{"items":$group}}""") as JSONObject
        val cards = Site.search(response)
        assertEquals(listOf(series, film), cards.map { it.ref })
        assertEquals(listOf(1999, 2026), cards.map { it.year })
        assertTrue(Site.search(JSONObject()).isEmpty())
        assertNull(Site.items("""{"type":"error","data":{"items":{}}}"""))
        assertNull(Site.items("<html></html>"))
    }

    @Test fun catalogEndsOnLastOrEmptyPage() {
        val page = JSONObject("""{"data":[$movieJson],"current_page":1,"last_page":2}""")
        assertTrue(Site.catalog(page, 1).hasNext)
        assertFalse(Site.catalog(page, 2).hasNext)
        assertFalse(Site.catalog(page.put("current_page", 2), 2).hasNext)
        assertFalse(Site.catalog(page.put("current_page", 1).put("data", JSONArray()), 1).hasNext)
        assertTrue(Site.catalogPath("tv", 2).contains("types=tv"))
    }

    @Test fun sheetRequiresMatchingPublishedRecord() {
        val obj = JSONObject(movieJson).put("tmdbId", 977942)
        assertEquals(film, Site.sheet(obj, film)?.card?.ref)
        assertNull(Site.sheet(obj, series))
        assertNull(Site.sheet(obj.put("published", false), film))
    }

    @Test fun episodesAreSortedUniqueAndComeFromActualListings() {
        val seasons = JSONArray("""[
            {"season":2,"episodes":[{"episode":2},{"episode":1},{"episode":2}]},
            {"season":1,"episodes":[{"episode":1,"name":"Premier"},{"episode":0}]},
            {"season":3,"episodes":[]}
        ]""")
        val rows = Site.episodes(seasons)
        assertEquals(listOf(1 to 1, 2 to 1, 2 to 2), rows.map { it.season to it.number })
        assertEquals("Premier", rows.first().name)
    }

    @Test fun filtersInvalidAndDuplicateStreamsAndMismatchedEpisodes() {
        val sources = JSONObject("""{"season":1,"episode":1,"sources":[
            {"source_name":"Test","stream_url":"https://video.example/live.m3u8?x=1"},
            {"stream_url":"https://video.example/live.m3u8?x=1","format":"hls"},
            {"stream_url":"http://video.example/test.mp4"},{"stream_url":"https://video.example/index.html"}
        ]}""")
        assertTrue(Site.sources(sources, Site.Watch(series, 1, 2)).isEmpty())
        val hit = Site.sources(sources, Site.Watch(series, 1, 1)).single()
        assertEquals("https://video.example/live.m3u8?x=1", hit.url)
        assertEquals(Site.Format.HLS, hit.format)
    }

    @Test fun extractQualityOnlyFromAResolutionLabel() {
        val source = Site.Source("https://video.example/live.m3u8", "pulse | 1080p | MULTI", Site.Format.HLS)
        assertEquals(1080, source.height)
        assertNull(source.copy(name = "Source 1").height)
    }

    @Test fun wikiPrefersHostSpanAndIgnoresUnrelatedLinks() {
        val html = """<a href="https://purstream.example/">other</a><span id="hs-url-text" class="">
            <span class="url-protocol">https://</span><span id="hs-url-host-main">purstream.now</span></span>"""
        assertEquals(Domain.DEFAULT, Domain.fromPage(html))
        assertNull(Domain.fromPage("""<a href="https://purstream.example">other</a>"""))
        assertNull(Domain.normalize("https://purstream.now.example/"))
        assertNull(Domain.normalize("https://purstream.wiki/"))
        assertNull(Domain.normalize("http://purstream.now/"))
        assertNull(Domain.normalize("https://user@purstream.now/"))
    }

    @Test fun dynamicWikiIsReadOnceForConcurrentRequests() = runBlocking {
        val calls = mutableListOf<String>()
        val domain = Domain(read = { url ->
            yield()
            calls.add(url)
            when (url) {
                Domain.WIKI -> """<span id="hs-url-host-main">—</span>"""
                Domain.STATUS -> """{"servers":[{"id":"backup","url":"https://purstream.now/"},
                    {"id":"main","url":"https://purstream.example/"}]}"""
                else -> error("Unexpected URL")
            }
        })
        val responses = List(5) { async { domain.resolve() } }.awaitAll()
        assertEquals(listOf("https://purstream.example"), responses.distinct())
        assertEquals(listOf(Domain.WIKI, Domain.STATUS), calls)
    }

    @Test fun keepLinkFallbackExpiresAndDoesNotRetryFailedHost() = runBlocking {
        var clock = 0L
        var online = false
        val domain = Domain(read = { url ->
            when (url) {
                Domain.WIKI -> if (online) """<a id="hs-url-main" href="https://purstream.new/">Go</a>""" else null
                Domain.KEEP_LINK -> "https://purstream.example/\n"
                else -> null
            }
        }, nowMs = { clock })
        assertEquals("https://purstream.example", domain.resolve())
        online = true
        assertEquals("https://purstream.example", domain.resolve())
        clock += 300_001L
        assertEquals("https://purstream.new", domain.resolve())
        assertEquals("https://purstream.example", domain.resolve("https://purstream.new"))
        assertNull(Domain(read = { null }).resolve(Domain.DEFAULT))
    }
}
