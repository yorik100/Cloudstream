package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaNativeVoeRoutingTest {
    @Test fun changingHostNamesDoNotMatterForVoeEmbedCandidates() {
        val videoId = "09xdp4huzyef"
        assertTrue(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://allisonargueworker.com/e/$videoId"))
        assertTrue(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://random-new-host.example/e/$videoId"))
        assertTrue(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://another.unrelated.example/e/$videoId?source=episode"))
        assertTrue(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://any-host.example/e/$videoId/"))
    }

    @Test fun onlyPlayerPathsAreCandidatesNotArbitraryUrls() {
        assertFalse(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://any-host.example/"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://any-host.example/e/"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://any-host.example/embed/09xdp4huzyef"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://any-host.example/e/09xdp4huzyef/other"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("http://any-host.example/e/09xdp4huzyef"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoeEmbedCandidate("https://name:password@any-host.example/e/09xdp4huzyef"))
    }

    @Test fun pageMetadataRecognisesVoeWithoutDependingOnUrlPath() {
        assertTrue(AnimeSamaNativeVoeRouting.isVoePage("<html><title>VOE | Content Delivery Network (CDN) & Video Cloud</title></html>"))
        assertTrue(AnimeSamaNativeVoeRouting.isVoePage("<head><meta property='og:site_name' content='VOE'></head>"))
        assertTrue(AnimeSamaNativeVoeRouting.isVoePage("<head><meta content='VOE' name='application-name'></head>"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoePage("<title>Uqload | My Video</title>"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoePage("<title>Le film parle de voeux</title>"))
    }
}
