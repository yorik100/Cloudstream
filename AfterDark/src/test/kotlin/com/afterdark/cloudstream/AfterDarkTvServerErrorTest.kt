package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkTvServerErrorTest {
    @Test fun upgradeRequiredPreservesOnlyAllowlistedDiagnostics() {
        val diagnostic = AfterDarkTvServerError.summarize(
            426, """{"error":"upgrade_required", "token":"very-private-value"}""",
            "h2c", "16",
        )
        assertTrue(diagnostic.contains("HTTP 426"))
        assertTrue(diagnostic.contains("code=upgrade_required"))
        assertTrue(diagnostic.contains("Upgrade=h2c"))
        assertTrue(diagnostic.contains("versionMin=16"))
        assertFalse(diagnostic.contains("very-private-value"))
    }

    @Test fun unauthorizedDoesNotExposeErrorResponseBody() {
        val diagnostic = AfterDarkTvServerError.summarize(
            401, """{"error":"unauthorized", "message":"token 12345"}""",
        )
        assertTrue(diagnostic.contains("HTTP 401"))
        assertTrue(diagnostic.contains("code=unauthorized"))
        assertFalse(diagnostic.contains("token 12345"))
    }

    @Test fun cloudflareHtmlIsNotReturnedVerbatim() {
        val diagnostic = AfterDarkTvServerError.summarize(403, "<html>private cf-ray content</html>")
        assertTrue(diagnostic.contains("HTTP 403"))
        assertFalse(diagnostic.contains("<html>"))
    }
}
