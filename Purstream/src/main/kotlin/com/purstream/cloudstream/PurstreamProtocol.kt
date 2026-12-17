package com.purstream.cloudstream

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal object PurstreamProtocol {
    private val detail = Regex("""^/(movie|serie)/([1-9]\d*)(?:-[^/?#]*)?/?$""")
    private val yearPattern = Regex("""\b(?:19|20)\d{2}\b""")
    private val resolution = Regex("""(?i)\b(\d{3,4})p\b""")
    private val separators = Regex("""[\s·/_,:;-]+""")
    private val accents = Regex("""\p{M}+""")
    private val other = Regex("""[^a-z0-9-]""")

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun apiBase(origin: String) = "https://api.${URI(origin).host}/api/v1"

    fun catalogPath(type: String, page: Int): String {
        require(type == "movie" || type == "tv")
        require(page > 0)
        return "/catalog/movies?page=$page&sortBy=newest&types=$type" +
            "&categoriesIds=*&franchisesIds=*&displayMode=large&perPage=20"
    }

    fun searchPath(query: String): String? {
        val term = query.trim()
        if (term.isEmpty() || term == "." || term == "..") return null
        return "/search-bar/search/${encode(term)}"
    }

    data class Ref(val id: Int, val tv: Boolean) {
        fun detailPath(title: String): String {
            val words = Normalizer.normalize(title.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .replace(accents, "").replace(separators, "-").replace(other, "")
                .replace(Regex("-+"), "-").trim('-')
            val category = if (tv) "serie" else "movie"
            return "/$category/$id" + if (words.isEmpty()) "" else "-$words"
        }
    }

    fun ref(url: String): Ref? {
        val path = runCatching { URI(url).path }.getOrNull() ?: return null
        val match = detail.matchEntire(path) ?: return null
        return Ref(match.groupValues[2].toIntOrNull() ?: return null, match.groupValues[1] == "serie")
    }

    // Only persistent IDs go into CloudStream. Resolve the current host and the temporary
    // stream URLs at playback time, including when a previously saved entry is opened.
    data class Watch(val ref: Ref, val season: Int? = null, val episode: Int? = null) {
        init {
            require(ref.id > 0)
            if (ref.tv) require(season != null && season >= 0 && episode != null && episode > 0)
            else require(season == null && episode == null)
        }

        @OptIn(ExperimentalEncodingApi::class)
        fun path(): String {
            val payload = if (ref.tv) {
                """{"type":"tv","id":${ref.id},"season":$season,"episode":$episode}"""
            } else {
                """{"type":"movie","id":${ref.id}}"""
            }
            return "/watch/" + encode(Base64.Default.encode(payload.toByteArray(Charsets.UTF_8)))
        }

        fun streamPath(): String = if (ref.tv) {
            "/stream/${ref.id}/episode?season=$season&episode=$episode"
        } else "/stream/${ref.id}"
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun watch(raw: String): Watch? = runCatching {
        val path = URI(raw).path ?: return null
        if (!path.startsWith("/watch/") || path.length > 512) return null
        val item = JSONObject(String(Base64.Default.decode(path.removePrefix("/watch/")), Charsets.UTF_8))
        val id = item.getInt("id")
        when (item.optString("type")) {
            "movie" -> Watch(Ref(id, false))
            "tv" -> Watch(Ref(id, true), item.getInt("season"), item.getInt("episode"))
            else -> null
        }
    }.getOrNull()

    fun items(text: String): Any? {
        val envelope = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (envelope.optString("type") != "success") return null
        return envelope.optJSONObject("data")?.opt("items")?.takeUnless { it == JSONObject.NULL }
    }

    private fun JSONArray?.objects(): List<JSONObject> {
        val array = this ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun JSONObject.text(key: String): String? =
        (opt(key) as? String)?.trim()?.takeIf { it.isNotBlank() && it != "null" }

    private fun https(value: String?): String? {
        if (value == null) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        return value.takeIf {
            uri.scheme.equals("https", true) && uri.rawUserInfo == null && !uri.host.isNullOrBlank()
        }
    }

    private fun artwork(value: String?, size: String): String? {
        val url = https(value) ?: return null
        val uri = URI(url)
        // The API returns web layout presets. CloudStream uses the corresponding CDN size.
        if (uri.host == "www.themoviedb.org" && uri.path.startsWith("/t/p/")) {
            return "https://image.tmdb.org/t/p/$size/${uri.rawPath.substringAfterLast('/')}"
        }
        return url
    }

    data class Card(val ref: Ref, val title: String, val poster: String?, val year: Int?)
    data class Catalog(val cards: List<Card>, val hasNext: Boolean)

    private fun card(item: JSONObject): Card? {
        val tv = when (item.text("type")) {
            "movie" -> false
            "tv", "serie" -> true
            else -> return null
        }
        val id = item.optInt("id").takeIf { it > 0 } ?: return null
        val title = item.text("title") ?: return null
        val release = item.text("releaseDate") ?: item.text("release_date")
        val poster = item.optJSONObject("posters")?.text("large") ?: item.text("large_poster_path")
        return Card(Ref(id, tv), title, artwork(poster, "w500"),
            yearPattern.find(release.orEmpty())?.value?.toIntOrNull())
    }

    private fun cards(array: JSONArray?) = array.objects().mapNotNull(::card).distinctBy { it.ref }

    fun catalog(items: JSONObject, page: Int): Catalog {
        val rows = cards(items.optJSONArray("data"))
        val current = items.optInt("current_page", page)
        return Catalog(rows, rows.isNotEmpty() && current == page && current < items.optInt("last_page", current))
    }

    // Search groups both movies and series under "movies", alongside non-playable categories.
    fun search(items: JSONObject): List<Card> = cards(items.optJSONObject("movies")?.optJSONArray("items"))

    data class Sheet(
        val card: Card,
        val plot: String?,
        val wallpaper: String?,
        val genres: List<String>,
        val minutes: Int?,
        val rating: Int?,
    )

    fun sheet(item: JSONObject, expected: Ref): Sheet? {
        val card = card(item)?.takeIf { it.ref == expected } ?: return null
        if (!item.optBoolean("published", true)) return null
        return Sheet(
            card, item.text("overview"),
            artwork(item.optJSONObject("posters")?.text("wallpaper"), "w1280"),
            item.optJSONArray("categories").objects().mapNotNull { it.text("name") }.distinct(),
            item.optJSONObject("runtime")?.optInt("minutes")?.takeIf { it > 0 },
            item.optJSONObject("note")?.optJSONObject("tmdb")?.optInt("average")?.takeIf { it in 1..100 },
        )
    }

    data class EpisodeInfo(
        val season: Int,
        val number: Int,
        val name: String,
        val poster: String?,
        val overview: String?,
    )

    fun episodes(seasons: JSONArray): List<EpisodeInfo> = seasons.objects().flatMap { row ->
        val season = row.optInt("season", -1)
        row.optJSONArray("episodes").objects().mapNotNull { entry ->
            val number = entry.optInt("episode")
            val current = entry.optInt("season", season)
            if (current < 0 || number < 1) return@mapNotNull null
            EpisodeInfo(current, number, entry.text("name") ?: "Épisode $number",
                artwork(entry.text("poster"), "w780"), entry.text("overview"))
        }
    }.distinctBy { it.season to it.number }.sortedWith(compareBy({ it.season }, { it.number }))

    enum class Format { HLS, DASH, VIDEO }
    data class Source(val url: String, val name: String, val format: Format) {
        // A label can also include the server name and language, e.g. "pulse | 1080p | MULTI".
        val height: Int? get() = resolution.find(name)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun sources(items: JSONObject, watch: Watch): List<Source> {
        if (watch.ref.tv && (items.optInt("season", -1) != watch.season ||
                items.optInt("episode", -1) != watch.episode)) return emptyList()
        return items.optJSONArray("sources").objects().mapNotNull { source ->
            val url = https(source.text("stream_url")) ?: return@mapNotNull null
            val format = when ((source.text("format") ?: URI(url).path.substringAfterLast('.')).lowercase(Locale.ROOT)) {
                "m3u8", "hls", "application/vnd.apple.mpegurl", "application/x-mpegurl" -> Format.HLS
                "mpd", "dash", "application/dash+xml" -> Format.DASH
                "mp4", "mkv", "webm", "video/mp4" -> Format.VIDEO
                else -> return@mapNotNull null
            }
            Source(url, source.text("source_name") ?: "Source", format)
        }.distinctBy { it.url }
    }
}
