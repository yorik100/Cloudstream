package com.afterdark.cloudstream

internal object AfterDarkRequestPolicy {
    const val LOAD_LINKS_TIMEOUT_MS = 310_000L
    const val PLAYBACK_BUDGET_MS = 300_000L
    const val BROWSER_TIMEOUT_MS = 240_000L

    // Only metadata is reusable across playback attempts. Keep signed URLs fresh.
    fun canCache(path: String): Boolean = path.startsWith("/api/explore/") ||
        path.startsWith("/api/search?") || path.startsWith("/api/titles/") ||
        path.startsWith("/api/watch-title?")
}
