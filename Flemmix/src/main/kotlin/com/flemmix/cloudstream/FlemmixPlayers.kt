package com.flemmix.cloudstream

import java.net.URI
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** Parsing is deliberately independent of networking and Android. */
internal class FlemmixPlayerParser(
    private val decodeBase64: (String) -> String?,
) {
    fun movie(html: String, origin: String): List<FlemmixPlayer> {
        val document = Jsoup.parse(html, "$origin/")
        return document.select(PLAYERS)
            .filter { episodeOf(it) == null }
            .mapNotNull { player(it, origin, null) }
            .uniqueLinks()
    }

    fun series(html: String, origin: String): Map<Int, List<FlemmixPlayer>> {
        val document = Jsoup.parse(html, "$origin/")
        val result = linkedMapOf<Int, MutableList<FlemmixPlayer>>()
        // The global iframe can be left on another episode. Only use sources
        // inside the closest episode block, including rel-based shortcuts.
        for (element in document.select(PLAYERS)) {
            val (number, lang) = episodeOf(element) ?: continue
            if (number <= 0) continue
            val candidate = player(element, origin, lang) ?: continue
            result.getOrPut(number) { arrayListOf() }.add(candidate)
        }
        return result.mapValues { (_, rows) -> rows.uniqueLinks() }
    }

    // Two buttons with no published address are still two different choices.
    private fun List<FlemmixPlayer>.uniqueLinks(): List<FlemmixPlayer> {
        val seen = hashSetOf<String>()
        return filter { it.url == null || seen.add(it.url) }
    }

    private fun episodeOf(element: Element): Pair<Int, String>? {
        var node: Element? = element
        while (node != null && node.tagName() != "body") {
            val item = node
            val marker = (item.classNames() + item.id() +
                item.attr("rel").trim().removePrefix("#").removePrefix("."))
                .asSequence().mapNotNull(EPISODE_MARKER::matchEntire).firstOrNull()
            if (marker != null) {
                val number = marker.groupValues[1].toIntOrNull() ?: return null
                return number to language(marker.groupValues[2])
            }
            node = item.parent()
        }
        return null
    }

    private fun player(element: Element, origin: String, language: String?): FlemmixPlayer? {
        val rawValues = listOf(
            element.attr("data-v"),
            LOAD_VIDEO.find(element.attr("onclick"))?.groupValues?.get(2).orEmpty(),
        ).map { it.trim().replace("\\/", "/") }
        val url = rawValues.asSequence()
            .filterNot { it.startsWith("fx1_") }
            .mapNotNull { decodeLegacy(it)?.let { path -> resolvePlayerUrl(origin, path) } }
            .firstOrNull()
            ?: publishedSource(element, origin)
        // Keep the advertised token for a same-origin HTTP resolution request.
        if (url == null && rawValues.none { it.startsWith("fx1_") && it.length > 4 }) return null

        // HTTP HTML still says "Lecteur HD"; the browser decodes data-n later.
        val encodedName = element.attr("data-n").ifBlank {
            element.selectFirst("[data-n]")?.attr("data-n").orEmpty()
        }
        val name = encodedName.takeIf(String::isNotBlank)?.let(decodeBase64)?.trim()
            ?.takeIf(String::isNotBlank)
            ?: element.selectFirst("span")?.text()?.trim()?.takeIf(String::isNotBlank)
            ?: element.text().trim().takeIf(String::isNotBlank)
            ?: element.attr("title").trim().takeIf(String::isNotBlank)
            ?: "Lecteur"
        val opaqueToken = rawValues.firstOrNull { it.startsWith("fx1_") && it.length > 4 }
        return FlemmixPlayer(listOfNotNull(language, name).joinToString(" · "), url, opaqueToken)
    }

    private fun publishedSource(element: Element, origin: String): String? {
        val tag = element.normalName()
        val media = tag == "video" || tag == "source"
        val frame = tag == "iframe"
        val hostButton = element.hasAttr("data-v") &&
            element.closest(".hostsblock, .linkstab") != null
        val attributes = when {
            hostButton -> listOf("data-embed", "data-src", "href")
            frame || media -> listOf("src", "data-src")
            else -> listOf("data-src", "href")
        }
        for (attr in attributes) {
            val raw = element.attr(attr).trim()
            if (raw.isEmpty() || raw == "/" || raw.startsWith("#")) continue
            val value = resolvePlayerUrl(origin, raw) ?: continue
            val path = URI(value).path.orEmpty()
            if (MEDIA_PATH.containsMatchIn(path)) return value
            // Only explicit embed routes in a player block, never arbitrary navigation links.
            if (hostButton && EMBED_PATH.containsMatchIn(path) &&
                !IMAGE_PATH.containsMatchIn(path) && !path.endsWith(".js", true)) return value
            if (frame && path.isNotBlank() && path != "/" && !path.endsWith(".js", true) &&
                !IMAGE_PATH.containsMatchIn(path)) return value
        }
        return null
    }

    private fun decodeLegacy(value: String): String? {
        if (isPlayerUrl(value)) return value
        if (value.isBlank()) return null
        val decoded = decodeBase64(value)?.trim()?.replace("\\/", "/") ?: return null
        if (isPlayerUrl(decoded)) return decoded
        return decoded.map { char ->
            when (char) {
                in 'a'..'z' -> 'a' + ((char - 'a' + 13) % 26)
                in 'A'..'Z' -> 'A' + ((char - 'A' + 13) % 26)
                else -> char
            }
        }.joinToString("").takeIf(::isPlayerUrl)
    }

    private fun language(marker: String): String =
        if (marker.lowercase() in listOf("vs", "vostfr")) "VOSTFR" else "VF"

    companion object {
        // Avoid unrelated advertisements, trailers and page-wide iframes.
        private const val PLAYERS = "[data-v], [onclick*=loadVideo], " +
            "iframe#x_player, iframe#x_player_wfx, " +
            ".video-box video, .video-box video source, .hostsblock video, " +
            ".hostsblock video source, .hostsblock a, .linkstab a, .video-box a[href], " +
            ".linkstab video, .linkstab video source, .hostsblock iframe[data-player], " +
            ".linkstab iframe[data-player]"
        val MEDIA_PATH = Regex("""[.](?:m3u8|mpd|mp4|mkv|webm)$""", RegexOption.IGNORE_CASE)
        private val EMBED_PATH = Regex("""^/(?:embed[-/]|e/|embedplayer/)[^/]+""", RegexOption.IGNORE_CASE)
        private val IMAGE_PATH = Regex("""[.](?:gif|png|jpe?g|svg|webp)$""", RegexOption.IGNORE_CASE)
        private val EPISODE_MARKER = Regex(
            """(?:ep|episode)[_-]?0*([0-9]+)(?:[_-]?(vf|vs|vostfr))?""",
            RegexOption.IGNORE_CASE,
        )
        private val LOAD_VIDEO = Regex(
            """\bloadVideo\s*\(\s*(['"])(.*?)\1""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        private fun isPlayerUrl(value: String): Boolean =
            value.startsWith("/") || value.startsWith("https://", true) ||
                value.startsWith("http://", true)

        fun resolvePlayerUrl(base: String, value: String): String? = runCatching {
            if (!isPlayerUrl(value)) return null
            val uri = URI("${base.trimEnd('/')}/").resolve(value)
            if (uri.scheme?.lowercase() !in listOf("http", "https") ||
                uri.host.isNullOrBlank() || uri.userInfo != null
            ) return null
            uri.toString()
        }.getOrNull()
    }
}
