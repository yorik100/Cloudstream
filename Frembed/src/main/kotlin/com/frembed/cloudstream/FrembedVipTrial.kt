package com.frembed.cloudstream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** One explicitly supplied HLS URL, for a native transport/reader trial only.
 * No discovery of VIP URLs, ad/session emulation, browser cookies, spoofed
 * headers, retries, or alternative requests after refusal. Not a general resolver.
 */
internal object FrembedVipTrial {
    private const val TEST_MOVIE_ID = 620
    private const val TEST_URL = "https://free.finepulfe.xyz/movies/620-cw7mb/master.m3u8"
    private const val MAX_PREFIX = 8192L

    data class Result(val status: String, val url: String? = null)

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun classify(code: Int, prefix: String): String {
        if (code != 200) return "HTTP $code"
        val lines = prefix.removePrefix("\uFEFF").lineSequence()
            .map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.firstOrNull() != "#EXTM3U") return "HTTP 200, réponse non HLS"
        if (lines.none { it.startsWith("#EXT-X-STREAM-INF:") || it.startsWith("#EXTINF:") }) {
            return "HTTP 200, manifeste non reconnu"
        }
        return "HTTP 200, HLS reconnu"
    }

    suspend fun probe(request: FrembedPlaybackRequest): Result? {
        if (request.type != "movie" || request.tmdbId != TEST_MOVIE_ID) return null
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(TEST_URL).get().build()
                client.newCall(req).execute().use { response ->
                    val prefix = if (response.code == 200) response.peekBody(MAX_PREFIX).string() else ""
                    val status = classify(response.code, prefix)
                    Result(status, TEST_URL.takeIf { status == "HTTP 200, HLS reconnu" })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result("Erreur réseau (${e.javaClass.simpleName})")
            }
        }
    }
}
