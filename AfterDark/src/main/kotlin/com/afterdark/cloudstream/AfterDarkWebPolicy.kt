package com.afterdark.cloudstream

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal object AfterDarkWebPolicy {
    const val ORIGIN = AfterDarkDomainResolver.DEFAULT_ORIGIN
    const val USER_AGENT = AfterDarkNativeHttps.USER_AGENT
    private val siteHost = URI(ORIGIN).host
    private val watch = Regex("""^/watch/(movie|tv)-([1-9]\d*)/?$""")
    private val videoPath = Regex("""\.(m3u8|mpd|mp4|m4v|webm|mkv)$""", RegexOption.IGNORE_CASE)
    private val unwanted = Regex(
        """(?:^|[./_-])(?:ads?|advert(?:ising)?|adserver|vast|preroll|teasers?|promo|trailers?|preview|sample|banners?|thumbnails?|segments?|chunks?|init)(?:\d+)?(?:[./_-]|$)""",
        RegexOption.IGNORE_CASE,
    )

    private fun https(raw: String?): URI? {
        if (raw.isNullOrBlank() || raw.length > 8192 || '\\' in raw) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.port !in setOf(-1, 443)) return null
        if (host.endsWith('.') || '.' !in host || ':' in host || host.substringAfterLast('.').none { it in 'a'..'z' } ||
            listOf(".local", ".internal", ".localhost", ".lan", ".home", ".arpa").any { host.endsWith(it) }) return null
        return uri
    }

    fun publicPage(url: String?): Boolean = https(url) != null
    fun firstParty(url: String?): Boolean = https(url)?.host.equals(siteHost, true)

    private fun params(uri: URI): Map<String,List<String>>? = runCatching {
        uri.rawQuery.orEmpty().split('&').groupBy(
            { URLDecoder.decode(it.substringBefore('='), "UTF-8") },
            { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") },
        )
    }.getOrNull()

    fun target(url: String?, request: PlaybackRequest): Boolean {
        val uri = https(url)?.takeIf { it.host.equals(siteHost, true) } ?: return false
        if (uri.rawPath.removeSuffix("/") != "/watch/${request.titleKey}") return false
        val fields = params(uri) ?: return false
        return if (request.type == "tv") {
            request.season != null && request.episode != null &&
                fields["s"] == listOf(request.season.toString()) &&
                fields["e"] == listOf(request.episode.toString())
        } else "s" !in fields && "e" !in fields
    }

    // Always reconstruct the URL from a valid type and numeric IDs.
    fun playback(data: String): PlaybackRequest? {
        if (!data.startsWith("https://")) return PlaybackRequest.decode(data)?.takeIf {
            it.type != "tv" || (it.season != null && it.episode != null)
        }
        val uri = https(data)?.takeIf { it.host.equals(siteHost, true) } ?: return null
        val match = watch.matchEntire(uri.rawPath) ?: return null
        val type = match.groupValues[1]
        val id = match.groupValues[2].toIntOrNull() ?: return null
        val fields = params(uri) ?: return null
        val season = fields["s"]?.singleOrNull()?.toIntOrNull()?.takeIf { it >= 0 }
        val episode = fields["e"]?.singleOrNull()?.toIntOrNull()?.takeIf { it > 0 }
        return PlaybackRequest(id, type, "$type-$id", season = season, episode = episode)
            .takeIf { target(data, it) }
    }

    private fun isCandidate(uri: URI): Boolean {
        val path = uri.path.orEmpty()
        return !unwanted.containsMatchIn(uri.host + path) &&
            !path.startsWith("/watch/") && !path.startsWith("/cdn-cgi/") &&
            path !in setOf("/api/streams", "/api/watch-title", "/api/subtitles")
    }

    // Keep cookies and credentials inside the normal Android WebView profile.
    private fun context(headers: Map<String, String>): Map<String, String> {
        val result = linkedMapOf("User-Agent" to USER_AGENT)
        val origin = headers.entries.firstOrNull { it.key.equals("Origin", true) }?.value
        https(origin)?.let { result["Origin"] = "https://${it.host}" }
        return result
    }

    private fun referer(value: String?, request: PlaybackRequest): String {
        if (value == null || target(value, request)) return request.watchUrl(ORIGIN)
        return https(value)?.let { "https://${it.host}/" } ?: "$ORIGIN/"
    }

    fun observed(
        url: String, request: PlaybackRequest, headers: Map<String, String> = emptyMap(),
        fromVideo: Boolean = false,
    ): ParsedSource? {
        val uri = https(url) ?: return null
        if (!isCandidate(uri)) return null
        val path = uri.path.orEmpty()
        val type = when (videoPath.find(path)?.groupValues?.get(1)?.lowercase(Locale.ROOT)) {
            "m3u8" -> "m3u8"
            "mpd" -> "mpd"
            null -> if (fromVideo || path.startsWith("/api/stream/")) "direct" else return null
            else -> "video"
        }
        val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
        return ParsedSource("Direct", "GoStrm", "Direct", url, null, null, type, false,
            referer(ref, request), context(headers), emptyList())
    }

    fun fromStreams(body: String, request: PlaybackRequest): List<ParsedSource> {
        if (body.length !in 1..524288) return emptyList()
        return GostrmProtocol.parseStreams(body, ORIGIN).mapNotNull { source ->
            val uri = https(source.url) ?: return@mapNotNull null
            if (!isCandidate(uri)) return@mapNotNull null
            val sub = source.subtitles.filter { publicPage(it.url) }.take(40).map {
                it.copy(headers = context(it.headers))
            }
            source.copy(headers = context(source.headers), referer = referer(source.referer, request), subtitles = sub)
        }.take(32)
    }
}
