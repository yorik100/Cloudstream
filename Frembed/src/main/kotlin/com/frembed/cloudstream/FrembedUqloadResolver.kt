package com.frembed.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/** HTTP-only handling of media explicitly supplied by the Uqload player.
 * Do not fabricate authorization, run scripts or retry a refused resource with
 * alternative identities. A promotional-only response is unavailable natively. */
internal object FrembedUqloadResolver {
    private const val TAG = "FrembedUqload"
    private const val TIMEOUT_SECONDS = 10L
    private const val HTML_LIMIT = 512 * 1024
    data class Media(val url: String, val referer: String, val headers: Map<String, String>)

    private fun host(url: String): String = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    private fun readPrefix(response: com.lagradost.nicehttp.NiceResponse, max: Int): ByteArray? =
        response.body?.byteStream()?.use { input ->
            val buffer = ByteArray(max)
            var size = 0
            while (size < max) {
                val n = input.read(buffer, size, max-size)
                if (n <= 0) break
                size += n
            }
            buffer.copyOf(size)
        }

    private suspend fun validMedia(media: Media, expectedMinutes: Int?): Boolean {
        val duration = FrembedUqloadMediaPolicy.durationSeconds { offset ->
            val response = app.get(
                url = media.url,
                headers = media.headers + ("Range" to "bytes=$offset-${offset + FrembedUqloadMediaPolicy.chunkSize - 1}"),
                referer = media.referer,
                cacheTime = 0,
                timeout = TIMEOUT_SECONDS,
            )
            val range = Regex("""bytes\s+(\d+)-\d+/(?:\d+|\*)""", RegexOption.IGNORE_CASE)
                .matchEntire(response.headers["Content-Range"].orEmpty().trim())
                ?.groupValues?.get(1)?.toLongOrNull()
            if (!((offset == 0L && response.code == 200) || (response.code == 206 && range == offset))) {
                response.body?.close()
                return@durationSeconds null
            }
            readPrefix(response, FrembedUqloadMediaPolicy.chunkSize)
        }
        val valid = duration != null && FrembedUqloadMediaPolicy.plausibleDuration(duration, expectedMinutes)
        Log.i(TAG, "MP4 host=${host(media.url)} durationSeconds=${duration?.toLong()} accepted=$valid")
        return valid
    }

    suspend fun resolve(url: String, requestHeaders: Map<String, String>, expectedMinutes: Int? = null): Media? =
        withTimeoutOrNull(25_000L) {
            val mediaHeaders = requestHeaders.filterKeys { it.equals("User-Agent", true) }
                .plus("Accept" to "*/*")
            try {
                // A direct MP4 explicitly returned by the site is already a candidate.
                if (FrembedUqloadMediaPolicy.isExplicitMp4(url)) {
                    val media = Media(url, "", mediaHeaders)
                    return@withTimeoutOrNull media.takeIf { validMedia(it, expectedMinutes) }
                }
                val page = app.get(url = url, headers = requestHeaders, referer = "", cacheTime = 0, timeout = TIMEOUT_SECONDS)
                if (page.code !in 200..299) {
                    Log.w(TAG, "Page Uqload refusée host=${host(url)} status=${page.code}")
                    page.body?.close()
                    return@withTimeoutOrNull null
                }
                val finalUrl = page.url
                val contentType = page.headers["Content-Type"].orEmpty()
                if (contentType.startsWith("video/mp4", true)) {
                    page.body?.close()
                    val media = Media(url, "", mediaHeaders)
                    return@withTimeoutOrNull media.takeIf { validMedia(it, expectedMinutes) }
                }
                val bytes = readPrefix(page, HTML_LIMIT+1) ?: return@withTimeoutOrNull null
                if (FrembedUqloadMediaPolicy.hasFtyp(bytes)) {
                    val media = Media(url, "", mediaHeaders)
                    return@withTimeoutOrNull media.takeIf { validMedia(it, expectedMinutes) }
                }
                if (bytes.size > HTML_LIMIT) {
                    Log.w(TAG, "Page Uqload trop volumineuse host=${host(finalUrl)}")
                    return@withTimeoutOrNull null
                }
                val doc = org.jsoup.Jsoup.parse(bytes.toString(Charsets.UTF_8), finalUrl)
                val candidates = LinkedHashSet<String>()
                doc.select("video[src], video source[src]").forEach { node ->
                    FrembedUqloadMediaPolicy.mediaUrl(finalUrl, node.attr("src"))?.let(candidates::add)
                }
                doc.select("script:not([src])").forEach { script ->
                    candidates += FrembedUqloadMediaPolicy.declaredUrls(finalUrl, script.data())
                }
                for (candidate in candidates.take(6)) {
                    val media = Media(candidate, finalUrl, mediaHeaders)
                    val valid = try { validMedia(media, expectedMinutes) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { false }
                    if (valid) return@withTimeoutOrNull media
                }
                Log.w(TAG, "Aucun MP4 natif validé host=${host(finalUrl)} candidats=${candidates.size}")
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Résolution native échouée host=${host(url)} erreur=${error.javaClass.simpleName}")
                null
            }
        }
}
