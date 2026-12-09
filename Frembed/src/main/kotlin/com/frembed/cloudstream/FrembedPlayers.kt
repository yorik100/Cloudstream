package com.frembed.cloudstream

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.net.URI

data class FrembedPlayers(val free: Boolean? = null, val vip: Boolean? = null) {
    val available: Boolean get() = free == true || vip == true
}

internal enum class FrembedPlayer {
    SITE, VIP, FREE;

    fun offered(players: FrembedPlayers): Boolean = when (this) {
        SITE -> players.free != false || players.vip != false
        VIP -> players.vip != false
        FREE -> players.free != false
    }

    fun url(origin: String, request: FrembedPlaybackRequest): String = when {
        this != FREE -> origin + titlePath(request.type, request.tmdbId) + "#regarder"
        request.type == "movie" -> "$origin/embed/movie/${request.tmdbId}"
        else -> "$origin/embed/serie/${request.tmdbId}?sa=${request.season}&epi=${request.episode}"
    }

    companion object {
        fun titlePath(type: String, tmdbId: Int): String =
            "/${if (type == "movie") "movies" else "tv-show"}/cloudstream/$tmdbId"
    }
}

internal object FrembedAvailability {
    private val seasonsField = Regex(""""(?:seasons|initialSeasons)"\s*:\s*(?=\[)""")

    fun fromTitle(html: String): Map<Int, Map<Int, FrembedPlayers>>? {
        for (script in Jsoup.parse(html).select("script")) {
            val source = script.data().trim()
            if (!source.contains("seasons", ignoreCase = true)) continue
            val payload = if (source.startsWith("self.__next_f.push(")) {
                val argument = source.substringAfter('(').substringBeforeLast(')')
                runCatching { JSONArray(argument).getString(1) }.getOrNull() ?: continue
            } else source
            for (marker in seasonsField.findAll(payload)) {
                val seasons = runCatching {
                    JSONTokener(payload.substring(marker.range.last + 1)).nextValue() as? JSONArray
                }.getOrNull() ?: continue
                val result = mutableMapOf<Int, Map<Int, FrembedPlayers>>()
                for (i in 0 until seasons.length()) {
                    val season = seasons.optJSONObject(i) ?: continue
                    val number = season.optInt("sa", -1)
                    if (number < 0) continue
                    val entries = season.optJSONArray("episodes") ?: continue
                    episodes(entries)?.let { result[number] = it }
                }
                if (result.isNotEmpty()) return result
            }
        }
        return null
    }

    fun episodes(entries: JSONArray): Map<Int, FrembedPlayers>? {
        val result = mutableMapOf<Int, FrembedPlayers>()
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val number = entry.optInt("epi", 0)
            if (number <= 0 || (!entry.has("hasLinks") && !entry.has("hasVip"))) continue
            result[number] = FrembedPlayers(entry.flag("hasLinks"), entry.flag("hasVip"))
        }
        return result.takeIf { it.isNotEmpty() || entries.length() == 0 }
    }

    fun inMovieCatalogue(root: JSONObject, tmdbId: Int): Boolean? {
        val entries = root.optJSONObject("result")?.optJSONArray("items") ?: return null
        return (0 until entries.length()).any { i ->
            entries.optJSONObject(i)?.optString("tmdb") == tmdbId.toString()
        }
    }

    fun JSONObject.flag(key: String): Boolean? = if (isNull(key)) null else optBoolean(key)
}

internal object FrembedWebOnlyHost {
    fun isUqloadName(name: String): Boolean =
        name.lowercase().filter(Char::isLetterOrDigit).contains("uqload")

    fun isUqloadUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.host?.let(::isUqloadName) == true) return true
        return uri.query.orEmpty().split('&').any { part ->
            part.substringBefore('=') in listOf("host", "server") &&
                isUqloadName(part.substringAfter('=', ""))
        }
    }
}
