package com.animesama.cloudstream

import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/** Validate a bounded prefix. A 200 response may still be an HTML error page. */
internal object AnimeSamaMedia {
    enum class Format { HLS, MP4, DASH, VIDEO }
    enum class Status { VALID, INVALID, LIMITED }

    fun matches(prefix: String, format: Format): Boolean {
        val mp4 = prefix.startsWith("ftyp", 4) || prefix.startsWith("styp", 4) ||
            prefix.startsWith("moov", 4) || prefix.startsWith("mdat", 4) || prefix.startsWith("free", 4)
        val text = prefix.removePrefix("\u00ef\u00bb\u00bf").trimStart()
        return when (format) {
            Format.HLS -> text.startsWith("#EXTM3U") && ("#EXT-X-" in text || "#EXTINF:" in text)
            Format.MP4 -> mp4
            Format.DASH -> text.startsWith("<MPD") || (text.startsWith("<?xml") && "<MPD" in text)
            Format.VIDEO -> mp4 || prefix.startsWith("\u001a\u0045\u00df\u00a3") // WebM / Matroska
        }
    }

    suspend fun check(
        http: Requests, url: String, referer: String, headers: Map<String, String>,
        format: Format, sameSite: Boolean = false,
    ): Status {
        val uri = runCatching { URI(url) }.getOrNull() ?: return Status.INVALID
        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null)
            return Status.INVALID
        suspend fun probe(ranged: Boolean): Pair<Status, Int> {
            val requestHeaders = if (ranged) headers + ("Range" to "bytes=0-511")
                else headers - "Range"
            val response = http.get(url, headers = requestHeaders,
                referer = referer, allowRedirects = !sameSite, cacheTime = 0, timeout = 8L)
            try {
                ASDebug.log("MEDIA HTTP host=${ASDebug.host(url)} format=$format range=$ranged code=${response.code}")
                return when {
                    response.code == 429 -> Status.LIMITED to response.code
                    !response.isSuccessful -> Status.INVALID to response.code
                    else -> {
                        val prefix = withContext(Dispatchers.IO) {
                            response.okhttpResponse.peekBody(512).bytes().toString(Charsets.ISO_8859_1)
                        }
                        (if (matches(prefix, format)) Status.VALID else Status.INVALID) to response.code
                    }
                }
            } finally {
                response.body.close()
            }
        }
        return try {
            val (status, code) = probe(ranged = true)
            // Several CDNs reject Range requests even though the same source
            // plays on the website. Do not confuse 403/405/416 for dead media.
            if (status == Status.INVALID && code in setOf(400, 403, 405, 416)) {
                probe(ranged = false).first
            } else status
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ASDebug.log("MEDIA EXCEPTION host=${ASDebug.host(url)} ${e.javaClass.simpleName}")
            Status.INVALID
        }
    }
}
