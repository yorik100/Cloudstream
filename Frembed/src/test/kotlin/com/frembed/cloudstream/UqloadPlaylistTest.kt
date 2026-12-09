package com.frembed.cloudstream

import org.junit.Assert.*
import org.junit.Test

class UqloadPlaylistTest {
    private fun segments(vararg records: String) = listOf("#EXTM3U") + records + "#EXT-X-ENDLIST"
    private fun duration(lines: List<String>) = FrembedUqloadMediaPolicy.playlistDuration(lines)

    @Test fun sumsOnlyPairedSegments() {
        val lines = segments("#EXTINF:30.5,", "#EXT-X-DISCONTINUITY", "one.ts", "#EXTINF:45.0,", "two.ts")
        assertEquals(75.5, duration(lines)!!, 0.001)
        assertTrue(FrembedUqloadMediaPolicy.plausibleDuration(duration(lines)!!, null))
    }

    @Test fun rejectsShortClip() {
        val clip = segments("#EXTINF:30,", "promo.ts")
        assertFalse(FrembedUqloadMediaPolicy.plausibleDuration(duration(clip)!!, null))
    }

    @Test fun ignoresIncompleteOrMalformedPlaylists() {
        val valid = segments("#EXTINF:90,", "film.ts")
        assertNull(duration(valid.dropLast(1)))
        assertNull(duration(segments("#EXTINF:90,")))
        assertNull(duration(segments("#EXTINF:NaN,", "film.ts")))
        assertNull(duration(segments("#EXTINF:90,", "#EXTINF:90,", "film.ts")))
        assertNull(duration(segments("#EXT-X-STREAM-INF:BANDWIDTH=400000", "film.m3u8")))
    }
}
