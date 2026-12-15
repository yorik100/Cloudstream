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

    private fun reader(handler: Request.() -> Response): AnimeSamaPlayer {
        val client = OkHttpClient.Builder().addInterceptor { chain -> chain.request().handler() }.build()
        return AnimeSamaPlayer(Requests(client), origin, path, page)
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
                "/embed-test.html" -> reply("""player.setup({ sources: [{ file: 'https://cdn.example/master.m3u8?q=1' }] })""")
                "/master.m3u8" -> reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=200\nlow.m3u8")
                else -> throw AssertionError("Unexpected route ${url.encodedPath}")
            }
        }
        val result = player.play(0) { _, stream ->
            assertEquals(AnimeSamaPlayer.Type.HLS, stream.type)
            assertEquals("https://cdn.example/master.m3u8?q=1", stream.url)
            assertEquals("https://ansembed.net/", stream.referer)
            assertNull(stream.headers["Cookie"])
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
            assertEquals(1, calls)
        }
    }
}
