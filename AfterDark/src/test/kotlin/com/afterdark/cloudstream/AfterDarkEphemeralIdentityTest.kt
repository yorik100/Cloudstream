package com.afterdark.cloudstream

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertEquals
import org.junit.Test

class AfterDarkEphemeralIdentityTest {
    @Test fun newPairGeneratedOnEveryPluginLoad() {
        val first = AfterDarkEphemeralIdentity.beginNewLaunch()
        val second = AfterDarkEphemeralIdentity.beginNewLaunch()
        assertNotSame(first.keyPair.private, second.keyPair.private)
        assertNotEquals(first.fingerprint, second.fingerprint)
        assertEquals(second.fingerprint, AfterDarkEphemeralIdentity.fingerprint())
    }
}
