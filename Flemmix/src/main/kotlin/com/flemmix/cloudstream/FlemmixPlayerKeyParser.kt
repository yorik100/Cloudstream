package com.flemmix.cloudstream

import org.jsoup.Jsoup

/** Extracts the page-provided _fx_k value. This is not present in libs.js. */
internal object FlemmixPlayerKeyParser {
    private val assignment = Regex(
        """(?:\bwindow\s*(?:\.\s*_fx_k|\[\s*['"]_fx_k['"]\s*])|\b(?:const|let|var)\s+_fx_k)\s*=\s*(['"])([^'"\r\n]{1,2048})\1""",
    )

    fun extract(html: String): String? = Jsoup.parse(html)
        .select("script:not([src])")
        .asSequence()
        .mapNotNull { assignment.find(it.data())?.groupValues?.getOrNull(2) }
        .firstOrNull { it.isNotBlank() && !it.contains('\\') }
}
