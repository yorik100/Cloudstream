package com.afterdark.cloudstream

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Independent interoperability implementation of the public, anonymous embed
 * source formats observed in the supplied GoStrm TV APK. No copied app code,
 * embedded credentials, login or browser process.
 */
internal object AfterDarkEmbedApiProtocol {
    private val videoSuffix = Regex("""\.(?:m3u8|mp4|m4v|webm|mkv|mpd)(?:$|[?#])""", RegexOption.IGNORE_CASE)
    private val deniedSuffix = Regex("""\.(?:jpg|jpeg|png|gif|webp|svg|ico|css|js|woff2?|ttf|vtt|srt)(?:$|[?#])""", RegexOption.IGNORE_CASE)
    private val directKeys = setOf("url", "src", "file", "embed", "iframe", "streaming_url", "stream_url", "hls", "mp4", "video_url", "play_url")
    private val branches = setOf("streams", "sources", "links", "embeds", "players", "videos", "results", "data", "items", "detail", "media", "episodes", "seasons", "link", "vf", "vo", "vostfr", "vf_fr", "vost", "languages", "langs")
    private val linkKey = Regex("""link\d*(?:_?(?:vostfr|vo|vf))?""", RegexOption.IGNORE_CASE)
    private val filecode = Regex("""^/(?:e|v|embed|f|file)/([A-Za-z0-9_-]{3,80})(?:/)?$|^/embed-([A-Za-z0-9_-]{3,80})(?:\.html)?$""", RegexOption.IGNORE_CASE)

    /** Refuse unsafe/internal URLs from untrusted catalog JSON. */
    fun safeUrl(raw: String?, base: String): String? {
        if (raw.isNullOrBlank() || raw.length > 4096) return null
        return runCatching {
            val candidate = raw.trim().replace("\\/", "/")
            // Avoid interpreting arbitrary JSON strings (titles, ids) as URLs.
            if (!candidate.startsWith("https://", true) &&
                !candidate.startsWith("/") && !candidate.startsWith("./")) return@runCatching null
            val uri = if (candidate.startsWith("//")) URI("https:$candidate")
                else URI(base.trimEnd('/') + "/").resolve(candidate)
            val host = uri.host?.lowercase(Locale.ROOT) ?: return@runCatching null
            if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443) ||
                host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") ||
                host.endsWith(".internal") || host.matches(Regex("""\d{1,3}(?:\.\d{1,3}){3}""")) ||
                host.contains(':') || deniedSuffix.containsMatchIn(uri.rawPath.orEmpty())) null
            else uri.toString()
        }.getOrNull()
    }

    fun fileCode(embedUrl: String): String? = runCatching {
        val path = URI(embedUrl).path.orEmpty()
        val matched = filecode.matchEntire(path) ?: return@runCatching null
        (matched.groupValues[1].ifBlank { matched.groupValues[2] })
    }.getOrNull()

    /** The APK rewrites /embed/movie-ID and /embed/serie-ID to the same host's API. */
    fun moviezCataloguePath(embedUrl: String): String? {
        val uri = runCatching { URI(embedUrl) }.getOrNull() ?: return null
        val match = Regex("""^/embed/(movie|serie)-(\d{1,10})/?$""").matchEntire(uri.path.orEmpty())
            ?: return null
        val id = match.groupValues[2]
        if (match.groupValues[1] == "movie") return "/api/films?id=$id&idType=tmdb"
        val params = runCatching { uri.rawQuery.orEmpty().split('&').mapNotNull {
            val key = it.substringBefore('=')
            val value = it.substringAfter('=', "")
            if (key in setOf("sa", "epi") && value.matches(Regex("""\d{1,3}"""))) key to value else null
        }.toMap() }.getOrDefault(emptyMap())
        val season = params["sa"] ?: "1"
        val episode = params["epi"] ?: "1"
        return "/api/series?id=$id&idType=tmdb&sa=$season&epi=$episode"
    }

    fun hlsOrVideo(url: String): Boolean = videoSuffix.containsMatchIn(url) ||
        runCatching { URI(url).path.orEmpty().contains("/stream/") }.getOrDefault(false)

    /** Supports JSON groups and the official TV StreamLink shape, not just NDJSON. */
    fun parse(body: String, origin: String, request: PlaybackRequest? = null): List<ParsedSource> {
        if (body.isBlank() || body.length > 4 * 1024 * 1024) return emptyList()
        val results = LinkedHashMap<List<String>, ParsedSource>()
        // Preserve the existing GoStrm JSON-lines parser when receiving its own format.
        GostrmProtocol.parseStreams(body, origin).forEach { results[AfterDarkSourcePolicy.sourceKey(it)] = it }
        val root: Any = runCatching { JSONObject(body) as Any }.getOrNull()
            ?: runCatching { JSONArray(body) as Any }.getOrNull()
            ?: return results.values.toList()
        var visited = 0
        fun visit(node: Any?, depth: Int, label: String, season: Int?, episode: Int?) {
            if (node == null || depth > 12 || ++visited > 400) return
            if (node is JSONArray) {
                for (i in 0 until minOf(node.length(), 100)) visit(node.opt(i), depth + 1, label, season, episode)
                return
            }
            if (node !is JSONObject) {
                val url = safeUrl(node as? String, origin) ?: return
                if (!hlsOrVideo(url) && !label.startsWith("link", true) && label !in directKeys) return
                val source = ParsedSource("TV intégré", label.ifBlank { "GoStrm" }, "TV intégré",
                    url, null, null, if (hlsOrVideo(url)) "direct" else "embed", false,
                    origin + "/", emptyMap(), emptyList())
                results[AfterDarkSourcePolicy.sourceKey(source)] = source
                return
            }
            // Avoid mixing S01E02 with other episodes and movie/TV sources.
            fun numeric(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key ->
                val value = node.opt(key)
                when (value) {
                    is Number -> value.toInt()
                    is String -> value.toIntOrNull()
                    else -> null
                }
            }
            val currentSeason = numeric("season", "seasonNumber", "sa") ?: season
            val currentEpisode = numeric("episode", "episodeNumber", "epi", "number") ?: episode
            if (request?.type == "tv" &&
                ((currentSeason != null && currentSeason != (request.season ?: 1)) ||
                    (currentEpisode != null && currentEpisode != (request.episode ?: 1)))) return
            val service = sequenceOf("name", "source", "provider", "service", "label")
                .mapNotNull { node.optString(it).takeIf(String::isNotBlank) }.firstOrNull() ?: label
            val quality = node.optString("quality").takeIf(String::isNotBlank)
            val language = node.optString("language").takeIf(String::isNotBlank)
            val referer = safeUrl(node.optString("referer").takeIf(String::isNotBlank), origin) ?: origin + "/"
            // The official embed resolver may carry a server-issued, temporary
            // x-play-grant. Preserve it for same-origin URLs only, never send
            // grants from one video host to a different provider or CDN.
            val headers = node.optJSONObject("headers")?.let { obj ->
                obj.keys().asSequence().filter {
                    it.equals("User-Agent", true) || it.equals("Referer", true) ||
                        it.equals("Origin", true) || it.equals("X-Play-Grant", true)
                }.mapNotNull { key ->
                    obj.optString(key).takeIf { it.isNotBlank() && it.length <= 2048 &&
                        it.none { char -> char == '\n' || char == '\r' } }
                        ?.let { key to it }
                }.toMap()
            }.orEmpty()
            for (key in node.keys()) {
                val value = node.opt(key)
                val lower = key.lowercase(Locale.ROOT)
                if (lower in directKeys || linkKey.matches(lower)) {
                    val raw = value as? String
                    val url = safeUrl(raw, origin)
                    if (url != null && (hlsOrVideo(url) || lower in setOf("embed", "iframe", "streaming_url", "stream_url", "url", "src", "file", "hls", "mp4") || linkKey.matches(lower))) {
                        val sameHost = runCatching { URI(url).host.equals(URI(origin).host, true) }.getOrDefault(false)
                        val scopedHeaders = if (sameHost) headers else headers.filterKeys {
                            !it.equals("X-Play-Grant", true) && !it.equals("Origin", true)
                        }
                        val serverGrant = node.optString("grant").takeIf {
                            sameHost && URI(url).path.orEmpty().contains("/api/stream/") &&
                                it.length in 12..1024 && it.all { c -> c.isLetterOrDigit() || c in "-_.~" }
                        }
                        val mediaHeaders = if (serverGrant != null && scopedHeaders.keys.none { it.equals("X-Play-Grant", true) })
                            scopedHeaders + ("X-Play-Grant" to serverGrant) else scopedHeaders
                        val source = ParsedSource("TV intégré", service.ifBlank { key }, "TV intégré", url,
                            quality, language, if (hlsOrVideo(url)) "direct" else "embed", false,
                            referer, mediaHeaders, emptyList())
                        results[AfterDarkSourcePolicy.sourceKey(source)] = source
                    }
                }
                if (lower in branches || linkKey.matches(lower)) {
                    if (value is JSONObject || value is JSONArray) visit(value, depth + 1, service.ifBlank { key }, currentSeason, currentEpisode)
                }
            }
        }
        visit(root, 0, "GoStrm", null, null)
        return results.values.toList()
    }
}
