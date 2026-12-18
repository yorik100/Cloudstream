package com.flemmix.cloudstream

import java.net.URI
import org.jsoup.Jsoup

internal object FlemmixEmbedParser {
    /** A generic "Lecteur 2" label can still point to an identifiable player. */
    fun family(html: String): String? {
        val document = Jsoup.parse(html)
        val identity = document.title() + " " + document.select(
            "meta[property=og:site_name], meta[name=og:site_name]",
        ).joinToString(" ") { it.attr("content") }
        return when {
            Regex("""\bvoe\b""", RegexOption.IGNORE_CASE).containsMatchIn(identity) -> "voe"
            Regex("""\b(?:doodstream|ddstream)\b""", RegexOption.IGNORE_CASE).containsMatchIn(identity) -> "dood"
            Regex("""\buqload\b""", RegexOption.IGNORE_CASE).containsMatchIn(identity) -> "uqload"
            else -> null
        }
    }

    fun redirect(html: String, pageUrl: String): String? {
        for (script in Jsoup.parse(html).select("script:not([src])")) {
            val value = Regex("""\bwindow\.location\.href\s*=\s*(['"])(https?://[^'"]+)\1""")
                .find(script.data())?.groupValues?.get(2) ?: continue
            val url = FlemmixPlayerParser.resolvePlayerUrl(pageUrl, value) ?: continue
            if (url != pageUrl) return url
        }
        return null
    }

    fun manifestKind(text: String): String? {
        val prefix = text.take(512).removePrefix("\uFEFF").trimStart()
        return when {
            prefix.startsWith("#EXTM3U") && "#EXT-X-" in text -> "hls"
            (prefix.startsWith("<MPD") || prefix.startsWith("<?xml")) &&
                "<MPD" in prefix && "<Period" in text -> "dash"
            else -> null
        }
    }

    /** Explicit error pages can also arrive with status 200 and a sample video. */
    fun unavailable(html: String): String? {
        val doc = Jsoup.parse(html)
        val titles = doc.select("title, h1, h2, [role=alert]").map { it.text().lowercase() }
        val errors = listOf("file not found", "video not found", "file was deleted", "video has been removed",
            "fichier introuvable", "vidéo introuvable", "vidéo supprimée")
        return when {
            titles.any { title -> errors.any { title.contains(it) } } -> "vidéo indisponible"
            doc.selectFirst("form#challenge-form, form#captcha-form") != null -> "validation interactive"
            else -> null
        }
    }

    /** Privacy-safe footprint of a host HTML response for debugging 200/no-link. */
    fun fingerprint(html: String): String {
        val document = Jsoup.parse(html)
        val scripts = document.select("script").size
        val frames = document.select("iframe[src]").size
        val low = html.lowercase()
        val labels = listOfNotNull(
            "jwplayer".takeIf { "jwplayer" in low },
            "playerjs".takeIf { "playerjs" in low },
            "packed-js".takeIf { "eval(function(p,a,c,k" in low.replace(" ", "") },
            "captcha".takeIf { "captcha" in low || "cf-chl-" in low },
            "source".takeIf { "sources" in low || "streaming_url" in low },
            "pass_md5".takeIf { "/pass_md5/" in low },
        ).joinToString(",")
        return "HTML ${html.length} caractères, JS $scripts, iframe $frames" +
            if (labels.isEmpty()) "" else ", indices $labels"
    }

    // Keep an explicit media type when a CDN supplies a path without a file suffix.
    data class Media(val url: String, val kind: String)

    fun kind(contentType: String?): String? = when (contentType?.substringBefore(';')?.trim()?.lowercase()) {
        "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> "hls"
        "application/dash+xml" -> "dash"
        "video/mp4", "video/webm", "video/x-matroska" -> "video"
        else -> null
    }

    private val field = Regex(
        """(?i)(?:^|[^\w$])["']?(file|src|source|hls|videoUrl|streamUrl|streaming_url|contentUrl|wurl)["']?\s*[:=]\s*["']([^"'\s]{1,8192})["']""",
    )
    private val array = Regex("""(?i)\b(?:sources|playlist)["']?\s*[:=]\s*\[([^\]]{1,65536})]""")
    private val item = Regex("""(?:^|,)\s*["']([^"'\s]{1,8192})["']""")
    private val load = Regex("""(?i)\bloadSource\s*\(\s*["']([^"'\s]{1,8192})["']""")

    fun media(html: String, baseUrl: String, unpack: (String) -> String?): List<Media> {
        val document = Jsoup.parse(html)
        val results = linkedMapOf<String, Media>()
        fun add(raw: String, hint: String? = null) {
            if (results.size >= 20 || raw.isBlank() || raw.length > 8192) return
            val clean = raw.trim().replace("&amp;", "&")
            if (clean.startsWith('#') || clean.startsWith('?')) return
            val uri = runCatching { URI(baseUrl).resolve(clean) }.getOrNull() ?: return
            val path = uri.path.orEmpty().lowercase()
            val type = when {
                path.endsWith(".m3u8") -> "hls"
                path.endsWith(".mpd") -> "dash"
                FlemmixPlayerParser.MEDIA_PATH.containsMatchIn(path) -> "video"
                path.substringAfterLast('/').contains('.') -> return
                else -> hint ?: return
            }
            val url = uri.toString()
            if (!FlemmixNative.accepts(url, baseUrl)) return
            results[url] = Media(url, type)
        }
        for (tag in document.select("video, video source, audio[src]")) {
            val hint = kind(tag.attr("type"))
            for (name in listOf("src", "data-src")) add(tag.attr(name), hint)
        }
        for (tag in document.select("meta[itemprop=contentUrl], meta[property=og:video:url], meta[property=og:video:secure_url]")) {
            add(tag.attr("content"))
        }
        fun scan(input: String) {
            val js = input.replace("\\/", "/").replace("\\u002F", "/", true)
                .replace("\\u0026", "&", true).replace("\\u003D", "=", true)
            field.findAll(js).forEach {
                val hint = when (it.groupValues[1].lowercase()) {
                    "hls" -> "hls"
                    "wurl" -> "video"
                    else -> null
                }
                add(it.groupValues[2], hint)
            }
            array.findAll(js).forEach { group ->
                item.findAll(group.groupValues[1]).forEach { add(it.groupValues[1]) }
            }
            load.findAll(js).forEach { add(it.groupValues[1], "hls") }
        }
        if (html.trimStart().startsWith("{")) scan(html)
        for (script in document.select("script:not([src])")) {
            val original = script.data()
            scan(original)
            if ("eval(function(" in original) runCatching { unpack(original) }.getOrNull()?.let { scan(it) }
        }
        return results.values.toList()
    }
}
