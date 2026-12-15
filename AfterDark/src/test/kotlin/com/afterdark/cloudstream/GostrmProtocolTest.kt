package com.afterdark.cloudstream

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class GostrmProtocolTest {
    private val origin = "https://gostrm.mom"
    private fun params(query: String): Map<String, String> = query.split('&').associate {
        val pair = it.split('=', limit = 2)
        URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
    }

    @Test fun bothUserEpisodesKeepTheirOwnTarget() {
        for ((season, episode) in listOf(1 to 1, 3 to 2)) {
            val request = PlaybackRequest(615, "tv", "Futurama", 1999, season, episode)
            val title = JSONObject("""{"type":"tv","tmdb":"615","title":"Futurama","imdb":"tt0149460","year":1999,"season":$season,"episode":$episode}""")
            assertEquals("$origin/watch/tv-615?s=$season&e=$episode", request.watchUrl(origin))
            assertEquals(request, PlaybackRequest.decode(request.encode()))
            assertEquals(mapOf("type" to "tv", "tmdb" to "615", "season" to "$season", "episode" to "$episode"), params(GostrmProtocol.targetQuery(request)))
            val query = params(GostrmProtocol.streamsQuery(request, title))
            assertEquals("$season", query["season"])
            assertEquals("$episode", query["episode"])
            assertEquals("tt0149460", query["imdb"])
            assertFalse(query.containsKey("year"))
            assertFalse(query.containsKey("tmdbId"))
        }
    }

    @Test fun movieUsesYearAndNeverSendsNullOrEpisodeFields() {
        val request = PlaybackRequest(597, "movie", "Titre ancien", 1997)
        val title = JSONObject("""{"type":"movie","tmdb":"597","title":"Titre & été + suite","imdb":null,"year":1997,"season":null,"episode":null}""")
        val query = params(GostrmProtocol.streamsQuery(request, title))
        assertEquals(mapOf("type" to "movie", "tmdb" to "597", "title" to "Titre & été + suite", "year" to "1997"), query)
    }

    @Test fun mismatchedEpisodeIsRejected() {
        val request = PlaybackRequest(615, "tv", "Futurama", season = 3, episode = 2)
        val title = JSONObject("""{"type":"tv","tmdb":"615","title":"Futurama","season":1,"episode":1}""")
        assertTrue(runCatching { GostrmProtocol.streamsQuery(request, title) }.isFailure)
        title.put("season", 3).put("episode", 2).put("tmdb", "616")
        assertTrue(runCatching { GostrmProtocol.streamsQuery(request, title) }.isFailure)
    }

    @Test fun legacySavedRequestsAndSpecialSeasonStillDecode() {
        val encoded = "tmdbId=615&type=tv&title=Futurama&releaseYear=1999&season=3&episode=2"
        assertEquals(PlaybackRequest(615, "tv", "Futurama", 1999, 3, 2), PlaybackRequest.decode(encoded))
        val special = PlaybackRequest(615, "tv", "Futurama & spécial", 1999, 0, 1)
        assertEquals(special, PlaybackRequest.decode(special.encode()))
        assertEquals("0", params(GostrmProtocol.targetQuery(special))["season"])
    }

    @Test fun malformedPlaybackRequestsDoNotThrowOrSelectWrongEpisode() {
        for (data in listOf(
            "tmdbId=615&type=tv&title=%ZZ&season=3&episode=2",
            "tmdbId=-1&type=movie&title=Test",
            "tmdbId=615&type=tv&title=Test&season=-1&episode=1",
            "tmdbId=615&type=tv&title=Test&season=1&episode=zero",
        )) assertNull(PlaybackRequest.decode(data))
    }

    @Test fun newNdjsonPreservesDirectEmbedLanguageAndSubtitle() {
        val body = """
            {"source":"connect","streams":[]}
            {"source":"seoul","streams":[{"source":"seoul","url":"https://cdn.example/a.m3u8?token=a%2Bb&expires=9","type":"hls","quality":"hd","language":"multi"}]}
            broken line
            {"source":"mexico","streams":[{"url":"/proxy/video.mp4?token=abc","type":"mp4","name":"Lecteur VF","quality":"1080p","language":"vf","headers":{"Origin":"https://gostrm.mom"},"subtitles":[{"url":"/subtitles/fr.vtt","lang":"fr","label":"Français"}]},{"url":"https://vidzy.org/embed-abcdefghijkl.html","type":"embed","quality":"hd","language":"vf"}]}
        """.trimIndent()
        val sources = GostrmProtocol.parseStreams(body, origin)
        assertEquals(3, sources.size)
        assertEquals("https://cdn.example/a.m3u8?token=a%2Bb&expires=9", sources[0].url)
        assertEquals("MULTI", sources[0].language)
        assertFalse(AfterDarkSourcePolicy.isEmbed(sources[0]))
        assertEquals("$origin/proxy/video.mp4?token=abc", sources[1].url)
        assertEquals("Lecteur VF", sources[1].service)
        assertEquals(origin, sources[1].headers["Origin"])
        assertEquals(ParsedSubtitle("Français", "$origin/subtitles/fr.vtt"), sources[1].subtitles.single())
        assertTrue(AfterDarkSourcePolicy.isEmbed(sources[2]))
        assertTrue(AfterDarkSourcePolicy.isKnownNative(sources[2]))
    }

    @Test fun signedUrlsLanguagesAndHeaderContextsRemainDistinct() {
        fun line(language: String, token: String, referer: String) = """{"source":"berne","streams":[{"url":"https://cdn.example/a.m3u8?token=$token","type":"hls","language":"$language","referer":"$referer"}]}"""
        val base = line("vf", "one", origin)
        val body = listOf(base, base, line("vostfr", "one", origin), line("vf", "two", origin), line("vf", "one", "https://other.example/")).joinToString("\r\n")
        assertEquals(4, GostrmProtocol.parseStreams(body, origin).size)
    }

    @Test fun invalidGroupsAndNonHttpUrlsAreIgnored() {
        val body = """
            {"provider":"old","items":[{"url":"https://cdn.example/a.mp4"}]}
            {"source":"berne","streams":[{"url":"javascript:alert(1)","type":"mp4"},{"url":"file:///tmp/x","type":"mp4"},{"url":"https://cdn.example/a","type":"unknown"},{"url":null,"type":"hls"}]}
            {"source":"empty","streams":[]}
        """.trimIndent()
        assertTrue(GostrmProtocol.parseStreams(body, origin).isEmpty())
        assertNull(GostrmProtocol.absoluteUrl("https://user:password@example.com/video", origin))
        assertEquals("https://cdn.example/a.vtt", GostrmProtocol.absoluteUrl("//cdn.example/a.vtt", origin))
    }

    @Test fun nullableSubtitleLabelFallsBackToLanguage() {
        val root = JSONObject("""{"subtitles":[{"url":"/sub.vtt","lang":"fr","label":null},{"url":null,"lang":"en"}]}""")
        assertEquals(listOf(ParsedSubtitle("fr", "$origin/sub.vtt")), GostrmProtocol.parseSubtitles(root.getJSONArray("subtitles"), origin))
    }

    @Test fun siteDurationsConvertToMinutesWithoutReadingYearAsRuntime() {
        assertEquals(194, GostrmProtocol.durationMinutes("3 h 14"))
        assertEquals(120, GostrmProtocol.durationMinutes("2 h"))
        assertEquals(22, GostrmProtocol.durationMinutes("22 min"))
        assertNull(GostrmProtocol.durationMinutes("1999"))
        assertNull(GostrmProtocol.durationMinutes("8,4/10"))
    }
    @Test fun alternateTypesAndDuplicateSubtitlesArePreserved() {
        val types = listOf("hls", "m3u8", "mp4", "video", "direct", "embed", "iframe", "player", "dash", "mpd")
        val lines = types.mapIndexed { i, type ->
            """{"source":"test","streams":[{"url":"https://cdn.example/$i","type":"$type"}]}"""
        }
        assertEquals(types, GostrmProtocol.parseStreamLines(lines.asSequence(), origin).map { it.type })
        fun line(lang: String, token: String) = """{"source":"test","streams":[{"url":"https://cdn.example/video.mp4","type":"mp4","subtitles":[{"url":"/sub.vtt","lang":"$lang","headers":{"X-Context":"$token"}}]}]}"""
        val merged = GostrmProtocol.parseStreamLines(sequenceOf(line("fr", "a"), line("en", "b"), line("fr", "c"), line("fr", "a")), origin)
        assertEquals(1, merged.size)
        assertEquals(3, merged.single().subtitles.size)
    }
}
