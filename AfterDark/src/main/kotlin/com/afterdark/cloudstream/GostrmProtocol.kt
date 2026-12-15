package com.afterdark.cloudstream

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** Wire format used by GoStrm's watch page (December 2026). No proof token. */
internal object GostrmProtocol {
    fun query(values: Map<String, String>): String = values.entries.joinToString("&") {
        "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
    }

    fun targetQuery(request: PlaybackRequest): String = query(linkedMapOf(
        "type" to request.type,
        "tmdb" to request.tmdbId.toString(),
    ).apply {
        if (request.type == "tv") {
            put("season", (request.season ?: 1).toString())
            put("episode", (request.episode ?: 1).toString())
        }
    })

    fun streamsQuery(request: PlaybackRequest, title: JSONObject): String {
        // A stale response must never silently select another episode.
        require(title.optString("type") == request.type)
        require(title.optInt("tmdb", -1) == request.tmdbId)
        if (request.type == "tv") {
            require(title.optInt("season", -1) == (request.season ?: 1))
            require(title.optInt("episode", -1) == (request.episode ?: 1))
        }
        val values = linkedMapOf(
            "type" to request.type,
            "tmdb" to request.tmdbId.toString(),
            "title" to (title.text("title") ?: request.title),
        )
        title.text("imdb")?.let { values["imdb"] = it }
        if (request.type == "tv") {
            values["season"] = (request.season ?: 1).toString()
            values["episode"] = (request.episode ?: 1).toString()
        } else {
            title.optInt("year", request.releaseYear ?: 0).takeIf { it > 0 }
                ?.let { values["year"] = it.toString() }
        }
        return query(values)
    }

    /** NDJSON can include empty providers, blank lines and a final line without LF. */
    fun parseStreams(body: String, origin: String): List<ParsedSource> =
        parseStreams(body.lineSequence(), origin)

    fun parseStreams(lines: Sequence<String>, origin: String): List<ParsedSource> = mergeSources(lines
        .mapNotNull { line -> runCatching { JSONObject(line.trim().removePrefix("\uFEFF")) }.getOrNull() }
        .flatMap { group ->
            val provider = group.text("source") ?: return@flatMap emptySequence()
            objects(group.optJSONArray("streams")).mapNotNull { item ->
                val url = absoluteUrl(item.text("url"), origin) ?: return@mapNotNull null
                val type = item.text("type")?.lowercase(Locale.ROOT)
                if (type !in setOf("hls", "m3u8", "mp4", "video", "direct", "embed", "iframe", "player", "dash", "mpd")) return@mapNotNull null
                ParsedSource(
                    group = provider,
                    provider = provider,
                    service = item.text("name") ?: item.text("source") ?: provider,
                    url = url,
                    quality = item.text("quality")?.uppercase(Locale.ROOT),
                    language = item.text("language")?.uppercase(Locale.ROOT),
                    type = type,
                    proxied = item.optBoolean("proxied", false),
                    referer = absoluteUrl(item.text("referer"), origin),
                    headers = headers(item.optJSONObject("headers")),
                    subtitles = parseSubtitles(item.optJSONArray("subtitles"), origin),
                )
            }
        }
    )

    private fun mergeSources(sources: Sequence<ParsedSource>): List<ParsedSource> {
        val merged = LinkedHashMap<List<String>, ParsedSource>()
        for (source in sources) {
            val key = AfterDarkSourcePolicy.sourceKey(source)
            val previous = merged[key]
            merged[key] = if (previous == null) source else previous.copy(
                subtitles = (previous.subtitles + source.subtitles)
                    .distinctBy(AfterDarkSourcePolicy::subtitleKey),
            )
        }
        return merged.values.toList()
    }

    fun parseSubtitles(array: JSONArray?, origin: String): List<ParsedSubtitle> =
        objects(array).mapNotNull { item ->
            val url = absoluteUrl(item.text("url"), origin) ?: return@mapNotNull null
            ParsedSubtitle(
                language = item.text("label") ?: item.text("lang") ?: item.text("language") ?: "Sous-titre",
                url = url,
                headers = headers(item.optJSONObject("headers")),
            )
        }.distinctBy(AfterDarkSourcePolicy::subtitleKey).toList()

    fun durationMinutes(value: String?): Int? {
        if (value == null) return null
        val hours = Regex("""^(\d+)\s*h(?:\s*(\d+)(?:\s*min)?)?$""").matchEntire(value.trim())
        if (hours != null) {
            return (hours.groupValues[1].toInt() * 60 + (hours.groupValues[2].toIntOrNull() ?: 0))
                .takeIf { it > 0 }
        }
        return Regex("""^(\d+)\s*min$""").matchEntire(value.trim())
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    fun absoluteUrl(raw: String?, origin: String): String? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            URI("${origin.trimEnd('/')}/").resolve(raw).takeIf {
                it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() && it.userInfo == null
            }?.toString()
        }.getOrNull()
    }

    private fun JSONObject.text(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf(String::isNotEmpty)

    private fun objects(array: JSONArray?): Sequence<JSONObject> = sequence {
        if (array != null) for (index in 0 until array.length()) {
            array.optJSONObject(index)?.let { yield(it) }
        }
    }

    private fun headers(node: JSONObject?): Map<String, String> {
        if (node == null) return emptyMap()
        return node.keys().asSequence().mapNotNull { key ->
            node.text(key)?.let { key to it }
        }.toMap()
    }
}
