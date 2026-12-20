package com.animesama.cloudstream

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.URI

/**
 * Media-content based source selection. It never uses host, extractor name, or resolution.
 * One embed may expose an adaptive playlist and a silent rendition of the same video.
 * Reject a candidate ONLY with affirmative evidence of a video track but no audio track.
 * A failed probe is UNKNOWN, not ABSENT (CDNs can block HEAD/range requests).
 */
internal object NativeAudioSelection {
    enum class Audio { PRESENT, ABSENT, UNKNOWN }
    data class MediaInfo(val audio: Audio, val master: Boolean = false)

    /** Ordered candidates for one published reader. Do not mix reader ranks. */
    suspend fun ranked(links: List<ExtractorLink>): List<ExtractorLink> {
        val unique = links.distinctBy { Triple(it.url.substringBefore('#'), it.type, it.referer) }
        if (unique.isEmpty()) return emptyList()
        val evaluated = unique.map { link ->
            val info = try {
                withTimeoutOrNull(3_500L) { inspect(link) } ?: MediaInfo(Audio.UNKNOWN)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                MediaInfo(Audio.UNKNOWN)
            }
            ASDebug.log("AUDIO host=${ASDebug.host(link.url)} type=${link.type} status=${info.audio} master=${info.master}")
            link to info
        }
        // Never publish a demonstrably silent video even if it is the only candidate.
        val viable = evaluated.filter { (_, media) -> media.audio != Audio.ABSENT }
        ASDebug.log("AUDIO FILTER total=${evaluated.size} viable=${viable.size}")
        if (viable.isEmpty()) return emptyList()
        // Confirmed audio > not-inspectable; adaptive master preferred when audio is equally likely.
        return viable.sortedWith(
            compareByDescending<Pair<ExtractorLink, MediaInfo>> { it.second.audio == Audio.PRESENT }
                .thenByDescending { it.second.master }
                .thenByDescending { it.first.audioTracks.isNotEmpty() }
                .thenByDescending { it.first.type == ExtractorLinkType.M3U8 },
        ).map { it.first }
    }

    /** One winning candidate per reader, retaining fallback when callback rejects it. */
    suspend fun best(links: List<ExtractorLink>): ExtractorLink? = ranked(links).firstOrNull()

    private suspend fun inspect(link: ExtractorLink): MediaInfo {
        if (link.audioTracks.isNotEmpty()) return MediaInfo(Audio.PRESENT)
        val url = runCatching { URI(link.url) }.getOrNull() ?: return MediaInfo(Audio.UNKNOWN)
        if (url.scheme !in setOf("http", "https") || url.host.isNullOrEmpty()) return MediaInfo(Audio.UNKNOWN)
        val payload = retrieve(link.url, link, 256 * 1024) ?: return MediaInfo(Audio.UNKNOWN)
        val text = payload.toString(Charsets.UTF_8)
        if (link.type == ExtractorLinkType.M3U8 || text.startsWith("#EXTM3U")) {
            return inspectHls(text, link)
        }
        if (link.type == ExtractorLinkType.DASH || text.contains("<MPD")) {
            return inspectDash(text)
        }
        if (link.type == ExtractorLinkType.VIDEO) {
            return inspectIsoMedia(payload)
        }
        return MediaInfo(Audio.UNKNOWN)
    }

    private suspend fun retrieve(url: String, link: ExtractorLink, max: Int): ByteArray? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        val response = app.get(
            url,
            headers = link.headers + mapOf("Range" to "bytes=0-${max - 1}"),
            referer = link.referer.takeIf { it.isNotBlank() },
            timeout = 3L,
            cacheTime = 0,
        )
        return response.okhttpResponse.use { http ->
            if (http.code !in 200..299) return@use null
            val source = http.body?.byteStream() ?: return@use null
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (output.size() < max) {
                val n = source.read(buffer, 0, minOf(buffer.size, max - output.size()))
                if (n <= 0) break
                output.write(buffer, 0, n)
            }
            output.toByteArray()
        }
    }

    internal suspend fun inspectHls(text: String, link: ExtractorLink): MediaInfo {
        if (!text.startsWith("#EXTM3U")) return MediaInfo(Audio.UNKNOWN)
        val master = text.contains("#EXT-X-STREAM-INF:")
        if (master) {
            // In a master manifest audio may be included in the rendition or referenced separately.
            if (Regex("(?im)^#EXT-X-MEDIA:.*\\bTYPE=AUDIO\\b").containsMatchIn(text))
                return MediaInfo(Audio.PRESENT, master = true)
            val variants = text.lines().filter { it.startsWith("#EXT-X-STREAM-INF:") }
            if (variants.any { it.contains("AUDIO=", ignoreCase = true) })
                return MediaInfo(Audio.PRESENT, master = true)
            val codecs = variants.mapNotNull {
                Regex("""(?i)CODECS\s*=\s*["']([^"']+)["']""").find(it)?.groupValues?.get(1)
            }
            if (codecs.any(::containsAudioCodec)) return MediaInfo(Audio.PRESENT, master = true)
            // No audio codec declared does NOT prove silence: broken manifests exist.
            return MediaInfo(Audio.UNKNOWN, master = true)
        }
        // A media playlist may be MPEG-TS with multiplexed audio, or fragmented MP4.
        // Inspect the initialization segment or one clear TS segment, when available.
        val init = Regex("""(?im)^#EXT-X-MAP:.*?URI\s*=\s*["']([^"']+)["']""")
            .find(text)?.groupValues?.getOrNull(1)
        val encrypted = Regex("(?im)^#EXT-X-KEY:METHOD=(?!NONE)").containsMatchIn(text)
        if (init != null) {
            val target = runCatching { URI(link.url).resolve(init).toString() }.getOrNull()
            if (target != null) {
                val data = retrieve(target, link, 256 * 1024)
                if (data != null) return inspectIsoMedia(data)
            }
        } else if (!encrypted) {
            val segment = text.lineSequence().map(String::trim).firstOrNull {
                it.isNotBlank() && !it.startsWith('#')
            }
            val target = segment?.let { runCatching { URI(link.url).resolve(it).toString() }.getOrNull() }
            if (target != null) {
                val data = retrieve(target, link, 256 * 1024)
                if (data != null) return inspectTransportStream(data)
            }
        }
        return MediaInfo(Audio.UNKNOWN)
    }

    private fun containsAudioCodec(codecs: String): Boolean = codecs.split(',').any { raw ->
        val codec = raw.trim().lowercase()
        listOf("mp4a", "ac-3", "ec-3", "ec+3", "opus", "flac", "alac", "vorbis", "dts", "mha1").any {
            codec.startsWith(it)
        }
    }

    internal fun inspectDash(text: String): MediaInfo {
        if (!text.contains("<MPD")) return MediaInfo(Audio.UNKNOWN)
        val audio = Regex("""(?is)<AdaptationSet\b[^>]*(?:mimeType\s*=\s*["']audio/|contentType\s*=\s*["']audio["'])""")
            .containsMatchIn(text)
        val video = Regex("""(?is)<AdaptationSet\b[^>]*(?:mimeType\s*=\s*["']video/|contentType\s*=\s*["']video["'])""")
            .containsMatchIn(text)
        return MediaInfo(when {
            audio -> Audio.PRESENT
            video -> Audio.ABSENT
            else -> Audio.UNKNOWN
        })
    }

    /** Parse actual ISO BMFF track handlers, not arbitrary occurrence of the word 'soun'. */
    internal fun inspectIsoMedia(data: ByteArray): MediaInfo {
        var foundVideo = false
        var foundAudio = false
        var completeMovie = false
        fun uint32(pos: Int): Long = ((data[pos].toLong() and 255L) shl 24) or
            ((data[pos + 1].toLong() and 255L) shl 16) or
            ((data[pos + 2].toLong() and 255L) shl 8) or
            (data[pos + 3].toLong() and 255L)
        fun code(pos: Int) = String(data, pos, 4, Charsets.US_ASCII)
        fun walk(start: Int, end: Int, depth: Int) {
            if (depth > 5) return
            var pos = start
            while (pos + 8 <= end && pos + 8 <= data.size) {
                val baseSize = uint32(pos)
                val size = if (baseSize == 0L) (end - pos).toLong() else baseSize
                if (size < 8 || size > (end - pos) || size > Int.MAX_VALUE) break
                val next = pos + size.toInt()
                if (next > data.size) break
                when (code(pos + 4)) {
                    "moov" -> { completeMovie = true; walk(pos + 8, next, depth + 1) }
                    "trak", "mdia" -> walk(pos + 8, next, depth + 1)
                    "hdlr" -> if (size >= 20) {
                        when (code(pos + 16)) {
                            "soun" -> foundAudio = true
                            "vide" -> foundVideo = true
                        }
                    }
                }
                pos = next
            }
        }
        walk(0, data.size, 0)
        return MediaInfo(when {
            foundAudio -> Audio.PRESENT
            foundVideo && completeMovie -> Audio.ABSENT
            else -> Audio.UNKNOWN
        })
    }

    /** Read actual MPEG-TS PMT stream types; an encrypted / malformed segment stays UNKNOWN. */
    internal fun inspectTransportStream(data: ByteArray): MediaInfo {
        if (data.size < 188 * 3 || data[0] != 0x47.toByte()) return MediaInfo(Audio.UNKNOWN)
        var programPid: Int? = null
        var video = false
        var audio = false
        var ambiguous = false
        for (off in 0 until data.size - 188 step 188) {
            if (data[off] != 0x47.toByte()) return MediaInfo(Audio.UNKNOWN)
            val pid = ((data[off + 1].toInt() and 0x1f) shl 8) or (data[off + 2].toInt() and 255)
            val start = data[off + 1].toInt() and 0x40 != 0
            val control = (data[off + 3].toInt() shr 4) and 3
            if (control == 0 || control == 2) continue
            var cur = off + 4
            if (control == 3) cur += 1 + (data[cur].toInt() and 255)
            if (cur >= off + 188 || !start) continue
            cur += 1 + (data[cur].toInt() and 255) // pointer_field
            if (cur + 12 >= off + 188) continue
            val table = data[cur].toInt() and 255
            val length = ((data[cur + 1].toInt() and 0x0f) shl 8) or (data[cur + 2].toInt() and 255)
            if (cur + 3 + length > off + 188) continue // section spanning packets: unknown
            if (pid == 0 && table == 0) {
                val bodyEnd = cur + 3 + length - 4 // CRC
                var idx = cur + 8
                while (idx + 4 <= bodyEnd) {
                    val number = ((data[idx].toInt() and 255) shl 8) or (data[idx + 1].toInt() and 255)
                    if (number != 0) {
                        programPid = ((data[idx + 2].toInt() and 0x1f) shl 8) or (data[idx + 3].toInt() and 255)
                        break
                    }
                    idx += 4
                }
            } else if (pid == programPid && table == 2) {
                val bodyEnd = cur + 3 + length - 4
                val infoLength = ((data[cur + 10].toInt() and 0x0f) shl 8) or (data[cur + 11].toInt() and 255)
                var idx = cur + 12 + infoLength
                while (idx + 5 <= bodyEnd) {
                    val type = data[idx].toInt() and 255
                    val descriptorLength = ((data[idx + 3].toInt() and 0x0f) shl 8) or (data[idx + 4].toInt() and 255)
                    when (type) {
                        0x03, 0x04, 0x0f, 0x11, 0x81, 0x87 -> audio = true
                        0x01, 0x02, 0x1b, 0x24, 0x10 -> video = true
                        0x06 -> ambiguous = true // private-data streams can carry AC3
                    }
                    idx += 5 + descriptorLength
                }
                return MediaInfo(when {
                    audio -> Audio.PRESENT
                    video && !ambiguous -> Audio.ABSENT
                    else -> Audio.UNKNOWN
                })
            }
        }
        return MediaInfo(Audio.UNKNOWN)
    }
}
