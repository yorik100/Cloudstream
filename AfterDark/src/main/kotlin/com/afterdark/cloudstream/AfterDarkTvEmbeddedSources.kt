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

    suspend fun discover(request: PlaybackRequest, webOrigin: String): Attempt {
        val diagnostics = ArrayList<String>()
        val candidates = LinkedHashMap<List<String>, ParsedSource>()
        fun collect(body: String, origin: String, route: String) {
            val parsed = AfterDarkEmbedApiProtocol.parse(body, origin, request)
            parsed.forEach { candidates[AfterDarkSourcePolicy.sourceKey(it)] = it }
            Log.i(TAG, "$route : ${parsed.size} lien(s) intégré(s) trouvé(s)")
        }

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
            "$message ; catalogue TV = métadonnées uniquement, /play et /ads/session " +
                "nécessitent un jeton Bearer dans l'APK fourni")
    }
}
