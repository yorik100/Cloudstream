package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaSourceSessionsTest {
    @Test fun oneSourcePerReaderButAllThreeReadersAreKept() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (s, created) = sessions.begin("dr-stone/s1/vf/e1", output::add) { }
        assertTrue(created)
        assertTrue(s.publish(1, "https://cdn.example/one.m3u8", "Lecteur 1"))
        assertFalse(s.publish(1, "https://cdn.example/one-backup.mp4", "extra reader 1"))
        assertTrue(s.publish(2, "https://cdn.example/two.mp4", "Lecteur 2"))
        assertTrue(s.publish(3, "https://cdn.example/three.m3u8", "Lecteur 3"))
        assertEquals(setOf(1, 2, 3), s.acceptedRanks())
        assertTrue(output.isEmpty())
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
        assertEquals(listOf("Lecteur 1", "Lecteur 2", "Lecteur 3"), output)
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

