package com.frembed.cloudstream

import java.net.URI

/** Pure parsing and bounded ISO-BMFF inspection; no JavaScript execution. */
internal object FrembedUqloadMediaPolicy {
    private val sourceArray = Regex("""(?i)\b["']?sources["']?\s*[:=]\s*\[([^\]]{1,32768})\]""")
    private val quoted = Regex("""["']([^"'\r\n]+)["']""")
    private val sourceField = Regex("""(?i)\b["']?(?:file|src)["']?\s*:\s*["']([^"'\r\n]+)["']""")
    // A player can declare a single HLS file rather than a sources array.
    private val hlsField = Regex("""(?i)(?:^|[\s{,(;])(?:["']?(?:file|src|source)["']?)\s*[:=]\s*["']([^"'\r\n]+)["']""")
    const val chunkSize = 64 * 1024

    fun isUqloadName(name: String): Boolean =
        name.lowercase().filter(Char::isLetterOrDigit).contains("uqload")

    fun isUqloadHost(url: String): Boolean =
        runCatching { URI(url).host?.let(::isUqloadName) == true }.getOrDefault(false)

    fun isUqloadUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (isUqloadHost(url)) return true
        return uri.query.orEmpty().split('&').any { part ->
            part.substringBefore('=').lowercase() in listOf("host", "server") &&
                isUqloadName(part.substringAfter('=', ""))
        }
    }

    fun isUqload(url: String, vararg names: String?): Boolean =
        isUqloadUrl(url) || names.filterNotNull().any(::isUqloadName)

    /** A direct Uqload embed/MP4 does not need a Frembed /api/stream 302.
     * A same-site API URL with server=Uqload still needs normal resolution. */
    fun directTarget(url: String, site: String, identified: Boolean): String? {
        val candidate = runCatching { URI(url) }.getOrNull() ?: return null
        val siteHost = runCatching { URI(site).host }.getOrNull() ?: return null
        if (candidate.scheme !in setOf("http", "https") || candidate.userInfo != null ||
            candidate.host.isNullOrBlank() || candidate.host.equals(siteHost, true)) return null
        return url.takeIf { identified || isUqloadHost(url) }
    }

    fun mediaUrl(base: String, raw: String): String? = runCatching {
        val clean = raw.replace("\\/", "/")
            .replace("\\u0026", "&", true).replace("&amp;", "&").trim()
        val uri = URI(base).resolve(clean)
        uri.toString().takeIf {
            uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && clean.isNotBlank()
        }
    }.getOrNull()

    fun isExplicitMp4(url: String): Boolean = runCatching {
        URI(url).path.orEmpty().endsWith(".mp4", true)
    }.getOrDefault(false)

    fun isHlsUrl(url: String): Boolean = runCatching {
        URI(url).path.orEmpty().endsWith(".m3u8", true)
    }.getOrDefault(false)

    /** Check segment durations on a complete media playlist. A master playlist
     * has no duration of its own and must be checked through its first variant. */
    fun playlistDuration(lines: List<String>): Double? {
        if (lines.firstOrNull() != "#EXTM3U" || "#EXT-X-ENDLIST" !in lines) return null
        var total = 0.0
        var segment: Double? = null
        for (line in lines) {
            when {
                line.startsWith("#EXTINF:") -> {
                    if (segment != null) return null
                    segment = line.substringAfter(':').substringBefore(',').toDoubleOrNull()
                        ?.takeIf { it.isFinite() && it >= 0 } ?: return null
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    total += segment ?: return null
                    segment = null
                }
            }
        }
        return total.takeIf { segment == null && it.isFinite() }
    }

    fun hasFtyp(bytes: ByteArray): Boolean = bytes.size >= 8 &&
        String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"

    // Only literal sources in the player configuration, not arbitrary URLs in ads/scripts.
    fun declaredUrls(base: String, script: String): List<String> {
        val arrays = sourceArray.findAll(script).flatMap { match ->
            val content = match.groupValues[1].trim()
            if (content.startsWith("{")) sourceField.findAll(content).map { it.groupValues[1] }
            else quoted.findAll(content).map { it.groupValues[1] }
        }.mapNotNull { mediaUrl(base, it) }
        val hls = hlsField.findAll(script).mapNotNull { mediaUrl(base, it.groupValues[1]) }
            .filter(::isHlsUrl)
        return (hls + arrays).distinct().take(12).toList()
    }

    fun plausibleDuration(seconds: Double, expectedMinutes: Int?): Boolean {
        if (!seconds.isFinite() || seconds <= 0) return false
        // For old bookmarks without runtime, exclude the observed ~30s clip.
        // Metadata for genuinely short titles is honored instead of a fixed cutoff.
        val minimum = expectedMinutes?.takeIf { it > 0 }?.let { minOf(45.0, it * 30.0) } ?: 45.0
        return seconds >= minimum
    }

    private fun u32(b: ByteArray, p: Int): Long? {
        if (p < 0 || p > b.size - 4) return null
        return (0..3).fold(0L) { acc, i -> (acc shl 8) or (b[p+i].toLong() and 255) }
    }
    private fun u64(b: ByteArray, p: Int): Long? {
        val hi = u32(b, p) ?: return null
        val lo = u32(b, p+4) ?: return null
        if (hi > Int.MAX_VALUE.toLong()) return null
        return (hi shl 32) or lo
    }
    private data class Box(val type: String, val size: Long, val header: Int)
    private fun box(b: ByteArray, p: Int): Box? {
        val size32 = u32(b, p) ?: return null
        if (p > b.size - 8) return null
        val type = String(b, p+4, 4, Charsets.US_ASCII)
        val header = if (size32 == 1L) 16 else 8
        val size = if (size32 == 1L) u64(b, p+8) ?: return null else size32
        if (size < header) return null
        return Box(type, size, header)
    }

    /** Read a few bounded ranges at real box offsets, including a moov after mdat.
     * Never scan random media bytes for a fake mvhd or download the whole video. */
    suspend fun durationSeconds(read: suspend (Long) -> ByteArray?): Double? {
        var offset = 0L
        var start = 0L
        var buffer = ByteArray(0)
        var reads = 0
        var seenFtyp = false
        var moovEnd: Long? = null
        repeat(64) {
            if (offset > Long.MAX_VALUE - chunkSize) return null
            if (offset < start || offset - start > buffer.size - 40L) {
                if (++reads > 5) return null
                start = offset
                buffer = read(offset) ?: return null
            }
            val p = (offset - start).toInt()
            val current = box(buffer, p) ?: return null
            if (!seenFtyp && current.type !in setOf("ftyp", "free", "skip", "wide")) return null
            if (current.size > Long.MAX_VALUE - offset) return null
            val end = offset + current.size
            val limit = moovEnd
            if (limit != null && end > limit) return null
            when {
                limit == null && current.type == "ftyp" -> seenFtyp = true
                limit == null && current.type == "moov" -> {
                    if (!seenFtyp) return null
                    moovEnd = end
                    offset += current.header
                    return@repeat
                }
                limit != null && current.type == "mvhd" -> {
                    val payload = p + current.header
                    if (payload >= buffer.size) return null
                    val version = buffer[payload].toInt() and 255
                    val scale: Long
                    val duration: Long
                    when (version) {
                        0 -> {
                            if (current.size < current.header + 20L) return null
                            scale = u32(buffer, payload+12) ?: return null
                            duration = u32(buffer, payload+16) ?: return null
                            if (duration == 0xffffffffL) return null
                        }
                        1 -> {
                            if (current.size < current.header + 32L) return null
                            scale = u32(buffer, payload+20) ?: return null
                            duration = u64(buffer, payload+24) ?: return null
                        }
                        else -> return null
                    }
                    return if (scale > 0 && duration > 0) duration.toDouble() / scale else null
                }
            }
            offset = end
            if (limit != null && offset >= limit) return null
        }
        return null
    }
}
