package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkReliabilityTest {
    @Test fun onlyMetadataIsCached() {
        assertTrue(AfterDarkRequestPolicy.canCache("/api/watch-title?type=tv"))
        assertTrue(AfterDarkRequestPolicy.canCache("/api/explore/films"))
        assertFalse(AfterDarkRequestPolicy.canCache("/api/streams?episode=1"))
        assertFalse(AfterDarkRequestPolicy.canCache("/api/subtitles?episode=1"))
        assertTrue(AfterDarkRequestPolicy.LOAD_LINKS_TIMEOUT_MS > AfterDarkRequestPolicy.PLAYBACK_BUDGET_MS)
    }

    @Test fun longPlaylistsRetainBothSeekPositions() {
        for (length in listOf(20, 120, 450)) {
            val manifest = buildString {
                appendLine("#EXTM3U")
                repeat(120) { i ->
                    appendLine("#EXTINF:6.0,")
                    appendLine("segment-$i.ts?token=" + "x".repeat(length))
                }
                appendLine("#EXT-X-ENDLIST")
            }
            val checkpoints = AfterDarkHlsCheckpoints.select(manifest)
            assertEquals(listOf(120, 600), checkpoints.map { it.seconds })
            assertTrue(checkpoints[0].segment.startsWith("segment-20.ts?"))
            assertTrue(checkpoints[1].segment.startsWith("segment-100.ts?"))
            assertTrue(AfterDarkHlsCheckpoints.covers(manifest, 600))
        }
    }

    @Test fun aliasesAndDuplicateSubtitlesArePreserved() {
        val origin = "https://example.test"
        val aliases = listOf("m3u8", "video", "direct", "iframe", "player")
        val body = aliases.joinToString("\n") { type ->
            """{"source":"test","streams":[{"url":"/$type","type":"$type"}]}"""
        } + "\n" + listOf("fr", "en", "fr").joinToString("\n") { language ->
            """{"source":"test","streams":[{"url":"/same.mp4","type":"mp4","subtitles":[{"url":"/$language.vtt","lang":"$language"}]}]}"""
        }
        val parsed = GostrmProtocol.parseStreams(body.lineSequence(), origin)
        assertEquals(6, parsed.size)
        assertEquals(setOf("fr", "en"), parsed.last().subtitles.map { it.language }.toSet())
    }
}
