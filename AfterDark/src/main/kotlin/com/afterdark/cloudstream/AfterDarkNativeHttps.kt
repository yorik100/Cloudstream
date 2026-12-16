package com.afterdark.cloudstream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.IOException
import android.util.Log
import kotlinx.coroutines.CancellationException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Minimal independent HTTPS transport for the one-time GoStrm origin probe.
 *
 * CloudStream's shared app.get() injects its own default User-Agent, even if a
 * caller removes User-Agent from its local map. That made the old HTTP probe
 * different from a successful `curl https://gostrm.mom/` request.
 *
 * Keep the registry/GitHub requests and media playback on their existing
 * clients. This only handles the first-party HTTPS validation GET, without
 * CloudStream default headers, shared cookies, interceptors or caching.
 *
 * Note: this uses Android's TLS stack, not libcurl. Even with identical HTTP
 * headers, TLS and network fingerprints can still differ from desktop curl.
 */
internal object AfterDarkNativeHttps {
    // v149: use the Chrome Windows UA confirmed by the direct GoStrm API test.
    // Keep the other headers and the independent HTTPS transport unchanged.
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"
    const val ACCEPT = "*/*"

    internal data class Response(
        val statusCode: Int,
        val finalUrl: String,
        val contentType: String?,
        val body: String,
        val isTruncated: Boolean,
        val mitigation: String?,
        val server: String?,
        val rayId: String?,
    ) {
        fun header(name: String): String? = when (name.lowercase()) {
            "content-type" -> contentType
            "cf-mitigated" -> mitigation
            "server" -> server
            "cf-ray" -> rayId
            else -> null
        }
    }

    /** Direct first; on a 403 from an explicitly published GoStrm origin,
     * bootstrap Tor inside the plugin and retry over a Tor exit circuit.
     * Once selected, the SAME Tor network transport is also used for playback
     * APIs, never the CloudStream-wide client or TMDB. */
    suspend fun get(
        url: String,
        timeoutSeconds: Long,
        maxBodyBytes: Int = 512 * 1024,
    ): Response {
        if (AfterDarkEmbeddedTor.prefersTor(url)) {
            return AfterDarkEmbeddedTor.get(url, timeoutSeconds, maxBodyBytes)
        }
        val direct = directGet(url, timeoutSeconds, maxBodyBytes)
        if (direct.statusCode != 403 || !AfterDarkEmbeddedTor.permits(url)) return direct
        Log.i("AfterDarkNativeHttps", "GoStrm HTTP 403 ; tentative réseau Tor embarqué")
        return try {
            AfterDarkEmbeddedTor.get(url, timeoutSeconds, maxBodyBytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (error: Exception) {
            Log.w("AfterDarkNativeHttps", "Tor indisponible après HTTP 403 ; repli sur la vérification classique", error)
            direct
        }
    }

    private suspend fun directGet(
        url: String,
        timeoutSeconds: Long,
        maxBodyBytes: Int,
    ): Response = runInterruptible(Dispatchers.IO) {
        require(url.startsWith("https://", ignoreCase = true)) { "Only HTTPS is supported" }
        require(maxBodyBytes in 1..(4 * 1024 * 1024)) { "Invalid response size limit" }

        val connection = URL(url).openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.connectTimeout = (timeoutSeconds * 1_000).coerceIn(1_000, 120_000).toInt()
            connection.readTimeout = (timeoutSeconds * 1_000).coerceIn(1_000, 120_000).toInt()

            // Explicit override: no CloudStream default User-Agent and no
            // browser-only headers such as Accept-Language or Referer.
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", ACCEPT)
            // Avoid content-encoding ambiguity on different Android versions.
            connection.setRequestProperty("Accept-Encoding", "identity")

            val statusCode = connection.responseCode
            val stream = if (statusCode >= 400) connection.errorStream else connection.inputStream
            val bytes = ByteArrayOutputStream()
            var truncated = false
            stream?.use { input ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val remaining = maxBodyBytes - bytes.size()
                    if (count > remaining) {
                        if (remaining > 0) bytes.write(buffer, 0, remaining)
                        truncated = true
                        break
                    }
                    bytes.write(buffer, 0, count)
                }
            }
            if (truncated && statusCode in 200..299) {
                throw IOException("GoStrm HTML/JSON response exceeds $maxBodyBytes bytes")
            }

            // The home SPA and JSON API both use UTF-8.
            Response(
                statusCode = statusCode,
                finalUrl = connection.url.toString(),
                contentType = connection.getHeaderField("Content-Type"),
                body = bytes.toString(Charsets.UTF_8.name()),
                isTruncated = truncated,
                mitigation = connection.getHeaderField("cf-mitigated"),
                server = connection.getHeaderField("Server"),
                rayId = connection.getHeaderField("cf-ray"),
            )
        } finally {
            connection.disconnect()
        }
    }
}
