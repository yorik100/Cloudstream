package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test
import java.net.URLEncoder

class AfterDarkSubtitlePolicyTest {
    private val origin = "https://gostrm.mom"
    private val source = "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/1962647573?senc=cp1250"
    private fun wrapped(target: String) = "$origin/api/subtitle?u=${URLEncoder.encode(target, "UTF-8")}&s=example-signature"

    @Test fun signedUrlPreservedAndMimeHintAppended() {
        val url = wrapped(source)
        assertEquals(url + "#subtitle.vtt", AfterDarkSubtitlePolicy.withFormat(url, AfterDarkSubtitlePolicy.Format.VTT))
        assertEquals(url + "#subtitle.srt", AfterDarkSubtitlePolicy.withFormat(url + "#old", AfterDarkSubtitlePolicy.Format.SRT))
    }

    @Test fun onlyExplicitStremioSourceAndSameFileId() {
        assertEquals(source, AfterDarkSubtitlePolicy.stremioSource(wrapped(source), origin))
        assertEquals("https://subs5.strem.io/en/download/src-api/file/1962647573?senc=cp1250", AfterDarkSubtitlePolicy.withoutServerConversion(source))
        assertNull(AfterDarkSubtitlePolicy.stremioSource(wrapped("https://subs5.strem.io.evil.example/en/download/src-api/file/1962647573"), origin))
        assertNull(AfterDarkSubtitlePolicy.stremioSource(wrapped("http://127.0.0.1/test"), origin))
        assertNull(AfterDarkSubtitlePolicy.stremioSource(wrapped(source).replace("gostrm.mom", "other.example"), origin))
        assertNull(AfterDarkSubtitlePolicy.stremioSource(wrapped("https://subs5.strem.io:8443/en/download/src-api/file/1962647573"), origin))
    }

    @Test fun inspectActualContentNotNameOrMime() {
        val vtt = "WEBVTT\n\n1\n00:00:01.210 --> 00:00:03.330\nBonjour !\n\n"
        val srt = "1\r\n00:00:01,210 --> 00:00:03,330\r\nBonjour !\r\n"
        assertEquals(AfterDarkSubtitlePolicy.Inspection(AfterDarkSubtitlePolicy.Format.VTT, 1, 0), AfterDarkSubtitlePolicy.inspect(vtt.toByteArray()))
        assertEquals(AfterDarkSubtitlePolicy.Inspection(AfterDarkSubtitlePolicy.Format.SRT, 1, 0), AfterDarkSubtitlePolicy.inspect(srt.toByteArray()))
        assertNull(AfterDarkSubtitlePolicy.inspect("<html>Forbidden</html>".toByteArray()))
        assertNull(AfterDarkSubtitlePolicy.inspect("WEBVTT\n\n".toByteArray()))
        assertNull(AfterDarkSubtitlePolicy.inspect(byteArrayOf(0xc3.toByte(), 0x28)))
    }

    @Test fun detectsObservedMojibakeWithoutChangingOtherLanguages() {
        val prefix = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n"
        assertEquals(2, AfterDarkSubtitlePolicy.inspect((prefix + "DÃ©solÃ©").toByteArray())?.corruption)
        assertEquals(0, AfterDarkSubtitlePolicy.inspect((prefix + "Désolé").toByteArray())?.corruption)
        assertEquals(0, AfterDarkSubtitlePolicy.inspect((prefix + "日本語 한국어 العربية").toByteArray())?.corruption)
    }
}
