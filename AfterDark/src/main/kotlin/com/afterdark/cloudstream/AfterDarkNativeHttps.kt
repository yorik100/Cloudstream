package com.afterdark.cloudstream

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Direct HTTPS only. Never retries an HTTP denial through another transport. */
internal object AfterDarkNativeHttps {
    const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36"
    const val ACCEPT = "*/*"
    private const val TAG = "AfterDarkNativeHttps"
    @Volatile private var modern: DirectTransport? = null

    internal interface DirectTransport {
        suspend fun get(url: String, timeoutSeconds: Long, maxBodyBytes: Int): Response
    }

    fun initialize(context: Context) {
        // Keep references to new Android APIs in a separate implementation.
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                modern = AfterDarkPlatformHttp(context.applicationContext)
            } catch (error: LinkageError) {
                Log.w(TAG, "HttpEngine indisponible : ${error.javaClass.simpleName}")
            } catch (error: Exception) {
                Log.w(TAG, "HttpEngine indisponible : ${error.javaClass.simpleName}")
            }
        }
        Log.i(TAG, "v162 : transport=${if (modern != null) "HttpEngine" else "HttpsURLConnection"} ; Tor désactivé ; WebView désactivée")
    }

    internal data class Response(
        val statusCode: Int,
        val finalUrl: String,
        val contentType: String?,
        val body: String,
        val isTruncated: Boolean,
        val mitigation: String?,
        val server: String?,
        val rayId: String?,
        val transport: String = "HttpsURLConnection",
        val protocol: String? = null,
        val cacheStatus: String? = null,
        val contentEncoding: String? = null,
    ) {
        fun header(name: String): String? = when (name.lowercase()) {
            "content-type" -> contentType
            "cf-mitigated" -> mitigation
            "server" -> server
            "cf-ray" -> rayId
            "cf-cache-status" -> cacheStatus
            "content-encoding" -> contentEncoding
            else -> null
        }
    }

    internal fun secureUrl(url: String): URI = URI(url).also {
        require(it.scheme.equals("https", true) && !it.host.isNullOrBlank() &&
            it.userInfo == null && it.port in listOf(-1, 443)) { "Invalid HTTPS URL" }
    }

    suspend fun get(url: String, timeoutSeconds: Long, maxBodyBytes: Int = 512 * 1024): Response {
        val uri = secureUrl(url)
        require(maxBodyBytes in 1..(4 * 1024 * 1024)) { "Invalid response size limit" }
        val start = System.nanoTime()
        val selected = modern
        // The compatibility transport is selected BEFORE making a request.
        // In particular, a 403 does not trigger a retry or transport change.
        val response = if (selected != null) selected.get(url, timeoutSeconds, maxBodyBytes)
            else directGet(url, timeoutSeconds, maxBodyBytes)
        Log.i(TAG, "GET ${uri.host}${uri.path} HTTP ${response.statusCode} " +
            "transport=${response.transport} protocole=${response.protocol ?: "inconnu"} " +
            "type=${response.contentType.orEmpty().substringBefore(';')} " +
            "cache=${response.cacheStatus ?: "absent"} compression=${response.contentEncoding ?: "absente"} " +
            "cf-mitigated=${response.mitigation ?: "absent"} cf-ray=${response.rayId ?: "absent"} " +
            "temps=${(System.nanoTime() - start) / 1_000_000}ms")
        if (response.statusCode == 403) {
            val explicitBlock = response.body.contains("Sorry, you have been blocked", ignoreCase = true)
            Log.w(TAG, "Accès HTTP 403 ; blocage explicite=$explicitBlock ; aucun fallback Tor/WebView")
        }
        return response
    }

    private suspend fun directGet(url: String, timeoutSeconds: Long, maxBodyBytes: Int): Response =
        runInterruptible(Dispatchers.IO) {
            var current = url
            for (redirect in 0..5) {
                secureUrl(current)
                val connection = URL(current).openConnection() as HttpsURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = (timeoutSeconds.coerceIn(1L, 120L) * 1000).toInt()
                    connection.readTimeout = connection.connectTimeout
                    connection.setRequestProperty("User-Agent", USER_AGENT)
                    connection.setRequestProperty("Accept", ACCEPT)
                    val status = connection.responseCode
                    val location = connection.getHeaderField("Location")
                    if (status in setOf(301, 302, 303, 307, 308) && location != null) {
                        if (redirect == 5) throw IOException("Too many redirects")
                        current = secureUrl(URI(current).resolve(location).toString()).toString()
                        continue
                    }
                    val bytes = ByteArrayOutputStream()
                    var truncated = false
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    stream?.use { input ->
                        val buffer = ByteArray(8192)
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
                    if (truncated && status in 200..299) throw IOException("Response exceeds $maxBodyBytes bytes")
                    return@runInterruptible Response(
                        status, current, connection.contentType, bytes.toString(Charsets.UTF_8.name()),
                        truncated, connection.getHeaderField("cf-mitigated"),
                        connection.getHeaderField("server"), connection.getHeaderField("cf-ray"),
                        cacheStatus = connection.getHeaderField("cf-cache-status"),
                        contentEncoding = connection.getHeaderField("content-encoding"),
                    )
                } finally { connection.disconnect() }
            }
            throw IOException("Too many redirects")
        }
}
