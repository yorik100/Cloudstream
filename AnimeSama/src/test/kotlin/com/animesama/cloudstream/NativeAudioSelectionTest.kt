package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class NativeAudioSelectionTest {
    private fun atom(type: String, data: ByteArray): ByteArray {
        val size = data.size + 8
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()) + type.toByteArray(Charsets.US_ASCII) + data
    }

    private fun sampleMp4(vararg handlers: String): ByteArray = atom("moov",
        handlers.fold(ByteArray(0)) { all, handler ->
            all + atom("trak", atom("mdia", atom("hdlr", ByteArray(8) +
                handler.toByteArray(Charsets.US_ASCII))))
        })

    @Test fun identifiesAudioAndSilentMp4FromTrackHandlers() {
        assertEquals(NativeAudioSelection.Audio.PRESENT,
            NativeAudioSelection.inspectIsoMedia(sampleMp4("vide", "soun")).audio)
        assertEquals(NativeAudioSelection.Audio.ABSENT,
            NativeAudioSelection.inspectIsoMedia(sampleMp4("vide")).audio)
        assertEquals(NativeAudioSelection.Audio.UNKNOWN,
            NativeAudioSelection.inspectIsoMedia(ByteArray(40)).audio)
    }

    @Test fun dashAndVideoOnlyManifestAreDistinguished() {
        assertEquals(NativeAudioSelection.Audio.PRESENT,
            NativeAudioSelection.inspectDash("<MPD><AdaptationSet mimeType=\"video/mp4\"/>" +
                "<AdaptationSet contentType=\"audio\"/></MPD>").audio)
        assertEquals(NativeAudioSelection.Audio.ABSENT,
            NativeAudioSelection.inspectDash("<MPD><AdaptationSet mimeType=\"video/mp4\"/></MPD>").audio)
    }
}
