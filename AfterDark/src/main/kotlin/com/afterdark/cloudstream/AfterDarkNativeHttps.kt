package com.afterdark.cloudstream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.IOException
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
    // Deliberately minimal curl-like headers, instead of a fictitious Chrome UA
    // or CloudStream's globally injected default UA.
    const val USER_AGENT = "curl/8.5.0"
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

    suspend fun get(
        url: String,
        timeoutSeconds: Long,
        maxBodyBytes: Int = 512 * 1024,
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
