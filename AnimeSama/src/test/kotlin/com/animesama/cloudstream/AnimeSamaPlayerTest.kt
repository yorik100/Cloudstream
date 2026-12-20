package com.animesama.cloudstream

import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AnimeSamaPlayerTest {
    private val origin = "https://site.example"
    private val path = "/catalogue/test/saison1/vostfr"
    private val page = AnimeSamaParser.season("""
        window.__PROFILE = {loggedIn:false, csrf:"guest"};
        window.__EPISODE_NUMBERS = [12, 14];
        var eps1 = ["1", ""]; var eps3 = ["1", "1"];
    """).copy(cookies = mapOf("sid" to "test"))
    private val sign = "/api/player/sign/test/saison1/vostfr"
    private val frame = """<body data-resolve-url="/api/player/resolve" data-resolve-token="fresh"
                           data-fallback-url="/player/embed?t=backup"></body>"""
    private val resolveOnly = """<body data-resolve-url="/api/player/resolve" data-resolve-token="fresh"></body>"""

    private fun Request.json(): JSONObject = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())

    private fun Request.reply(text: String = "", code: Int = 200, location: String? = null): Response =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { if (location != null) header("Location", location) }
            .body(text.toResponseBody()).build()

    private fun reader(
        manifest: AnimeSamaParser.SeasonPage = page, handler: Request.() -> Response,
    ): AnimeSamaPlayer {
        val client = OkHttpClient.Builder().addInterceptor { chain -> chain.request().handler() }.build()
        return AnimeSamaPlayer(Requests(client), origin, path, manifest)
    }

    @Test fun signsRealEpisodeAndReaderAndChecksExtensionlessMp4() = runBlocking {
        val requests = mutableListOf<String>()
        val player = reader {
            requests += url.encodedPath
            assertTrue(header("Cookie").orEmpty().contains("sid=test"))
            when (url.encodedPath) {
                sign -> {
                    assertEquals("POST", method)
                    assertEquals(origin + path, header("Referer"))
                    assertEquals("guest", header("X-CSRF-Token"))
                    assertEquals(14, json().getInt("ep"))
                    assertEquals(3, json().getInt("lecteur"))
                    reply("""{"ok":true,"url":"/player/watch?t=1"}""")
                }
                "/player/watch" -> reply(resolveOnly)
                "/api/player/resolve" -> {
                    assertNull(header("X-CSRF-Token"))
                    assertEquals("fresh", json().getString("token"))
                    assertFalse(json().getBoolean("force"))
                    assertEquals("$origin/player/watch?t=1", header("Referer"))
                    reply("""{"success":true,"play_url":"/player/media?t=2","media_type":"mp4",
                        "play_candidates":[{"play_url":"/player/media?t=2","media_type":"mp4"}],
                        "subtitles":[{"label":"Français","url":"/fr.vtt"}]}""")
                }
                "/player/media" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(1) { rank, stream ->
            assertEquals(3, rank)
            assertEquals("$origin/player/media?t=2", stream.url)
            assertEquals(AnimeSamaPlayer.Type.MP4, stream.type)
            assertEquals("sid=test", stream.headers["Cookie"])
            assertEquals("$origin/fr.vtt", stream.subtitles.single().url)
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(listOf(sign, "/player/watch", "/api/player/resolve", "/player/media"), requests)
    }

    @Test fun prefersThePublishedHlsPlayerWithoutSendingCookies() = runBlocking {
        val player = reader {
            if (url.host != "site.example") {
                assertNull(header("Cookie"))
                assertNull(header("X-CSRF-Token"))
                assertFalse(header("Referer").orEmpty().contains("t="))
            }
            when (url.encodedPath) {
                sign -> reply("""{"ok":true,"url":"/player/watch?t=1"}""")
                "/player/watch" -> reply(frame)
                "/player/embed" -> reply(code = 302, location = "https://ansembed.net/embed-test.html")
                "/api/player/resolve" -> reply(code = 422)
                "/embed-test.html" -> reply("""player.setup({ sources: [{ file: 'https://cdn.example/master.m3u8?q=1' }] })""")
                "/master.m3u8" -> reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=200\nlow.m3u8")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(0) { _, stream ->
            assertEquals(AnimeSamaPlayer.Type.HLS, stream.type)
            assertEquals("https://cdn.example/master.m3u8?q=1", stream.url)
            assertEquals("https://ansembed.net/", stream.referer)
            assertTrue(stream.backup)
            assertNull(stream.headers["Cookie"])
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
    }

    @Test fun signedReaderPrefersHlsFromResolveOverMp4Fallback() = runBlocking {
        val player = reader {
            when (url.encodedPath) {
                sign -> reply("""{"ok":true,"url":"/player/watch"}""")
                "/player/watch" -> reply("""<body data-resolve-url="/api/player/resolve" data-resolve-token="fresh"
                    data-fallback-url="/player/media-fallback"></body>""")
                "/player/media-fallback" -> reply(code = 302, location = "https://cdn.example/backup.mp4")
                "/api/player/resolve" -> reply("""{"success":true,
                    "play_url":"/player/audio.m3u8","media_type":"hls"}""")
                "/player/audio.m3u8" -> reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=200,CODECS=\"avc1.640028,mp4a.40.2\"\nlow.m3u8")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(0) { _, stream ->
            assertEquals(AnimeSamaPlayer.Type.HLS, stream.type)
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
    }

    @Test fun invalidMediaIsSkippedAndTheNextCandidateIsProbed() = runBlocking {
        val player = reader {
            when (url.encodedPath) {
                sign -> reply("""{"ok":true,"url":"/player/watch"}""")
                "/player/watch" -> reply(frame)
                "/player/embed" -> reply(code = 503)
                "/api/player/resolve" -> reply("""{"success":true,"play_url":"/player/media","media_type":"mp4",
                    "play_candidates":[{"play_url":"/player/other","media_type":"hls"}]}""")
                "/player/media" -> reply("<html>Unavailable</html>")
                "/player/other" -> reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=200\nlow.m3u8")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(0) { _, stream ->
            assertEquals(AnimeSamaPlayer.Type.HLS, stream.type)
            assertEquals("$origin/player/other", stream.url)
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
    }

    @Test fun discardsForeignSignUrlsAndTriesTheNextReader() = runBlocking {
        val ranks = mutableListOf<Int>()
        val player = reader {
            assertEquals("site.example", url.host)
            when (url.encodedPath) {
                sign -> {
                    ranks += json().getInt("lecteur")
                    if (ranks.size == 1) reply("""{"ok":true,"url":"https://other.example/player/x"}""")
                    else reply("""{"ok":true,"url":"/player/ok"}""")
                }
                "/player/ok" -> reply(frame)
                "/api/player/resolve" -> reply(code = 422)
                "/player/embed" -> reply(code = 302, location = "https://host.example/embed/12")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(0) { rank, stream ->
            assertEquals(3, rank)
            assertEquals(AnimeSamaPlayer.Type.EMBED, stream.type)
            assertEquals("https://host.example/embed/12", stream.url)
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(listOf(1, 3), ranks)
    }

    @Test fun limitsAndSessionExpiryStopTheReaderLoop() = runBlocking {
        for ((code, expected) in mapOf(429 to AnimeSamaPlayer.Result.LIMITED, 403 to AnimeSamaPlayer.Result.EXPIRED)) {
            var calls = 0
            val player = reader { calls++; reply(code = code) }
            assertEquals(expected, player.play(0) { _, _ -> throw AssertionError() })
            assertEquals(if (code == 403) 2 else 1, calls)
        }
    }

    @Test fun keepsWorkingReadersAndBothFallbacksWithTheirPublishedNumbers() = runBlocking {
        // Six declared readers, two HLS fallbacks and one native MP4.
        val manifest = page.copy(players = listOf((1..6).map { rank ->
            AnimeSamaParser.Player(rank, null, null, null, false, signed = true)
        }))
        val player = reader(manifest) {
            val route = url.encodedPath
            val rank = route.substringAfterLast('/')
            when {
                route == sign -> {
                    val id = json().getInt("lecteur")
                    reply("""{"ok":true,"url":"/player/watch/$id"}""")
                }
                route.startsWith("/player/watch/") -> reply(frame
                    .replace("fresh", rank).replace("embed?t=backup", "embed/$rank"))
                route.startsWith("/player/embed/") -> when (rank) {
                    "1", "5", "2" -> reply(code = 302, location = "https://cdn.example/$rank.m3u8")
                    else -> reply(code = 503)
                }
                route.endsWith(".m3u8") -> {
                    assertNull(header("Cookie"))
                    assertNull(header("X-CSRF-Token"))
                    if (route == "/2.m3u8") reply("<html>Unavailable</html>")
                    else reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=200\nlow.m3u8")
                }
                route == "/api/player/resolve" -> when (json().getString("token")) {
                    "3" -> reply("""{"success":true,"play_url":"/player/broken","media_type":"mp4"}""")
                    "4" -> reply("""{"success":true,"play_url":"/player/ok","media_type":"mp4"}""")
                    else -> reply(code = 422)
                }
                route == "/player/broken" -> reply(code = 502)
                route == "/player/ok" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route $route")
            }
        }
        val received = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val result = player.play(0) { rank, stream ->
            received.add(rank to stream.backup)
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(listOf(1 to true, 4 to false, 5 to true), received.sortedBy { it.first })
    }

    @Test fun fallbackRedirectChainWinsAndProducesOneSourceOnly() = runBlocking {
        val player = reader {
            when (url.encodedPath) {
                sign -> reply("""{"ok":true,"url":"/player/watch"}""")
                "/player/watch" -> reply(frame)
                "/player/embed" -> reply(code = 302, location = "/player/other")
                "/player/other" -> reply("""<iframe src="https://cdn.example/spare.mp4"></iframe>""")
                "/api/player/resolve" -> reply("""{"success":true,"play_url":"/player/main","media_type":"mp4",
                    "play_candidates":[{"play_url":"/player/main","media_type":"mp4"},
                    {"play_url":"/player/extra","media_type":"mp4"}]}""")
                "/player/main", "/player/extra", "/spare.mp4" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val received = mutableListOf<AnimeSamaPlayer.Source>()
        val result = player.play(1) { _, stream -> received.add(stream) }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(1, received.size)
        assertEquals("https://cdn.example/spare.mp4", received.single().url)
    }

    @Test fun threeVerifiedAlternativesFromOneSignedReaderYieldOneSourceOnly() = runBlocking {
        val manifest = page.copy(players = listOf(listOf(
            AnimeSamaParser.Player(1, null, null, null, false, signed = true)
        )))
        val player = reader(manifest) {
            when (url.encodedPath) {
                sign -> reply("""{"ok":true,"url":"/player/watch"}""")
                "/player/watch" -> reply(resolveOnly)
                "/api/player/resolve" -> reply("""{"success":true,
                    "play_url":"/player/primary", "media_type":"mp4",
                    "play_candidates":[
                        {"play_url":"/player/primary","media_type":"mp4"},
                        {"play_url":"/player/backup1","media_type":"mp4"},
                        {"play_url":"/player/backup2","media_type":"mp4"}] }""")
                "/player/primary", "/player/backup1", "/player/backup2" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val results = mutableListOf<AnimeSamaPlayer.Source>()
        val result = player.play(0) { rank, source ->
            assertEquals(1, rank)
            results += source
            true
        }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(listOf("/player/primary"),
            results.map { java.net.URI(it.url).path })
    }

    @Test fun cyclicFallbackAndDeadMainDoNotProduceLinks() = runBlocking {
        val player = reader {
            when (url.encodedPath) {
                sign -> reply("""{"ok":true,"url":"/player/watch"}""")
                "/player/watch" -> reply(frame)
                "/player/embed" -> reply(code = 302, location = "/player/embed?t=backup")
                "/api/player/resolve" -> reply(code = 500)
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(1) { _, _ -> throw AssertionError("Invalid media") }
        assertEquals(AnimeSamaPlayer.Result.UNAVAILABLE, result)
    }

    @Test fun retrySkipsReadersThatAlreadyWorked() = runBlocking {
        val player = reader {
            when (url.encodedPath) {
                sign -> {
                    assertEquals(3, json().getInt("lecteur"))
                    reply("""{"ok":true,"url":"/player/watch"}""")
                }
                "/player/watch" -> reply(code = 302, location = "https://cdn.example/backup.mp4")
                "/backup.mp4" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(0, setOf(1)) { rank, source -> rank == 3 && source.backup }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
    }

    @Test fun rejectsEmptyPlaylistsAndErrorsWithSuccessStatus() {
        assertFalse(AnimeSamaMedia.matches("#EXTM3U\n", AnimeSamaMedia.Format.HLS))
        assertFalse(AnimeSamaMedia.matches("<html>Unavailable</html>", AnimeSamaMedia.Format.VIDEO))
        assertTrue(AnimeSamaMedia.matches("#EXTM3U\n#EXTINF:5,\nchunk.ts", AnimeSamaMedia.Format.HLS))
        assertTrue(AnimeSamaMedia.matches("0000ftypisom", AnimeSamaMedia.Format.VIDEO))
    }
    @Test fun attemptsReadersTwoAndThreeWhenReaderOneFails() = runBlocking {
        val three = page.copy(players = listOf((1..3).map { rank ->
            AnimeSamaParser.Player(rank, null, null, null, false, signed = true)
        }))
        val signedRanks = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val player = reader(three) {
            when (url.encodedPath) {
                sign -> {
                    val rank = json().getInt("lecteur")
                    signedRanks += rank
                    reply("""{"ok":true,"url":"/player/watch/$rank"}""")
                }
                "/player/watch/1" -> reply(code = 404)
                "/player/watch/2", "/player/watch/3" -> reply(resolveOnly
                    .replace("fresh",url.encodedPath.substringAfterLast('/')))
                "/api/player/resolve" -> {
                    val rank = json().getString("token")
                    reply("""{"success":true,"play_url":"/player/media/$rank", "media_type":"mp4"}""")
                }
                "/player/media/2", "/player/media/3" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val received = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val result = player.play(0) { rank, _ -> received += rank; true }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(listOf(1,2,3), signedRanks.sorted())
        assertEquals(listOf(2,3), received.sorted())
    }

    @Test fun expiredSignatureOnReaderOneDoesNotHideReadersTwoAndThree() = runBlocking {
        val three = page.copy(players = listOf((1..3).map { rank ->
            AnimeSamaParser.Player(rank, null, null, null, false, signed = true)
        }))
        val attempts = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val player = reader(three) {
            when (url.encodedPath) {
                sign -> {
                    val rank = json().getInt("lecteur")
                    attempts += rank
                    if (rank == 1) reply(code = 403)
                    else reply("""{"ok":true,"url":"/player/watch/$rank"}""")
                }
                "/player/watch/2", "/player/watch/3" ->
                    reply(resolveOnly.replace("fresh",url.encodedPath.substringAfterLast('/')))
                "/api/player/resolve" -> {
                    val rank = json().getString("token")
                    reply("""{"success":true,"play_url":"/player/media/$rank", "media_type":"mp4"}""")
                }
                "/player/media/2", "/player/media/3" -> reply("0000ftypisom")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val received = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val result = player.play(0) { rank, _ -> received += rank; true }
        assertEquals(AnimeSamaPlayer.Result.PLAYED, result)
        assertEquals(listOf(1,2,3), attempts.sorted())
        assertEquals(listOf(2,3), received.sorted())
    }

}
