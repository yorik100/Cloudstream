package com.afterdark.cloudstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AfterDarkTvAttestationTest {
    @Test fun canonicalGuestRequestMatchesObservedFieldOrder() {
        val canonical = AfterDarkTvAttestation.canonical(
            "get", "/play?type=tv&tmdb=42&season=1&episode=2",
            "1700000000000", "exampleNonce", ByteArray(0),
        )
        assertEquals(
            listOf(
                "GOSTRM-DEVICE-V1", "GET", "/play?type=tv&tmdb=42&season=1&episode=2",
                "1700000000000", "exampleNonce",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ).joinToString("\n"),
            canonical,
        )
    }

    @Test fun refuseFragmentsInSignedPaths() {
        assertThrows(IllegalArgumentException::class.java) {
            AfterDarkTvAttestation.canonical("GET", "/play#wrong", "1", "nonce", ByteArray(0))
        }
    }
}
