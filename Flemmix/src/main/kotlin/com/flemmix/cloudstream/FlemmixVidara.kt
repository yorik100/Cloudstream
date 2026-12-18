package com.flemmix.cloudstream

import java.net.URI
import org.json.JSONObject

/** A response containing only an error must never reach the strict CloudStream DTO. */
internal object FlemmixVidara {
    data class Media(
        val url: String? = null,
        val reason: String,
        val tracks: List<Pair<String, String>> = emptyList(),
    )

    private fun JSONObject.text(key: String) = (opt(key) as? String)
        ?.trim()?.takeUnless { it.isBlank() || it.equals("null", true) }

    private fun address(origin: String, value: String): String? = runCatching {
        val uri = URI("$origin/").resolve(value)
        uri.toString().takeIf {
            uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && uri.path.orEmpty().trim('/').isNotEmpty()
        }
    }.getOrNull()

    fun parse(status: Int, body: String, origin: String): Media {
        val state = "Vidara HTTP $status"
        if (status == 404) return Media(reason = "$state · introuvable")
        if (status !in 200..299) return Media(reason = state)
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return Media(reason = "$state · JSON non reconnu")
        val data = root.optJSONObject("data")
        val nodes = listOfNotNull(data, root)
        if (nodes.any { it.text("error")?.equals("Video not found", true) == true }) {
            return Media(reason = "$state · vidéo introuvable")
        }
        if (nodes.any { obj ->
                obj.opt("success") == false || obj.opt("error") == true ||
                    obj.optJSONObject("error") != null || obj.text("error") != null
            }) return Media(reason = "$state · erreur du lecteur")
        val url = nodes.asSequence()
            .flatMap { sequenceOf(it.text("streaming_url"), it.text("streamingUrl")) }
            .filterNotNull()
            .mapNotNull { address(origin, it) }
            .firstOrNull()
            ?: return Media(reason = "$state · adresse vidéo absente ou invalide")
        val subtitles = data?.optJSONArray("subtitles") ?: root.optJSONArray("subtitles")
        val tracks = mutableListOf<Pair<String, String>>()
        if (subtitles != null) {
            for (i in 0 until minOf(subtitles.length(), 80)) {
                val sub = subtitles.optJSONObject(i) ?: continue
                val path = sub.text("file_path") ?: continue
                val dest = address(origin, path) ?: continue
                tracks += (sub.text("language") ?: "Sous-titres") to dest
            }
        }
        return Media(url, "$state · flux reçu", tracks.distinct())
    }
}
