package com.animesama.cloudstream

import java.net.URI

/**
 * VOE's temporary domains change regularly, so no hostname belongs in this
 * detector. Recognise a *candidate* by the /e/<video-id> player URL shape,
 * and fall back to VOE-branded document metadata for other URL shapes.
 *
 * This does not extract streams or claim that every /e/ URL is VOE. The
 * definitive check remains CloudStream's own native Voe.getUrl callback.
 */
internal object AnimeSamaNativeVoeRouting {
    private val playerPath = Regex("""^/e/[A-Za-z0-9_-]{6,128}/?$""")

    fun isVoeEmbedCandidate(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) &&
            !parsed.host.isNullOrBlank() && parsed.userInfo == null &&
            playerPath.matches(parsed.rawPath.orEmpty())
    }

    /** Evidence from the HTTP-redirected page, not from its changing host. */
    fun isVoePage(html: String): Boolean {
        val head = html.take(200_000)
        return Regex("""(?is)<title[^>]*>\s*VOE\s*(?:[|:\u2013\u2014-]|</title>)""").containsMatchIn(head) ||
            Regex("""(?is)<meta\b[^>]*\bcontent\s*=\s*['\"]\s*VOE\s*\|\s*Content Delivery Network""").containsMatchIn(head) ||
            Regex("""(?is)<meta\b[^>]*(?:og:site_name|application-name)[^>]*\bcontent\s*=\s*['\"]\s*VOE\b""").containsMatchIn(head) ||
            Regex("""(?is)<meta\b[^>]*\bcontent\s*=\s*['\"]\s*VOE\b[^>]*(?:og:site_name|application-name)""").containsMatchIn(head)
    }
}
