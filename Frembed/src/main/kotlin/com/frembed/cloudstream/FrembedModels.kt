package com.frembed.cloudstream

import java.net.URLDecoder
import java.net.URLEncoder

data class FrembedPlaybackRequest(
    val tmdbId: Int,
    val type: String,
    val season: Int? = null,
    val episode: Int? = null,
    val players: FrembedPlayers = FrembedPlayers(),
    val slug: String? = null,
) {
    fun encode(): String {
        val values = linkedMapOf(
            "tmdbId" to tmdbId.toString(),
            "type" to type,
        )
        season?.let { values["season"] = it.toString() }
        episode?.let { values["episode"] = it.toString() }
        slug?.takeIf { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) }
            ?.let { values["slug"] = it }

        players.free?.let { values["free"] = it.toString() }
        players.vip?.let { values["vip"] = it.toString() }

        return values.entries.joinToString("&") { (key, value) ->
            "${urlEncode(key)}=${urlEncode(value)}"
        }
    }

    companion object {
        fun decode(data: String): FrembedPlaybackRequest? {
            val values = data.split("&")
                .mapNotNull { part ->
                    val index = part.indexOf('=')
                    if (index <= 0) return@mapNotNull null
                    runCatching {
                        urlDecode(part.substring(0, index)) to urlDecode(part.substring(index + 1))
                    }.getOrNull()
                }
                .toMap()

            val tmdbId = values["tmdbId"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val type = values["type"]?.takeIf { it == "movie" || it == "tv" }
                ?: return null

            val season = values["season"]?.toIntOrNull()
            val episode = values["episode"]?.toIntOrNull()

            if (type == "tv" && (season == null || season < 0 || episode == null || episode <= 0)) return null

            return FrembedPlaybackRequest(
                tmdbId = tmdbId,
                type = type,
                season = season,
                episode = episode,
                players = FrembedPlayers(
                    free = values["free"]?.toBooleanStrictOrNull(),
                    vip = values["vip"]?.toBooleanStrictOrNull(),
                ),
                slug = values["slug"]?.takeIf { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) },
            )
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8")

        private fun urlDecode(value: String): String =
            URLDecoder.decode(value, "UTF-8")
    }
}
