package com.animesama.cloudstream

import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI

/** One anonymous session per playback. Signed addresses never enter the episode cache. */
internal class AnimeSamaPlayer(
    private val http: Requests,
    private val origin: String,
    private val path: String,
    private val page: AnimeSamaParser.SeasonPage,
) {
    enum class Result { PLAYED, UNAVAILABLE, EXPIRED, LIMITED }
    enum class Type { HLS, MP4, EMBED }
    data class Subtitle(val language: String, val url: String)
    data class Source(
        val url: String, val type: Type, val referer: String,
        val headers: Map<String, String>, val subtitles: List<Subtitle> = emptyList(),
    )
    private data class Reply(val text: String, val location: String? = null) {
        fun json() = runCatching { JSONObject(text) }.getOrNull()
    }

    private val cookies = page.cookies.toMutableMap()
    private val base = URI(origin)
    private val headers = AnimeSamaDomainResolver.HEADERS + ("Accept" to "*/*")
    private val apiHeaders = headers + mapOf("Origin" to origin, "X-Requested-With" to "XMLHttpRequest")
    private class Stop(val reason: Result) : Exception()

    /** Network failures belong to this reader only. Quotas and cancellation apply to the whole attempt. */
    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Stop) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun absolute(relative: String, against: String = origin): URI? {
        if (relative.isBlank()) return null
        return runCatching { URI(against).resolve(relative.trim()).normalize() }.getOrNull()?.takeIf {
            it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null &&
                it.port in listOf(-1, 443) && it.fragment == null
        }
    }

    private fun local(uri: URI) = uri.rawAuthority == base.rawAuthority
    private fun playerUrl(raw: String): String? = absolute(raw)?.takeIf {
        local(it) && (it.rawPath == "/player" || it.rawPath.startsWith("/player/"))
    }?.toString()

    // Only the site's own endpoints receive its cookies. Follow no automatic
    // redirects, in particular on /player/embed which points at another host.
    private suspend fun request(
        url: String, referer: String, body: JSONObject? = null, csrf: String? = null,
    ): Reply? = attempt {
        if (!local(absolute(url) ?: return@attempt null)) return@attempt null
        val response = if (body == null) {
            http.get(url, headers = headers, referer = referer, cookies = cookies,
                allowRedirects = false, cacheTime = 0, timeout = 8L)
        } else {
            val postHeaders = if (csrf == null) apiHeaders else apiHeaders + ("X-CSRF-Token" to csrf)
            http.post(url, headers = postHeaders, referer = referer, cookies = cookies,
                json = body, allowRedirects = false, cacheTime = 0, timeout = if (csrf == null) 15L else 8L)
        }
        try {
            cookies.putAll(response.cookies)
            when {
                response.code == 429 -> throw Stop(Result.LIMITED)
                csrf != null && response.code in setOf(401, 403, 419) -> throw Stop(Result.EXPIRED)
                response.code in 300..399 -> Reply("", response.headers["Location"])
                response.code in 200..299 -> Reply(response.text)
                else -> null
            }
        } finally {
            response.body.close()
        }
    }

    private fun mediaHeaders(uri: URI): Map<String, String> {
        if (!local(uri)) return headers
        if (cookies.isEmpty()) return headers + ("Origin" to origin)
        val cookie = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return headers + mapOf("Origin" to origin, "Cookie" to cookie)
    }

    private fun candidates(data: JSONObject, frame: String): List<Source> {
        if (!data.optBoolean("success")) return emptyList()
        val rows = data.optJSONArray("play_candidates")
        val sources = mutableListOf<Source>()
        for (index in 0..minOf(8, rows?.length() ?: 0)) {
            val row = if (index == 0) data else rows?.optJSONObject(index - 1) ?: continue
            val url = absolute(row.optString("play_url", ""), frame) ?: continue
            val type = when (row.optString("media_type").lowercase()) {
                "mp4" -> Type.MP4
                "hls" -> Type.HLS
                else -> continue
            }
            val subtitles = row.optJSONArray("subtitles") ?: data.optJSONArray("subtitles")
            val tracks = (0 until (subtitles?.length() ?: 0)).mapNotNull { i ->
                val item = subtitles?.optJSONObject(i) ?: return@mapNotNull null
                val track = absolute(item.optString("url", ""), frame) ?: return@mapNotNull null
                Subtitle(item.optString("label").ifBlank { item.optString("lang", "Français") }, track.toString())
            }
            sources += Source(url.toString(), type, if (local(url)) frame else "$origin/", mediaHeaders(url), tracks)
        }
        return sources.distinctBy { it.url }
    }

    // Some successful API responses point to a 502 page. Read a bounded
    // prefix even when the server ignores Range, then close the connection.
    private suspend fun playable(source: Source): Boolean = attempt {
        val response = http.get(source.url, headers = source.headers + ("Range" to "bytes=0-511"),
            referer = source.referer, allowRedirects = !local(URI(source.url)), cacheTime = 0, timeout = 8L)
        try {
            if (response.code == 429 && local(URI(source.url))) throw Stop(Result.LIMITED)
            if (!response.isSuccessful) return@attempt false
            val prefix = withContext(Dispatchers.IO) {
                response.okhttpResponse.peekBody(64).bytes().toString(Charsets.ISO_8859_1)
            }
            when (source.type) {
                Type.HLS -> prefix.trimStart().startsWith("#EXTM3U")
                Type.MP4 -> prefix.startsWith("ftyp", 4) || prefix.startsWith("styp", 4)
                Type.EMBED -> false
            }
        } finally {
            response.body.close()
        }
    } == true

    private suspend fun fallback(location: String): Source? {
        val embed = absolute(location) ?: return null
        if (local(embed)) return null
        if (embed.host != "ansembed.net" && !embed.host.endsWith(".ansembed.net")) {
            return Source(embed.toString(), Type.EMBED, "$origin/", headers)
        }
        // This player is not registered in CloudStream. Only read the file
        // inside its JW Player source list, never arbitrary links or scripts.
        val html = attempt {
            http.get(embed.toString(), referer = "$origin/", headers = headers,
                cacheTime = 0, timeout = 8L).text
        } ?: return null
        val file = jwSource.find(html)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        val media = absolute(file, embed.toString()) ?: return null
        val type = when {
            media.path.endsWith(".m3u8", true) -> Type.HLS
            media.path.endsWith(".mp4", true) -> Type.MP4
            else -> return null
        }
        val host = "https://${embed.rawAuthority}"
        return Source(media.toString(), type, "$host/", headers + ("Origin" to host))
    }

    private suspend fun reader(episode: Int, rank: Int, csrf: String, emit: suspend (Source) -> Boolean): Boolean {
        val signUrl = "$origin/api/player/sign/" + path.removePrefix("/catalogue/")
        val response = request(signUrl, origin + path,
            JSONObject().put("ep", episode).put("lecteur", rank), csrf)?.json() ?: return false
        if (!response.optBoolean("ok")) return false
        val frame = playerUrl(response.optString("url")) ?: return false
        val player = request(frame, origin + path) ?: return false
        val body = Jsoup.parse(player.text).body()

        // The site's resolver can spend over 10 seconds on a failed lookup
        // for an embed whose own playlist works. Try that playlist first.
        // Leave other third-party embeds to CloudStream if native resolution fails.
        val location = player.location ?: playerUrl(body.attr("data-fallback-url"))?.let { url ->
            request(url, frame)?.location
        }
        val backup = location?.let { fallback(it) }
        if (backup != null && backup.type != Type.EMBED && playable(backup) && emit(backup)) return true

        val endpoint = absolute(body.attr("data-resolve-url"))
        val token = body.attr("data-resolve-token")
        if (endpoint != null && local(endpoint) && endpoint.rawPath == "/api/player/resolve" && token.isNotBlank()) {
            val data = request(endpoint.toString(), frame,
                JSONObject().put("token", token).put("force", false))?.json()
            if (data != null) {
                for (source in candidates(data, frame)) {
                    if (playable(source) && emit(source)) return true
                }
            }
        }
        return backup != null && backup.type == Type.EMBED && emit(backup)
    }

    suspend fun play(index: Int, emit: suspend (Int, Source) -> Boolean): Result {
        val csrf = page.csrf ?: return Result.UNAVAILABLE
        val row = page.players.getOrNull(index) ?: return Result.UNAVAILABLE
        try {
            for (player in row.filter { it.signed }.distinctBy { it.rank }) {
                if (reader(page.episodeNumber(index), player.rank, csrf) { emit(player.rank, it) })
                    return Result.PLAYED
            }
        } catch (stop: Stop) {
            return stop.reason
        }
        return Result.UNAVAILABLE
    }

    companion object {
        private val jwSource = Regex("""\bplayer\.setup\s*\(\s*\{[^}]{0,1024}?\bsources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+)['"]""")
    }
}
