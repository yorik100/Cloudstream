package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaHtml5FallbackTest {
    private val base = "https://sendvid.com/embed/abc123"
    private fun assertMedia(html: String, expected: String) =
        assertTrue(AnimeSamaHtml5Fallback.parse(html, base).any { it.url == expected })

    @Test fun sendvidHostMatcherRemainsStrict() {
        assertTrue(AnimeSamaHtml5Fallback.isSendvid("sendvid.com"))
        assertTrue(AnimeSamaHtml5Fallback.isSendvid("www.sendvid.com"))
        assertFalse(AnimeSamaHtml5Fallback.isSendvid("sendvid.com.attacker.net"))
    }

    @Test fun resolvesEmbedVariantFromPublicVideoLink() {
        assertEquals("https://sendvid.com/embed/abc123", AnimeSamaHtml5Fallback.sendvidEmbedPage("https://sendvid.com/abc123"))
        assertNull(AnimeSamaHtml5Fallback.sendvidEmbedPage(base))
    }

    @Test fun parsesHtml5Mp4SourceAndQuery() =
        assertMedia("<video><source type='video/mp4' src='https://cdn.example.com/film.mp4?t=42'></video>", "https://cdn.example.com/film.mp4?t=42")

    @Test fun parsesHtml5HlsRelativeVideo() =
        assertMedia("<video src='/storage/master.m3u8?x=3'></video>", "https://sendvid.com/storage/master.m3u8?x=3")

    @Test fun parsesMp4MetaWithoutHls() =
        assertMedia("<meta content='https://cdn.example.com/film.mp4' property='og:video:secure_url'>", "https://cdn.example.com/film.mp4")

    @Test fun parsesVideoSourceJavascript() =
        assertMedia("<script>var video_source='https:\\/\\/cdn.example.com\\/clip.mp4';</script>", "https://cdn.example.com/clip.mp4")

    @Test fun parsesAnyHostNotOnlySendvid() {
        val player = "https://unknown-player.example/e/xyz123"
        assertTrue(AnimeSamaHtml5Fallback.parse(
            "<video><source src='/media/clip.mp4'></video>", player)
            .any { it.url == "https://unknown-player.example/media/clip.mp4" &&
                it.format == AnimeSamaHtml5Fallback.Format.MP4 })
        assertTrue(AnimeSamaHtml5Fallback.parse(
            "<meta property='og:video' content='https://cdn.example.com/live/master.m3u8'>",
            "https://redirected-player.example/e/xyz123").isNotEmpty())
    }

    @Test fun readsLazyLoadedSrcWhenSrcIsBlank() {
        assertMedia("<video src='' data-src='https://cdn.example.com/lazy.mp4'></video>",
            "https://cdn.example.com/lazy.mp4")
    }

    @Test fun handlesExtensionlessTypedVideoAndHls() {
        assertEquals(AnimeSamaHtml5Fallback.Format.HLS,
            AnimeSamaHtml5Fallback.parse(
                "<source src='/api/play?id=33' type='application/vnd.apple.mpegurl'>",
                "https://random.example/e/xyz123").single().format)
        assertEquals(AnimeSamaHtml5Fallback.Format.MP4,
            AnimeSamaHtml5Fallback.parse(
                "<video src='/get?id=42' type='video/mp4'></video>",
                "https://random.example/e/xyz123").single().format)
    }

    @Test fun blocksUnsafeUrlsAndDoesNotInventMedia() {
        assertTrue(AnimeSamaHtml5Fallback.parse("<video src='javascript:alert(1)'>", base).isEmpty())
        assertTrue(AnimeSamaHtml5Fallback.parse("<video src='https://u:p@cdn.example.com/x.mp4'>", base).isEmpty())
        assertTrue(AnimeSamaHtml5Fallback.parse("<video src='https://cdn.example.com/movie'>", base).isEmpty())
        assertTrue(AnimeSamaHtml5Fallback.parse("<video src='/media/movie.mp4'>", "file:///tmp/test").isEmpty())
        assertTrue(AnimeSamaHtml5Fallback.parse("<video src='/media/movie.mp4'>", "https://a@b.example/e/x").isEmpty())
    }

    @Test fun suppressesDuplicateLinks() {
        val parsed = AnimeSamaHtml5Fallback.parse("<video src='https://cdn.example.com/a.mp4'><source src='https://cdn.example.com/a.mp4'></video>", base)
        assertEquals(1, parsed.size)
    }
}
