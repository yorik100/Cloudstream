package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaSourceSessionsTest {
    @Test fun keepsThreeRealBackupUrlsFromOneReader() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val emitted = mutableListOf<String>()
        val (session, created) = sessions.begin("dr-stone/s1/vf/e1", emitted::add) { }
        assertTrue(created)
        assertTrue(session.publish(1, "https://cdn.example/primary.m3u8", "main"))
        assertTrue(session.publish(1, "https://cdn.example/backup1.mp4", "backup1"))
        assertTrue(session.publish(1, "https://cdn.example/backup2.mp4", "backup2"))
        assertFalse(session.publish(1, "https://cdn.example/backup1.mp4#x", "same-backup"))
        assertEquals(setOf(1), session.acceptedRanks())
        assertTrue(emitted.isEmpty()) // no early auto-play before all readers resolved
        session.finish()
        assertEquals(listOf("main", "backup1", "backup2"), emitted)
        val replay = mutableListOf<String>()
        val (_, reopened) = sessions.begin("dr-stone/s1/vf/e1", replay::add) { }
        assertFalse(reopened)
        assertEquals(emitted, replay)
    }

    @Test fun separatesReadersButNeverRepeatsTheSameMediaUrl() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (session, _) = sessions.begin("episode", output::add) { }
        assertTrue(session.publish(3, "https://cdn.example/three.mp4", "three"))
        assertTrue(session.publish(1, "https://cdn.example/one.mp4", "one"))
        assertTrue(session.publish(2, "https://cdn.example/two.mp4", "two"))
        assertFalse(session.publish(4, "https://cdn.example/two.mp4", "duplicate-cross-reader"))
        session.finish()
        assertEquals(listOf("one", "two", "three"), output)
    }

    @Test fun capsUnexpectedFloodOfVariantsPerReader() {
        val sessions = AnimeSamaSourceSessions<String, String, String>()
        val output = mutableListOf<String>()
        val (session, _) = sessions.begin("episode", output::add) { }
        for (i in 0 until 9) assertTrue(session.publish(1, "https://cdn.example/$i.mp4", "link-$i"))
        assertFalse(session.publish(1, "https://cdn.example/10.mp4", "too-many"))
        session.finish()
        assertEquals(9, output.size)
    }
}
