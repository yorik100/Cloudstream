package com.afterdark.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.io.ByteArrayOutputStream
import javax.net.ssl.HttpsURLConnection

/** Anonymous same-origin APIs used by embedded players in the supplied TV APK. */
internal object AfterDarkNativeEmbedApi {
    private const val TAG = "AfterDarkNativeEmbedApi"
    private const val MAX_BYTES = 512 * 1024
    private const val UA = AfterDarkNativeHttps.USER_AGENT
    private val tokenPattern = Regex("""window\.P2\.t\s*=\s*['\"]([^'\"\\\s]{1,2048})['\"]""")

    private fun originOf(value: String): String? {
        val url = AfterDarkEmbedApiProtocol.safeUrl(value, "https://invalid.example") ?: return null
        val uri = URI(url)
        return "https://${uri.host}"
    }

    private suspend fun call(origin: String, path: String, method: String = "GET", body: String? = null,
        referer: String = origin + "/"): Pair<Int, String>? = withTimeoutOrNull(12_000L) {
        runInterruptible(Dispatchers.IO) {
            val target = URI(origin + path)
            require(target.scheme == "https" && URI(origin).host == target.host)
            val connection = URL(target.toString()).openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = method
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", UA)
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Referer", referer)
                connection.setRequestProperty("Origin", origin)
                if (body != null) {
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val content = ByteArrayOutputStream()
                val stream = if (status >= 400) connection.errorStream else connection.inputStream
                stream?.use { input ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        if (content.size() + count > MAX_BYTES) return@runInterruptible null
                        content.write(bytes, 0, count)
                    }
                }
                status to content.toString("UTF-8")
            } finally { connection.disconnect() }
        }
    }

    suspend fun resolve(source: ParsedSource, referer: String): ResolvedWebMedia? {
        val origin = originOf(source.url) ?: return null
        val url = URI(source.url)
        val path = url.rawPath.orEmpty()
        if (path.length > 250) return null
        try {
            // Moviez: /embed/movie-ID or /embed/serie-ID -> the same host's JSON endpoint.
            val moviez = AfterDarkEmbedApiProtocol.moviezCataloguePath(source.url)
            if (moviez != null) {
                val result = call(origin, moviez, referer = source.url)
                if (result?.first == 200) {
                    val candidates = AfterDarkEmbedApiProtocol.parse(result.second, origin)
                    for (candidate in candidates.take(10)) {
                        if (!AfterDarkEmbedApiProtocol.hlsOrVideo(candidate.url)) continue
                        val valid = AfterDarkMediaProbe.validate(ResolvedWebMedia(
                            candidate.url, source.url, source.headers + mapOf("User-Agent" to UA), candidate.type))
                        if (valid != null) return valid
                    }
                }
            }
            // Filecode player: POST /api/stream with a code supplied by the embed URL.
            val filecode = AfterDarkEmbedApiProtocol.fileCode(source.url)
            if (filecode != null) {
                val payload = JSONObject().put("filecode", filecode).put("device", "web").toString()
                val result = call(origin, "/api/stream", "POST", payload, source.url)
                if (result?.first == 200) {
                    val candidates = AfterDarkEmbedApiProtocol.parse(result.second, origin)
                    for (candidate in candidates.take(10)) {
                        if (!AfterDarkEmbedApiProtocol.hlsOrVideo(candidate.url)) continue
                        val valid = AfterDarkMediaProbe.validate(ResolvedWebMedia(
                            candidate.url, source.url, source.headers + mapOf("User-Agent" to UA), candidate.type))
                        if (valid != null) return valid
                    }
                }
            }
            // Some embeds publish a short-lived window.P2.t. Read the HTML as text,
            // then POST only that public page token back to the SAME embed host.
            val page = try {
                app.get(source.url, headers = mapOf("User-Agent" to UA),
                    referer = referer, cacheTime = 0, timeout = 8L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (page != null && page.code == 200) {
                val token = tokenPattern.find(page.text.take(256_000))?.groupValues?.getOrNull(1)
                if (token != null) {
                    val result = call(origin, "/api/v2/stream", "POST", JSONObject().put("t", token).toString(), source.url)
                    if (result?.first == 200) {
                        val candidates = AfterDarkEmbedApiProtocol.parse(result.second, origin)
                        for (candidate in candidates.take(10)) {
                            if (!AfterDarkEmbedApiProtocol.hlsOrVideo(candidate.url)) continue
                            val valid = AfterDarkMediaProbe.validate(ResolvedWebMedia(
                                candidate.url, source.url, source.headers + mapOf("User-Agent" to UA), candidate.type))
                            if (valid != null) return valid
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Embed API native non disponible sur ${url.host}: ${error.javaClass.simpleName}")
        }
        return null
    }
}
