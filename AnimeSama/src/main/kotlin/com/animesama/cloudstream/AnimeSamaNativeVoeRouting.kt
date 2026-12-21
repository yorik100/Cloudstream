package com.animesama.cloudstream

/**
 * Recognise VOE's rotating hosts without implementing a second video extractor.
 * The actual decode/stream extraction is delegated to CloudStream's native Voe.
 */
internal object AnimeSamaNativeVoeRouting {
    // Current VOE alias seen in Anime-Sama's own player API.
    // Exact/suffix matching prevents lookalike domains from being accepted.
    fun isKnownAlias(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h == "teresapoliticallearn.com" || h.endsWith(".teresapoliticallearn.com")
    }

    /** Avoid a needless network probe on known other reader families. */
    fun isKnownNonVoe(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h == "ansembed.net" || h.endsWith(".ansembed.net") ||
            h.startsWith("uqload.") || h.contains(".uqload.") ||
            h.startsWith("strm") && h.contains(".uqload.")
    }

    /** Identify a future VOE alias from its own page branding, not its URL. */
    fun isVoePage(html: String): Boolean {
        val head = html.take(200_000)
        return Regex("""(?is)<title[^>]*>\s*VOE\s*(?:[|:\u2013\u2014-]|</title>)""").containsMatchIn(head) ||
            Regex("""(?is)<meta\b[^>]*\bcontent\s*=\s*['\"]\s*VOE\s*\|\s*Content Delivery Network""").containsMatchIn(head) ||
            Regex("""(?is)<meta\b[^>]*(?:og:site_name|application-name)[^>]*\bcontent\s*=\s*['\"]\s*VOE\b""").containsMatchIn(head) ||
            Regex("""(?is)<meta\b[^>]*\bcontent\s*=\s*['\"]\s*VOE\b[^>]*(?:og:site_name|application-name)""").containsMatchIn(head)
    }
}
