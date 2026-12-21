package com.animesama.cloudstream

import java.net.URI

/**
 * Narrow Sendvid HTML5 fallback when CloudStream's native Sendvid extractor
 * returns no links. No host-specific media URL is invented or hardcoded.
 * Pure parser, so the signatures can be tested independently of Android.
 */
internal object AnimeSamaSendvidFallback {
    enum class Format { MP4, HLS }
    data class Media(val url: String, val format: Format)

    private val videoTag = Regex("""<(?:video|source)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val metaTag = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val attribute = Regex("""([\w:-]+)\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s>]+))""")
    private val jsSource = Regex("""\bvideo_source\b\s*[:=]\s*['\"]([^'\"]+)['\"]""", RegexOption.IGNORE_CASE)
    private val metaNames = setOf("og:video:secure_url", "og:video", "twitter:player:stream", "contenturl")

    fun isSendvid(host: String?): Boolean = host != null &&
        (host.equals("sendvid.com", true) || host.endsWith(".sendvid.com", true))

    /** Standard /id pages can present a different HTML5 player on /embed/id. */
    fun embedPage(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!isSendvid(uri.host) || uri.scheme != "https") return null
        val parts = uri.path.trim('/').split('/')
        val id = when {
            parts.size == 1 -> parts[0]
            parts.size == 2 && parts[0] == "v" -> parts[1]
            else -> return null
        }
        if (!id.matches(Regex("[A-Za-z0-9_-]{3,48}"))) return null
        return "https://sendvid.com/embed/$id"
    }

    fun parse(html: String, pageUrl: String): List<Media> {
        val base = runCatching { URI(pageUrl) }.getOrNull() ?: return emptyList()
        if (!isSendvid(base.host)) return emptyList()
        val candidates = linkedSetOf<String>()
        fun readAttributes(tag: String): Map<String, String> = attribute.findAll(tag).associate { m ->
            m.groupValues[1].lowercase() to (m.groupValues[2].ifEmpty {
                m.groupValues[3].ifEmpty { m.groupValues[4] }
            })
        }
        videoTag.findAll(html).forEach { m ->
            val attrs = readAttributes(m.value)
            (attrs["src"] ?: attrs["data-src"])?.let(candidates::add)
        }
        metaTag.findAll(html).forEach { m ->
            val attrs = readAttributes(m.value)
            if ((attrs["property"] ?: attrs["name"] ?: attrs["itemprop"])
                    ?.lowercase() in metaNames) {
                attrs["content"]?.let(candidates::add)
            }
        }
        jsSource.findAll(html).forEach { candidates.add(it.groupValues[1]) }
        return candidates.mapNotNull { raw ->
            val cleaned = raw.trim().replace("\\/", "/").replace("&amp;", "&")
                .replace("&#38;", "&")
            val resolved = runCatching { base.resolve(cleaned) }.getOrNull() ?: return@mapNotNull null
            if (resolved.scheme !in setOf("http", "https") || resolved.host.isNullOrBlank() ||
                resolved.userInfo != null) return@mapNotNull null
            val kind = when {
                resolved.path.endsWith(".m3u8", true) -> Format.HLS
                resolved.path.endsWith(".mp4", true) -> Format.MP4
                else -> return@mapNotNull null
            }
            Media(resolved.toString(), kind)
        }.distinctBy { it.url }
    }
}
