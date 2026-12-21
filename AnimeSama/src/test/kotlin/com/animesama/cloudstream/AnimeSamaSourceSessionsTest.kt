package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaSourceSessionsTest {
    @Test fun oneSourcePerReaderButAllThreeReadersAreKept() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (s, created) = sessions.begin("dr-stone/s1/vf/e1", output::add) { }
        assertTrue(created)
        s.expectReaders(setOf(1, 2, 3))
        assertTrue(s.publish(1, "https://cdn.example/one.m3u8", "Lecteur 1"))
        assertFalse(s.publish(1, "https://cdn.example/one-backup.mp4", "extra reader 1"))
        assertTrue(s.publish(2, "https://cdn.example/two.mp4", "Lecteur 2"))
        assertTrue(s.publish(3, "https://cdn.example/three.m3u8", "Lecteur 3"))
        assertEquals(setOf(1, 2, 3), s.acceptedRanks())
        assertEquals(listOf("Lecteur 1", "Lecteur 2", "Lecteur 3"), output)
        s.finish()
        assertEquals(listOf("Lecteur 1", "Lecteur 2", "Lecteur 3"), output)
        val replay = mutableListOf<String>()
        val (_, fresh) = sessions.begin("dr-stone/s1/vf/e1", replay::add) { }
        assertFalse(fresh)
        assertEquals(output, replay)
    }

    @Test fun sameMediaUrlDoesNotEraseOtherReaders() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (s, _) = sessions.begin("dr-stone/e1", output::add) { }
        s.expectReaders(setOf(1, 2, 3))
        val shared = "https://cdn.example/same.m3u8"
        assertTrue(s.publish(3, shared, "Lecteur 3"))
        assertTrue(s.publish(1, shared, "Lecteur 1"))
        assertTrue(s.publish(2, shared, "Lecteur 2"))
        assertFalse(s.publish(2, "https://cdn.example/other.mp4", "Lecteur 2 backup"))
        s.finish()
        assertEquals(listOf("Lecteur 3", "Lecteur 1", "Lecteur 2"), output)
    }

    @Test fun incompleteSessionCanBeRetried() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val (s, _) = sessions.begin("episode", {}) { }
        s.expectReaders(setOf(1, 2, 3))
        assertTrue(s.publish(3, "https://cdn.example/3", "Lecteur 3"))
        s.finish()
        val (_, created) = sessions.begin("episode", {}) { }
        assertTrue(created)
    }

    @Test fun lateReaderIsPublishedWithoutWaitingForOthers() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (s, _) = sessions.begin("episode", output::add) { }
        s.expectReaders(setOf(1, 2, 3))
        assertTrue(s.publish(3, "https://cdn.example/three", "Lecteur 3"))
        assertEquals(listOf("Lecteur 3"), output)
        assertTrue(s.publish(1, "https://cdn.example/one", "Lecteur 1"))
        assertEquals(listOf("Lecteur 3", "Lecteur 1"), output)
        s.finish()
        assertEquals(2, output.size) // finish must not replay duplicates
    }

    @Test fun inFlightReentryReplaysAvailableSourcesAndKeepsStreaming() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        val (s, _) = sessions.begin("episode", first::add) { }
        s.expectReaders(setOf(1, 2, 3))
        s.publish(1, "https://cdn.example/one", "Lecteur 1")
        val (_, created) = sessions.begin("episode", second::add) { }
        assertFalse(created)
        assertEquals(listOf("Lecteur 1"), second)
        s.publish(2, "https://cdn.example/two", "Lecteur 2")
        assertEquals(listOf("Lecteur 1", "Lecteur 2"), second)
        assertEquals(listOf("Lecteur 1"), first)
        s.finish()
        assertEquals(2, second.size)
    }

    @Test fun subtitleIsSentImmediatelyAndNotDuplicatedAtFinish() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val tracks = mutableListOf<String>()
        val (s, _) = sessions.begin("episode", {}) { tracks.add(it) }
        s.subtitle("fr", "https://cdn.example/fr.vtt", "French")
        s.subtitle("fr", "https://cdn.example/fr.vtt", "Duplicate")
        assertEquals(listOf("French"), tracks)
        s.finish()
        assertEquals(listOf("French"), tracks)
    }

    @Test fun failureOfReader1DoesNotBlockReader2And3() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (s, _) = sessions.begin("episode", output::add) { }
        assertTrue(s.publish(2, "https://cdn.example/2", "Lecteur 2"))
        assertTrue(s.publish(3, "https://cdn.example/3", "Lecteur 3"))
        s.finish()
        assertEquals(listOf("Lecteur 2", "Lecteur 3"), output)
    }
}

