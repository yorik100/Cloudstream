package com.afterdark.cloudstream

import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Pure, testable policy. Never guess a format from a signed URL. */
internal object AfterDarkSubtitlePolicy {
    enum class Format(val extension: String) { VTT("vtt"), SRT("srt"), TTML("ttml") }
    data class Inspection(val format: Format, val cues: Int, val corruption: Int)

    private val vttTiming = Regex("""(?m)^\s*(?:\d{2,}:)?\d{2}:\d{2}\.\d{3}\s+-->\s+(?:\d{2,}:)?\d{2}:\d{2}\.\d{3}(?:[ \t].*)?$""")
    private val srtTiming = Regex("""(?m)^\s*\d{2,}:\d{2}:\d{2},\d{3}\s+-->\s+\d{2,}:\d{2}:\d{2},\d{3}(?:[ \t].*)?$""")
    private val ttmlCue = Regex("""<(?:\w+:)?p\b[^>]*\bbegin\s*=""", RegexOption.IGNORE_CASE)
    // Recognizable UTF-8 bytes that have been read as Windows-1252/Latin-1.
    // This is a conservative signal, not a general language detector.
    private val broken = Regex("""[ÃÂ][\u0080-\u00BF\u20AC\u201A-\u203A]|â[\u0080-\u00BF\u20AC][\u0080-\u00BF\u2010-\u203A\u20AC]|\uFFFD""")

    fun inspect(bytes: ByteArray): Inspection? {
        if (bytes.isEmpty() || bytes.size > 512 * 1024) return null
        val text = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()?.removePrefix("\uFEFF") ?: return null
        val head = text.trimStart()
        if (head.startsWith("<html", true) || head.startsWith("<!doctype html", true) || head.startsWith("{")) return null
        val format: Format
        val cues: Int
        when {
            Regex("""^WEBVTT(?:[ \t][^\r\n]*)?(?:\r?\n|$)""").containsMatchIn(head) -> {
                format = Format.VTT
                cues = vttTiming.findAll(text).count()
            }
            srtTiming.containsMatchIn(text) -> {
                format = Format.SRT
                cues = srtTiming.findAll(text).count()
            }
            Regex("""<(?:\w+:)?tt\b""", RegexOption.IGNORE_CASE).containsMatchIn(head.take(2048)) -> {
                format = Format.TTML
                cues = ttmlCue.findAll(text).count()
            }
            else -> return null
        }
        if (cues == 0) return null
        return Inspection(format, cues, broken.findAll(text).count())
    }

    fun withFormat(url: String, format: Format): String =
        url.substringBefore('#') + "#subtitle.${format.extension}"

    private fun https(uri: URI): Boolean = uri.scheme.equals("https", true) &&
        uri.port in listOf(-1, 443) && uri.userInfo == null && !uri.host.isNullOrBlank()

    fun isFirstPartySubtitle(url: String, origin: String): Boolean = runCatching {
        val u = URI(url)
        val o = URI(origin)
        https(u) && https(o) && u.host.equals(o.host, true) && u.path == "/api/subtitle"
    }.getOrDefault(false)

    /** Only the explicitly returned Stremio subtitle provider is supported here.
     * Never forward GoStrm cookies/headers to another origin or unwrap arbitrary URLs. */
    fun stremioSource(url: String, origin: String): String? {
        if (!isFirstPartySubtitle(url, origin)) return null
        return runCatching {
            val values = URI(url).rawQuery.orEmpty().split('&').filter { it.substringBefore('=') == "u" }
            if (values.size != 1) return null
            val raw = URLDecoder.decode(values.single().substringAfter('=', ""), "UTF-8")
            val u = URI(raw)
            if (!https(u) || !Regex("""subs\d*\.strem\.io""", RegexOption.IGNORE_CASE).matches(u.host) ||
                !Regex("""/en/download/(?:subencoding-stremio-utf8/)?src-api/file/\d+""").matches(u.rawPath) ||
                u.rawFragment != null) return null
            raw
        }.getOrNull()
    }

    /** Alternate representation of the same Stremio file, without the provider's
     * server-side charset conversion. It is never announced without inspection. */
    fun withoutServerConversion(source: String): String? {
        val u = runCatching { URI(source) }.getOrNull() ?: return null
        if (!u.rawPath.contains("/subencoding-stremio-utf8/")) return null
        // Preserve the actual file identifier and any existing query string.
        val path = u.rawPath.replace("/subencoding-stremio-utf8/", "/")
        return "${u.scheme}://${u.rawAuthority}$path" + (u.rawQuery?.let { "?$it" } ?: "")
    }
}
