package com.afterdark.cloudstream

/** Extract an explicit Cloudflare error number without logging page content. */
internal object AfterDarkHttpErrorDiagnostic {
    private val errorCode = Regex(
        """\berror\s*(?:code\s*)?[:#-]?\s*(1[0-9]{3})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val taggedCode = Regex(
        """<[^>]*\bclass\s*=\s*["'][^"']*\bcf-error-code\b[^"']*["'][^>]*>\s*(1[0-9]{3})\s*<""",
        RegexOption.IGNORE_CASE,
    )
    private val tags = Regex("""<[^>]+>""")
    private val nonContent = Regex("""<!--.*?-->|<(script|style)\b[^>]*>.*?</\1\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun cloudflareCode(html: String): String? {
        val markup = nonContent.replace(html.take(65_536), " ")
        return taggedCode.find(markup)?.groupValues?.get(1)
            ?: errorCode.find(tags.replace(markup, " "))?.groupValues?.get(1)
    }
}
