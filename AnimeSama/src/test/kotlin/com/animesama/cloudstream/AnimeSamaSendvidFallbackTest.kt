package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaSendvidFallbackTest {
    private val base = "https://sendvid.com/embed/abc123"
    private fun assertMedia(html: String, expected: String) =
        assertTrue(AnimeSamaSendvidFallback.parse(html, base).any { it.url == expected })

    @Test fun recognizesOnlySendvidHosts() {
        assertTrue(AnimeSamaSendvidFallback.isSendvid("sendvid.com"))
        assertTrue(AnimeSamaSendvidFallback.isSendvid("www.sendvid.com"))
        assertFalse(AnimeSamaSendvidFallback.isSendvid("sendvid.com.attacker.net"))
    }

    @Test fun resolvesEmbedVariantFromPublicVideoLink() {
        assertEquals("https://sendvid.com/embed/abc123", AnimeSamaSendvidFallback.embedPage("https://sendvid.com/abc123"))
        assertNull(AnimeSamaSendvidFallback.embedPage(base))
    }

    @Test fun parsesHtml5Mp4SourceAndQuery() =
        assertMedia("<video><source type='video/mp4' src='https://cdn.example.com/film.mp4?t=42'></video>", "https://cdn.example.com/film.mp4?t=42")

    @Test fun parsesHtml5HlsRelativeVideo() =
        assertMedia("<video src='/storage/master.m3u8?x=3'></video>", "https://sendvid.com/storage/master.m3u8?x=3")

    @Test fun parsesMp4MetaWithoutHls() =
        assertMedia("<meta content='https://cdn.example.com/film.mp4' property='og:video:secure_url'>", "https://cdn.example.com/film.mp4")

    @Test fun parsesVideoSourceJavascript() =
        assertMedia("<script>var video_source='https:\\/\\/cdn.example.com\\/clip.mp4';</script>", "https://cdn.example.com/clip.mp4")

    @Test fun blocksUnrelatedPageAndSchemes() {
        assertTrue(AnimeSamaSendvidFallback.parse("<source src='https://cdn.example.com/m.mp4'>", "https://unrelated.com/embed/x").isEmpty())
        assertTrue(AnimeSamaSendvidFallback.parse("<video src='javascript:alert(1)'>", base).isEmpty())
    }

    @Test fun suppressesDuplicateLinks() {
        val parsed = AnimeSamaSendvidFallback.parse("<video src='https://cdn.example.com/a.mp4'><source src='https://cdn.example.com/a.mp4'></video>", base)
        assertEquals(1, parsed.size)
    }
}
