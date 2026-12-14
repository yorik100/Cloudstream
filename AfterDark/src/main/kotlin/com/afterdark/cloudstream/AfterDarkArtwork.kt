package com.afterdark.cloudstream

/** Portrait artwork URLs, equivalent to the TMDB poster_path used by Frembed. */
internal object AfterDarkArtwork {
    fun imageUrl(path: String?, size: String = "w500"): String? {
        val value = path?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (value.startsWith("https://image.tmdb.org/t/p/")) return value
        // A TMDB poster_path is a single absolute path, not a remote IMDb
        // backdrop URL or a protocol-relative address.
        if (!value.startsWith("/") || value.startsWith("//") ||
            value.contains('\\') || value.contains('?') || value.contains('#')) return null
        return "https://image.tmdb.org/t/p/$size$value"
    }

    /** Local, fail-open artwork choice. This function performs no HTTP requests
     * and cannot block Home or Search if TMDB is unavailable.
     */
    fun posterForItem(
        portraitPath: String?,
        cachedPortrait: String?,
        originalPoster: String?,
        originalImage: String?,
        originalBackdrop: String?,
    ): String? = imageUrl(portraitPath) ?: cachedPortrait
        ?: originalPoster ?: originalImage ?: originalBackdrop

}
