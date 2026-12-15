package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkHlsCheckpointsTest {
    private fun playlist(padding: Int, segments: Int = 120): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        repeat(segments) { i ->
            appendLine("#EXTINF:6.0,")
            appendLine("segment-$i.ts?fixture=${"x".repeat(padding)}")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    @Test fun longPlaylistsRetainBothCheckpoints() {
        for (padding in listOf(1, 100, 400)) {
            val points = AfterDarkHlsCheckpoints.select(playlist(padding))
            assertEquals(listOf(120, 600), points.map { it.seconds })
            assertTrue(points[0].segment.startsWith("segment-20.ts?"))
            assertTrue(points[1].segment.startsWith("segment-100.ts?"))
        }
    }

    @Test fun shortVodDoesNotInventLaterSegments() {
        assertEquals(listOf(120), AfterDarkHlsCheckpoints.select(playlist(1, 40)).map { it.seconds })
    }
}
