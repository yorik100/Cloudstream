package com.afterdark.cloudstream

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AfterDarkTvAdGateTest {
    @Test fun acceptsOnlySafeAdvertiserLinks() {
        val ads = AfterDarkTvAdGate.parseAds(JSONArray("""[
            {"id":"a","scanUrl":"https://sponsor.example/watch?code=123","scanned":false},
            {"id":"b","scanUrl":"http://127.0.0.1/secret","scanned":false},
            {"id":"c","scanUrl":"https://127.0.0.1/admin","scanned":false},
            {"id":"d","scanUrl":"https://example.net/already","scanned":true}
        ]"""))
        assertEquals(4, ads.size)
        assertEquals("https://sponsor.example/watch?code=123", ads[0].scanUrl)
        assertNull(ads[1].scanUrl)
        assertNull(ads[2].scanUrl)
        val message = AfterDarkTvAdGate.instructions(ads, 180)
        assertTrue(message.contains("https://sponsor.example/watch?code=123"))
        assertFalse(message.contains("https://example.net/already"))
        assertFalse(message.contains("127.0.0.1"))
    }

    @Test fun noAdViewsAreAutomaticallyMarkedScanned() {
        val ads = AfterDarkTvAdGate.parseAds(JSONArray("""[
            {"id":"s1","scanUrl":"https://sponsor.example/one","scanned":false},
            {"id":"s2","scanUrl":"https://sponsor.example/two","scanned":true}
        ]"""))
        assertEquals(1, ads.count { it.scanned })
        assertEquals(1, ads.count { !it.scanned })
    }
}
