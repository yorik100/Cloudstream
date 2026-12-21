package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaNativeVoeRoutingTest {
    @Test fun existingVoeAliasIsRecognised() {
        assertTrue(AnimeSamaNativeVoeRouting.isKnownAlias("teresapoliticallearn.com"))
        assertTrue(AnimeSamaNativeVoeRouting.isKnownAlias("embed.teresapoliticallearn.com"))
        assertFalse(AnimeSamaNativeVoeRouting.isKnownAlias("teresapoliticallearn.com.evil.example"))
    }

    @Test fun nativeUqloadAndAnsembedAreLeftUntouched() {
        assertTrue(AnimeSamaNativeVoeRouting.isKnownNonVoe("ansembed.net"))
        assertTrue(AnimeSamaNativeVoeRouting.isKnownNonVoe("uqload.vc"))
        assertTrue(AnimeSamaNativeVoeRouting.isKnownNonVoe("strm9.uqload.vc"))
        assertFalse(AnimeSamaNativeVoeRouting.isKnownNonVoe("new-voe-alias.test"))
    }

    @Test fun futureVoeHostCanBeDetectedByPageIdentity() {
        assertTrue(AnimeSamaNativeVoeRouting.isVoePage("<html><title>VOE | Content Delivery Network (CDN) & Video Cloud</title></html>"))
        assertTrue(AnimeSamaNativeVoeRouting.isVoePage("<head><meta property='og:site_name' content='VOE'></head>"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoePage("<title>Uqload | My Video</title>"))
        assertFalse(AnimeSamaNativeVoeRouting.isVoePage("<title>Le film parle de voeux</title>"))
    }
}
