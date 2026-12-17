package com.afterdark.cloudstream

import android.util.Log
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * First-party GoStrm watch/streams source lookup, without OAuth or a browser.
 * The Android TV catalog only provides metadata; it is not a video API.
 */
internal object AfterDarkTvEmbeddedSources {
    private const val TAG = "AfterDarkTvEmbeds"
    data class Attempt(val sources: List<ParsedSource>, val diagnostic: String)

    /** Route reproduite de la conversion /embed/movie-ID ou /embed/serie-ID
     * par le client Android TV, et non de la route OAuth `/play`.
     */
    internal fun publicEmbedPath(request: PlaybackRequest): String {
        require(request.tmdbId > 0)
        val id = request.tmdbId
        return if (request.type == "tv") {
            val season = (request.season ?: 1).coerceIn(0, 999)
            val episode = (request.episode ?: 1).coerceIn(1, 999)
            "/api/series?id=$id&idType=tmdb&sa=$season&epi=$episode"
        } else {
            "/api/films?id=$id&idType=tmdb"
        }
    }

    suspend fun discover(request: PlaybackRequest, webOrigin: String): Attempt {
        val diagnostics = ArrayList<String>()
        val candidates = LinkedHashMap<List<String>, ParsedSource>()
        fun collect(body: String, origin: String, route: String) {
            val embedPage = if (request.type == "tv") {
                "$webOrigin/embed/serie-${request.tmdbId}?sa=${request.season ?: 1}&epi=${request.episode ?: 1}"
            } else {
                "$webOrigin/embed/movie-${request.tmdbId}"
            }
            val parsed = AfterDarkEmbedApiProtocol.parse(body, origin, request)
            parsed.forEach { source ->
                // The TV resolver fetches /api/films and /api/series with the
                // embed page as context. Do not send api.gstrm.mom/ as the
                // Referer to a third-party player when JSON does not specify it.
                val actual = if (source.referer == "$origin/") {
                    source.copy(referer = embedPage)
                } else source
                candidates[AfterDarkSourcePolicy.sourceKey(actual)] = actual
            }
            Log.i(TAG, "$route : ${parsed.size} lien(s) intégré(s) trouvé(s)")
        }

        // A genuine guest source family observed in the TV APK's native embed
        // client: /api/films and /api/series. The old v162 only tried the
        // account-backed /play, then a Cloudflare-blocked web watch-title.
        // Try the independent TV API host first, without requiring OAuth.
        val publicPath = publicEmbedPath(request)
        try {
            val reply = AfterDarkTvGuest.publicEmbedCatalogue(publicPath)
            diagnostics += "TV ${publicPath.substringBefore('?')} ${reply.diagnostic}"
            if (reply.status == 200) {
                collect(reply.body, AfterDarkTvGuest.API_ORIGIN, "TV ${publicPath.substringBefore('?')}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            diagnostics += "TV embeds : ${error.javaClass.simpleName}"
        }
        if (candidates.isNotEmpty()) return Attempt(candidates.values.toList(), diagnostics.joinToString("; "))

        // The original embed conversion makes this request against the embed
        // provider's host. Use the actual GoStrm host only as a second choice;
        // don't require its home page to return 200 before probing the route.
        if (webOrigin != AfterDarkTvGuest.API_ORIGIN) {
            try {
                val result = AfterDarkNativeHttps.get("$webOrigin$publicPath", 12L, 512 * 1024)
                diagnostics += "Web ${publicPath.substringBefore('?')} HTTP ${result.statusCode}"
                if (result.statusCode == 200) {
                    collect(result.body, webOrigin, "Web ${publicPath.substringBefore('?')}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnostics += "Web embeds : ${error.javaClass.simpleName}"
            }
        }
        if (candidates.isNotEmpty()) return Attempt(candidates.values.toList(), diagnostics.joinToString("; "))

        // The current GoStrm root can be 403 while a first-party API endpoint
        // is independently reachable. Don't require a successful GET on / first.
        try {
            val path = "/api/watch-title?${GostrmProtocol.targetQuery(request)}"
            val response = AfterDarkNativeHttps.get("$webOrigin$path", 12L, 512 * 1024)
            diagnostics += "Web watch-title HTTP ${response.statusCode}"
            if (response.statusCode == 200) {
                val title = runCatching { JSONObject(response.body) }.getOrNull()
                if (title != null) {
                    collect(response.body, webOrigin, "Web watch-title")
                    val query = runCatching { GostrmProtocol.streamsQuery(request, title) }.getOrNull()
                    if (query != null) {
                        val streams = AfterDarkNativeHttps.get("$webOrigin/api/streams?$query", 30L, 4 * 1024 * 1024)
                        diagnostics += "Web streams HTTP ${streams.statusCode}"
                        if (streams.statusCode == 200) collect(streams.body, webOrigin, "Web streams")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            diagnostics += "Web : ${error.javaClass.simpleName}"
        }
        if (candidates.isNotEmpty()) return Attempt(candidates.values.toList(), diagnostics.joinToString("; "))

        // The official APK's /catalog/search and /catalog/titles return only
        // metadata (TitleDetail: id, type, title, backdrop, overview, seasons,
        // cast...). There is no source or embed URL in that schema. The old
        // code repeatedly downloaded these JSON documents then falsely
        // described the result as an empty player list. Stop those calls.
        val message = diagnostics.joinToString("; ")
        return Attempt(emptyList(),
            "$message ; aucune source depuis les routes publiques d'embed ; " +
                "les routes /play et /ads/session sont authentifiées dans l'APK")
    }
}
