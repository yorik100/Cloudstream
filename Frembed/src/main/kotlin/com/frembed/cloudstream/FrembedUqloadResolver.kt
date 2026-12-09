package com.frembed.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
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
    private const val PLAYLIST_LIMIT = 2 * 1024 * 1024
    data class Media(
        val url: String,
        val referer: String,
        val headers: Map<String, String>,
        val type: ExtractorLinkType = ExtractorLinkType.VIDEO,
    )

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

    // Direct HLS must also work in the external player. Fetch it without a
    // website Referer and use the same headers for validation and playback.
    private suspend fun publicPlaylist(url: String, headers: Map<String, String>): Pair<String, List<String>>? {
        val response = app.get(url, headers = headers, cacheTime = 0, timeout = TIMEOUT_SECONDS)
        if (response.code != 200) {
            Log.w(TAG, "HLS manifeste refusé host=${host(url)} status=${response.code}")
            response.body.close()
            return null
        }
        val bytes = readPrefix(response, PLAYLIST_LIMIT + 1) ?: return null
        if (bytes.size > PLAYLIST_LIMIT) {
            Log.w(TAG, "HLS manifeste trop volumineux host=${host(url)}")
            return null
        }
        val lines = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            .lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        return (response.url to lines).takeIf { lines.firstOrNull() == "#EXTM3U" }
    }

    private suspend fun hlsMedia(url: String, headers: Map<String, String>, expectedMinutes: Int?): Media? {
        val (base, playlist) = publicPlaylist(url, headers) ?: return null
        val variant = playlist.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
        val segments = if (variant < 0) playlist else {
            val path = playlist.getOrNull(variant + 1)?.takeUnless { it.startsWith("#") } ?: return null
            val child = FrembedUqloadMediaPolicy.mediaUrl(base, path) ?: return null
            publicPlaylist(child, headers)?.second ?: return null
        }
        val duration = FrembedUqloadMediaPolicy.playlistDuration(segments)
        val valid = duration != null && FrembedUqloadMediaPolicy.plausibleDuration(duration, expectedMinutes)
        Log.i(TAG, "HLS host=${host(url)} durationSeconds=${duration?.toLong()} accepted=$valid")
        return Media(url, "", headers, ExtractorLinkType.M3U8).takeIf { valid }
    }

    suspend fun resolve(url: String, requestHeaders: Map<String, String>, expectedMinutes: Int? = null): Media? =
        withTimeoutOrNull(25_000L) {
            val mediaHeaders = requestHeaders.filterKeys { it.equals("User-Agent", true) }
                .plus("Accept" to "*/*")
            try {
                if (FrembedUqloadMediaPolicy.isHlsUrl(url)) {
                    return@withTimeoutOrNull hlsMedia(url, mediaHeaders, expectedMinutes)
                }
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
                if (contentType.contains("mpegurl", true)) {
                    page.body.close()
                    return@withTimeoutOrNull hlsMedia(finalUrl, mediaHeaders, expectedMinutes)
                }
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
                var unpackedCount = 0
                doc.select("script:not([src])").forEach { script ->
                    val raw = script.data().ifBlank { script.html() }
                    candidates += FrembedUqloadMediaPolicy.declaredUrls(finalUrl, raw)
                    // Decode ordinary packed JavaScript as text, as AfterDark does.
                    // Never execute the script or reconstruct authorization tokens.
                    val unpacked = runCatching {
                        JsUnpacker(raw).takeIf { it.detect() }?.unpack()
                    }.getOrNull()
                    if (!unpacked.isNullOrBlank() && unpacked != raw && unpacked.length <= PLAYLIST_LIMIT) {
                        unpackedCount++
                        candidates += FrembedUqloadMediaPolicy.declaredUrls(finalUrl, unpacked)
                    }
                }
                val ordered = candidates.sortedByDescending(FrembedUqloadMediaPolicy::isHlsUrl)
                Log.i(TAG, "Uqload candidats=${ordered.size} hls=${ordered.count(FrembedUqloadMediaPolicy::isHlsUrl)} scriptsDépaquetés=$unpackedCount")
                for (candidate in ordered.take(6)) {
                    val media = Media(candidate, finalUrl, mediaHeaders)
                    val playable = try {
                        if (FrembedUqloadMediaPolicy.isHlsUrl(candidate)) {
                            hlsMedia(candidate, mediaHeaders, expectedMinutes)
                        } else {
                            media.takeIf { validMedia(it, expectedMinutes) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (playable != null) return@withTimeoutOrNull playable
                }
                Log.w(TAG, "Aucune source native validée host=${host(finalUrl)} candidats=${candidates.size}")
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Résolution native échouée host=${host(url)} erreur=${error.javaClass.simpleName}")
                null
            }
        }
}
