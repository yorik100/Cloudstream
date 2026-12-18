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

    /** Extract real HTTP media addresses from native HTML; never return embed URLs. */
    fun sources(html: String, unpack: (String) -> String?): List<String> {
        val document = Jsoup.parse(html)
        val candidates = mutableListOf<String>()
        document.select("video[src], video source[src], audio[src]").forEach { element ->
            candidates += element.attr("src")
        }
        val mediaPattern = Regex("""(?i)\.(?:m3u8|mpd|mp4|webm|mkv)(?:[?#]|$)""")
        val valuePattern = Regex(
            """(?i)(?:['\"]?(?:file|src|source|hls|videoUrl|streamUrl)['\"]?\s*[:=]\s*|\bsources\s*:\s*\[)\s*['\"]((?:https?:)?//[^'\"\s]+)['\"]""",
        )
        val arrayPattern = Regex("""(?i)\bsources\s*:\s*\[([\s\S]*?)]""")
        val bareUrl = Regex("""(?i)(?:https?:)?//[^\s'\"<>\[\]{}]+""")
        document.select("script:not([src])").forEach { element ->
            val original = element.data()
            val script = if (original.contains("eval(function(")) {
                runCatching { unpack(original) }.getOrNull() ?: original
            } else original
            val normalized = script.replace("\\/", "/")
                .replace("\\u0026", "&").replace("\\u002F", "/")
            valuePattern.findAll(normalized).forEach { candidates += it.groupValues[1] }
            arrayPattern.findAll(normalized).forEach { array ->
                bareUrl.findAll(array.groupValues[1]).forEach { candidates += it.value }
            }
            Regex("""(?i)\b(?:loadSource|hls\.loadSource)\s*\(\s*['\"]((?:https?:)?//[^'\"]+)['\"]""")
                .findAll(normalized).forEach { candidates += it.groupValues[1] }
        }
        return candidates.asSequence()
            .map { it.trim().replace("&amp;", "&") }
            .filter { mediaPattern.containsMatchIn(it) }
            .filter { value ->
                val absolute = if (value.startsWith("//")) "https:$value" else value
                runCatching {
                    val uri = URI(absolute)
                    (uri.scheme == "http" || uri.scheme == "https") &&
                        uri.host != null && uri.userInfo == null
                }.getOrDefault(false)
            }
            .distinct()
            .take(20)
            .toList()
    }
}
