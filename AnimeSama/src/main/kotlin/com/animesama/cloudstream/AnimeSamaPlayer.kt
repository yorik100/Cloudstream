package com.animesama.cloudstream

import android.util.Log
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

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
        val variant: Int = 1, val backup: Boolean = false,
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
    } catch (e: Exception) {
        ASDebug.log("PLAYER EXCEPTION ${e.javaClass.simpleName}")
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
            ASDebug.log("HTTP ${if (body == null) "GET" else "POST"} route=${URI(url).path.split('/').take(3).joinToString("/")} code=${response.code} redirect=${response.headers["Location"] != null}")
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
        ASDebug.log("RESOLVE success=${data.optBoolean("success")} candidates=${data.optJSONArray("play_candidates")?.length() ?: 0}")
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

    private suspend fun playable(source: Source): Boolean {
        val format = when (source.type) {
            Type.HLS -> AnimeSamaMedia.Format.HLS
            Type.MP4 -> AnimeSamaMedia.Format.MP4
            Type.EMBED -> return false
        }
        val sameSite = local(URI(source.url))
        val status = AnimeSamaMedia.check(http, source.url, source.referer, source.headers, format, sameSite)
        ASDebug.log("PLAYABLE type=${source.type} backup=${source.backup} host=${ASDebug.host(source.url)} status=$status")
        if (sameSite && status == AnimeSamaMedia.Status.LIMITED) throw Stop(Result.LIMITED)
        return status == AnimeSamaMedia.Status.VALID
    }

    // Follow only the declared player route. Never pass the session cookie or
    // the signed frame URL to an external host, even after multiple redirects.
    private suspend fun fallback(raw: String, frame: String): Source? {
        ASDebug.log("BACKUP start present=${raw.isNotBlank()}")
        var embed = absolute(raw, frame) ?: return null
        val visited = mutableSetOf(frame)
        while (true) {
            val sameSite = local(embed)
            if (sameSite && playerUrl(embed.toString()) == null) return null
            val direct = when {
                embed.path.endsWith(".m3u8", true) -> Type.HLS
                embed.path.endsWith(".mp4", true) -> Type.MP4
                else -> null
            }
            if (direct != null) {
                return Source(embed.toString(), direct, if (sameSite) frame else "$origin/",
                    mediaHeaders(embed), backup = true)
            }
            if (!sameSite) break
            val url = embed.toString()
            if (visited.size > 3 || !visited.add(url)) return null
            val response = request(url, frame) ?: return null
            val next = response.location ?: Jsoup.parse(response.text).select("iframe[src]")
                .singleOrNull()?.attr("src") ?: return null
            embed = absolute(next, url) ?: return null
        }
        if (embed.host != "ansembed.net" && !embed.host.endsWith(".ansembed.net")) {
            return Source(embed.toString(), Type.EMBED, "$origin/", headers, backup = true)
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
        return Source(media.toString(), type, "$host/", headers + ("Origin" to host), backup = true)
    }

    private suspend fun sign(episode: Int, rank: Int, csrf: String): String? {
        val signUrl = "$origin/api/player/sign/" + path.removePrefix("/catalogue/")
        val response = request(signUrl, origin + path,
            JSONObject().put("ep", episode).put("lecteur", rank), csrf)?.json() ?: return null
        ASDebug.log("SIGN rank=$rank ok=${response.optBoolean("ok")} urlPresent=${response.optString("url").isNotBlank()}")
        if (!response.optBoolean("ok")) return null
        return playerUrl(response.optString("url"))
    }

    private suspend fun reader(frame: String, emit: suspend (Source) -> Boolean) {
        val player = request(frame, origin + path) ?: return
        val body = Jsoup.parse(player.text).body()
        ASDebug.log("FRAME html=${player.text.length} redirect=${player.location != null} fallback=${body.hasAttr("data-fallback-url")} resolve=${body.hasAttr("data-resolve-url")} token=${body.hasAttr("data-resolve-token")}")

        // Prefer a usable HLS fallback immediately; an MP4 fallback must wait
        // until any HLS candidate declared by the same reader has been tested.
        // This is per-reader only: readers 1, 2 and 3 remain independent.
        val backup = attempt { fallback(player.location ?: body.attr("data-fallback-url"), frame) }
        ASDebug.log("BACKUP result type=${backup?.type} host=${backup?.let { ASDebug.host(it.url) }}")
        if (backup?.type == Type.HLS && playable(backup) && emit(backup)) return
        val endpoint = absolute(body.attr("data-resolve-url"))
        val token = body.attr("data-resolve-token")
        if (endpoint != null && local(endpoint) && endpoint.rawPath == "/api/player/resolve" && token.isNotBlank()) {
            val data = try {
                request(endpoint.toString(), frame, JSONObject().put("token", token).put("force", false))?.json()
            } catch (stop: Stop) {
                Log.w("AnimeSamaPlayer", "Résolveur indisponible : ${stop.reason}, secours conservé")
                null
            }
            if (data != null) {
                for (source in candidates(data, frame).sortedBy { it.type != Type.HLS }) {
                    if (playable(source) && emit(source)) return
                }
            }
        }
        // A confirmed HLS candidate has now had priority; MP4 is a fallback.
        if (backup?.type == Type.MP4 && playable(backup) && emit(backup)) return
        // An embed is never sent as a video URL. The provider must extract
        // real media and probe it before accepting the fallback.
        if (backup?.type == Type.EMBED) emit(backup)
    }

    suspend fun play(
        index: Int, skip: Set<Int> = emptySet(),
        emit: suspend (Int, Source) -> Boolean,
    ): Result {
        ASDebug.log("PLAY index=$index skip=$skip csrf=${page.csrf != null}")
        val csrf = page.csrf ?: return Result.UNAVAILABLE
        val row = page.players.getOrNull(index) ?: return Result.UNAVAILABLE
        val found = AtomicBoolean(false)
        var expired = false
        // Sign serially. A quota stops further requests; a rejected reader does not.
        // Complete each signed reader before signing the next; preserve session cookies.
        try {
            coroutineScope {
                val slots = Semaphore(3)
                for (player in row.filter { it.signed && !it.removed && it.rank !in skip }.distinctBy { it.rank }) {
                    ASDebug.log("READER START rank=${player.rank}")
                    slots.acquire()
                    val frame = try {
                        sign(page.episodeNumber(index), player.rank, csrf)
                    } catch (stop: Stop) {
                        Log.i("AnimeSamaPlayer", "Signature lecteur ${player.rank} : ${stop.reason}")
                        slots.release()
                        // Expiry can affect a single reader; still attempt the
                        // remaining published readers. Stop on a true quota hit.
                        if (stop.reason != Result.EXPIRED) throw stop
                        expired = true
                        continue
                    }
                    ASDebug.log("READER SIGN rank=${player.rank} frame=${frame != null}")
                    if (frame == null) {
                        Log.i("AnimeSamaPlayer", "Lecteur ${player.rank} : signature sans URL exploitable")
                        slots.release()
                        continue
                    }
                    val session = this@AnimeSamaPlayer
                    run {
                        try {
                            var accepted = 0
                            // A remote frame can fail independently of the others.
                            // Do not let a Stop from reader 1 cancel the coroutine
                            // scope and prevent the already signed readers 2/3.
                            val delivered = try {
                                attempt {
                                    session.reader(frame) { source ->
                                        emit(player.rank, source).also { ASDebug.log("READER EMIT rank=${player.rank} type=${source.type} backup=${source.backup} accepted=$it"); if (it) { found.set(true); accepted++ } }
                                    }
                                }
                            } catch (stop: Stop) {
                                Log.w("AnimeSamaPlayer", "Lecteur ${player.rank} : réponse ${stop.reason} isolée")
                                null
                            }
                            ASDebug.log("READER END rank=${player.rank} accepted=$accepted error=${delivered == null}")
                            Log.i("AnimeSamaPlayer", "Lecteur ${player.rank} : " +
                                "sourcesAcceptées=$accepted erreur=${delivered == null}")
                        } finally {
                            slots.release()
                        }
                    }
                }
            }
        } catch (stop: Stop) {
            return stop.reason
        }
        // Preserve other working readers even if one signing request expired.
        return when {
            expired -> Result.EXPIRED
            found.get() -> Result.PLAYED
            else -> Result.UNAVAILABLE
        }
    }

    companion object {
        private val jwSource = Regex("""\bplayer\.setup\s*\(\s*\{[^}]{0,1024}?\bsources\s*:\s*\[\s*\{\s*file\s*:\s*['"]([^'"]+)['"]""")
    }
}
