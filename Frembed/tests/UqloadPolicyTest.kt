package com.frembed.cloudstream

import java.nio.ByteBuffer

private fun box(type: String, payload: ByteArray): ByteArray =
    ByteBuffer.allocate(8+payload.size).putInt(8+payload.size).put(type.toByteArray()).put(payload).array()
private fun movieHeader(duration: Int, timescale: Int = 1000): ByteArray =
    box("mvhd", ByteBuffer.allocate(100).putInt(0).putLong(0).putInt(timescale).putInt(duration).array())
private fun movieHeader64(duration: Long): ByteArray =
    box("mvhd", ByteBuffer.allocate(112).putInt(1 shl 24).putLong(0).putLong(0).putInt(1000).putLong(duration).array())
private val ftyp = box("ftyp", "isom0000".toByteArray())
private fun video(duration: Int, trailing: Boolean = false): ByteArray {
    val moov = box("moov", movieHeader(duration))
    val mdat = box("mdat", ByteArray(150_000))
    return if (trailing) ftyp + mdat + moov else ftyp + moov + mdat
}
private suspend fun duration(bytes: ByteArray, offsets: MutableList<Long> = mutableListOf()): Double? =
    FrembedUqloadMediaPolicy.durationSeconds { offset ->
        offsets += offset
        if (offset >= bytes.size || offset < 0) null
        else bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt()+FrembedUqloadMediaPolicy.chunkSize))
    }

suspend fun main() {
    val p = FrembedUqloadMediaPolicy
    val base = "https://player.example/embed.html"
    val cases = mutableListOf<String>()
    fun pass(name: String, ok: Boolean) { check(ok) { name }; cases += name; println("PASS $name") }
    pass("host routing", p.isUqload("https://uqload.example/embed.html") && p.isUqload(base,"Uqload (gratuit)") && !p.isUqload(base,"voe"))
    pass("literal source list", p.declaredUrls(base, "sources: ['https://cdn.example/ad.mp4','https://cdn.example/movie.mp4?a=1&b=2']") == listOf("https://cdn.example/ad.mp4","https://cdn.example/movie.mp4?a=1&b=2"))
    pass("source object and relative URL", p.declaredUrls(base, "sources:[{file:'/media/video?x=1',label:'HD'}]") == listOf("https://player.example/media/video?x=1"))
    pass("unrelated script ignored", p.declaredUrls(base,"var banner='https://ads.example/ad.mp4';").isEmpty())
    pass("unsafe scheme rejected", p.mediaUrl(base,"javascript:alert(1)") == null && p.mediaUrl(base,"https://user:pass@cdn.example/x.mp4") == null)
    pass("promo 30 seconds rejected for feature", duration(video(30_000)) == 30.0 && !p.plausibleDuration(30.0,105))
    pass("full movie accepted", duration(video(6_300_000)) == 6300.0 && p.plausibleDuration(6300.0,105))
    val offsets = mutableListOf<Long>()
    pass("moov after mdat via actual box offset", duration(video(30_000,true),offsets) == 30.0 && offsets.size == 2 && offsets[1] > 150_000)
    pass("64-bit duration", duration(ftyp+box("moov",movieHeader64(5_400_000))) == 5400.0)
    pass("HTML rejected", duration("<html>403 Forbidden</html>".toByteArray()) == null)
    pass("random mvhd in media data rejected", duration(ftyp+box("mdat",movieHeader(30_000))) == null)
    pass("zero timescale rejected", duration(ftyp+box("moov",movieHeader(30_000,0))) == null)
    pass("truncated metadata rejected", duration((ftyp+box("moov",movieHeader(30_000))).copyOf(32)) == null)
    pass("old bookmarks reject 30 seconds", !p.plausibleDuration(30.0,null))
    pass("short title metadata honored", p.plausibleDuration(30.0,1))
    pass("named API route identified", p.isUqload("https://frembed.rest/api/stream?server=UqLoad"))
    pass("actual direct embed skips Frembed redirect", p.directTarget("https://uqload.cx/embed-abc.html", "https://frembed.rest", true) == "https://uqload.cx/embed-abc.html")
    pass("Frembed API route still needs redirect", p.directTarget("https://frembed.rest/api/stream?server=UqLoad", "https://frembed.rest", true) == null)
    pass("non-Uqload route unchanged", p.directTarget("https://voe.sx/embed/abc", "https://frembed.rest", false) == null)
    pass("Uqload label variants and host metadata", p.isUqload("https://mirror.example/e", "free", "VF", "UQ-load HD"))
    pass("explicit external URL with Uqload metadata", p.directTarget("https://cdn.example/movie.mp4", "https://frembed.rest", true) == "https://cdn.example/movie.mp4")
    pass("unsafe direct URL rejected", p.directTarget("https://user:pass@uqload.cx/e", "https://frembed.rest", true) == null)
    pass("advertising path not a host match", !p.isUqloadUrl("https://example.org/poster/uqload.jpg"))
    println("${cases.size} tests passed")
}
