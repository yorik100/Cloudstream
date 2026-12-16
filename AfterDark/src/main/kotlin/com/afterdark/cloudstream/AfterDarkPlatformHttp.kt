package com.afterdark.cloudstream

import android.annotation.TargetApi
import android.content.Context
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Standard Android platform HTTP engine, isolated from the legacy class loader path. */
@TargetApi(34)
internal class AfterDarkPlatformHttp(context: Context) : AfterDarkNativeHttps.DirectTransport {
    private val engine = HttpEngine.Builder(context)
        .setUserAgent(AfterDarkNativeHttps.USER_AGENT)
        .build()
    private val executor = Executors.newSingleThreadExecutor()

    override suspend fun get(url: String, timeoutSeconds: Long, maxBodyBytes: Int): AfterDarkNativeHttps.Response =
        withTimeoutOrNull(timeoutSeconds.coerceIn(1L, 120L) * 1000) {
            suspendCancellableCoroutine { continuation ->
                val bytes = ByteArrayOutputStream()
                var redirects = 0
                var completed = false
                fun fail(error: Throwable) {
                    if (!completed) {
                        completed = true
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
                fun finish(info: UrlResponseInfo, truncated: Boolean) {
                    if (completed) return
                    if (truncated && info.httpStatusCode in 200..299) {
                        fail(IOException("Response exceeds $maxBodyBytes bytes"))
                        return
                    }
                    val headers = info.headers.asMap
                    fun header(name: String): String? = headers.entries
                        .firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
                    val response = AfterDarkNativeHttps.Response(
                        info.httpStatusCode, info.url, header("content-type"),
                        bytes.toString(Charsets.UTF_8.name()), truncated,
                        header("cf-mitigated"), header("server"), header("cf-ray"),
                        transport = "HttpEngine", protocol = info.negotiatedProtocol.takeIf { it.isNotBlank() },
                        cacheStatus = header("cf-cache-status"), contentEncoding = header("content-encoding"),
                    )
                    completed = true
                    if (continuation.isActive) continuation.resume(response)
                }
                val callback = object : UrlRequest.Callback() {
                    override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String) {
                        try {
                            if (++redirects > 5) throw IOException("Too many redirects")
                            AfterDarkNativeHttps.secureUrl(URI(info.url).resolve(newLocationUrl).toString())
                            request.followRedirect()
                        } catch (e: Exception) { fail(e); request.cancel() }
                    }
                    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                        request.read(ByteBuffer.allocateDirect(8192))
                    }
                    override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer) {
                        byteBuffer.flip()
                        val available = byteBuffer.remaining()
                        val count = minOf(available, maxBodyBytes - bytes.size())
                        if (count > 0) {
                            val chunk = ByteArray(count)
                            byteBuffer.get(chunk)
                            bytes.write(chunk)
                        }
                        if (count < available) {
                            finish(info, true)
                            request.cancel()
                        } else {
                            byteBuffer.clear()
                            request.read(byteBuffer)
                        }
                    }
                    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) { finish(info, false) }
                    override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: HttpException) { fail(error) }
                    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) { fail(IOException("HTTP request canceled")) }
                }
                val request = engine.newUrlRequestBuilder(url, executor, callback)
                    .setHttpMethod("GET")
                    .setCacheDisabled(true)
                    .addHeader("Accept", AfterDarkNativeHttps.ACCEPT)
                    .build()
                continuation.invokeOnCancellation { request.cancel() }
                request.start()
            }
        } ?: throw IOException("HTTPS request timeout")
}
