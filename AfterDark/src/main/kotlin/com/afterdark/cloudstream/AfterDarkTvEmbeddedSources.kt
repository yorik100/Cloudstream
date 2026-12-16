package com.afterdark.cloudstream

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * TV guest catalog and first-party sources without /play or OAuth.
 * The APK has separate anonymous catalog endpoints. The API may still return
 * metadata without any playable links, in which case we report that precisely.
 */
internal object AfterDarkTvEmbeddedSources {
    private const val TAG = "AfterDarkTvEmbeds"
    private const val API = AfterDarkTvGuest.API_ORIGIN
    private const val UA = AfterDarkNativeHttps.USER_AGENT
    private data class Reply(val status: Int, val body: String, val ray: String?)
    data class Attempt(val sources: List<ParsedSource>, val diagnostic: String)

    private suspend fun publicGet(path: String): Reply = runInterruptible(Dispatchers.IO) {
        require(path.startsWith("/") && !path.startsWith("//") && URI(path).rawFragment == null)
        val target = URI(API + path)
        require(target.scheme == "https" && target.host == URI(API).host)
        val connection = URL(target.toString()).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 12_000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", UA)
            connection.setRequestProperty("Accept", "application/json")
            // Public TV application metadata, no device signature or Bearer.
            connection.setRequestProperty("X-App-Build", "12")
            connection.setRequestProperty("X-App-Platform", "android-tv")
            val code = connection.responseCode
            val output = ByteArrayOutputStream()
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            stream?.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 2 * 1024 * 1024) break
                    output.write(buffer, 0, count)
                }
            }
            Reply(code, output.toString("UTF-8"), connection.getHeaderField("cf-ray"))
        } finally { connection.disconnect() }
    }

    private fun candidatesFromSearch(body: String, request: PlaybackRequest): List<String> {
        val node = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val results = node.optJSONArray("items") ?: node.optJSONArray("results") ?: JSONArray()
        val ids = LinkedHashSet<String>()
        for (i in 0 until minOf(results.length(), 30)) {
            val item = results.optJSONObject(i) ?: continue
            val mediaType = item.optString("mediaType").ifBlank { item.optString("type") }
            if (mediaType.isNotBlank() && mediaType !in setOf(request.type, if (request.type == "tv") "series" else "film")) continue
            val id = item.optInt("id", -1)
            // SearchHit.id in the APK is a numeric content ID. Require the exact
            // TMDB id to prevent selecting a similarly named but different show.
            if (id != request.tmdbId) continue
            val opaque = item.optString("slug").ifBlank { item.optString("key") }
            if (opaque.matches(Regex("""[A-Za-z0-9_-]{1,120}"""))) ids += opaque
            ids += "${request.type}-${request.tmdbId}"
        }
        return ids.toList()
    }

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

        // The official TV APK's anonymous metadata API, not /play (which needs
        // a Bearer account token). Direct detail first, search only if needed.
        val typeKey = if (request.type == "tv") "tv" else "movie"
        val detailIds = LinkedHashSet<String>()
        detailIds += "$typeKey-${request.tmdbId}"
        val searchPath = "/catalog/search?query=${java.net.URLEncoder.encode(request.title, "UTF-8")}&page=1"
        try {
            val search = publicGet(searchPath)
            diagnostics += "TV catalog/search HTTP ${search.status}"
            if (search.status == 200) detailIds.addAll(candidatesFromSearch(search.body, request))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            diagnostics += "TV search : ${error.javaClass.simpleName}"
        }
        for (id in detailIds.take(3)) {
            try {
                val detail = publicGet("/catalog/titles/$id")
                diagnostics += "TV catalog/titles HTTP ${detail.status}"
                if (detail.status != 200) continue
                collect(detail.body, API, "TV catalog/titles")
                if (candidates.isNotEmpty()) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                diagnostics += "TV detail : ${error.javaClass.simpleName}"
            }
        }
        val message = diagnostics.joinToString("; ")
        return Attempt(candidates.values.toList(), if (candidates.isEmpty())
            "$message ; aucune source intégrée publique trouvée (la TV peut exiger un compte pour /play)"
            else "$message ; ${candidates.size} source(s) intégrée(s)")
    }
}
