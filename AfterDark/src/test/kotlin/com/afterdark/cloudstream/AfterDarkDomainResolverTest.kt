package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkDomainResolverTest {
    private fun extract(html: String) = AfterDarkDomainResolver.extractCurrentOrigins(html)
    private fun button(url: String, label: String = "Voir le site") =
        """<button type="button" class="src visit" data-url="$url" data-smartlink="https://ads.example/4/ad">$label</button>"""

    @Test fun recognizesGostrmAndRejectsPlaceholders() {
        assertTrue(AfterDarkDomainResolver.looksLikeAfterDarkApplication("""<title>Gostrm — Séries et films en streaming</title><script type="module" src="/assets/index-123.js"></script>"""))
        assertFalse(AfterDarkDomainResolver.looksLikeAfterDarkApplication("<title>Gostrm</title>À vendre"))
        assertFalse(AfterDarkDomainResolver.looksLikeAfterDarkApplication("""<title>Just a moment</title><script src="/assets/index-123.js"></script>"""))
    }

    @Test fun suppliedDirectoryButtonReturnsGostrm() {
        val html = """<dd data-astro-cid-q2xmhkaj=""><button type="button" class="src visit" data-url="https://gostrm.mom" data-smartlink="https://araplhn.org/4/c3c8e37e8f311cb2f4ce548d7ca0bb08" data-astro-cid-q2xmhkaj=""><svg width="16" height="16" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.1" aria-hidden="true" data-astro-cid-q2xmhkaj=""><rect x="1.5" y="1.5" width="13" height="13" rx="2" data-astro-cid-q2xmhkaj=""></rect><path d="M1.5 6h13M1.5 10h13M6 1.5v13M10 1.5v13" data-astro-cid-q2xmhkaj=""></path></svg>Voir le site</button></dd>"""
        assertEquals(listOf("https://gostrm.mom"), extract(html))
    }

    @Test fun futureDomainIsNotHardcoded() {
        assertEquals(listOf("https://new.example"), extract(button("https://new.example/watch/tv-615")))
    }

    @Test fun ignoresOtherLinksAndLabels() {
        assertEquals(listOf("https://gostrm.mom"), extract("""<a href="https://t.me/example">Voir le site</a>${button("https://ad.example", "Pub 1")}${button("https://gostrm.mom")}"""))
        assertTrue(extract("""<a class="btn primary" href="https://gostrm.mom">Ouvrir le site</a>""").isEmpty())
    }

    @Test fun neverUsesSmartlinkOrOtherAttributes() {
        assertTrue(extract("""<button class="src visit" data-smartlink="https://ads.example" href="https://ads.example" title=' data-url="https://ads.example"'>Voir le site</button>""").isEmpty())
        assertTrue(extract("""<button class="src visit" other-data-url="https://ads.example">Voir le site</button>""").isEmpty())
    }

    @Test fun malformedOrSelfTargetsForceFallback() {
        for (url in listOf("", "http://gostrm.mom", "javascript:void(0)", "https://topsitestreaming.club/sites/afterdark/", "https://user@gostrm.mom", "https://gostrm.mom:8443")) {
            assertTrue(extract(button(url)).isEmpty())
        }
        assertTrue(extract("""<button class="src visit" data-url="https://a.example" data-url="https://b.example">Voir le site</button>""").isEmpty())
    }

    @Test fun ignoresInactiveMarkup() {
        val hidden = button("https://ads.example")
        assertEquals(listOf("https://gostrm.mom"), extract("<!--$hidden--><script>var x='$hidden';</script><template>$hidden</template>${button("https://gostrm.mom")}"))
    }

    @Test fun duplicateTargetsMustAgree() {
        assertEquals(listOf("https://gostrm.mom"), extract(button("https://gostrm.mom") + button("https://gostrm.mom/")))
        assertTrue(extract(button("https://gostrm.mom") + button("https://other.example")).isEmpty())
        assertTrue(extract(button("https://gostrm.mom") + button("")).isEmpty())
    }

    @Test fun publishedFallbackCloudflareChallengeIsUsable() {
        fun permitted(trusted: Boolean, code: Int, mitigation: String? = null,
                      html: String = "", server: Boolean = false, ray: Boolean = false) =
            AfterDarkDomainResolver.mayUseTrustedFallbackWithCloudflare(
                trusted, code, mitigation, html, server, ray,
            )
        assertTrue(permitted(true, 403, "challenge"))
        assertTrue(permitted(true, 503, "challenge"))
        assertFalse(permitted(true, 403, server = true, ray = true))
        assertFalse(permitted(false, 403, "challenge"))
        assertFalse(permitted(true, 404, "challenge"))
        assertFalse(permitted(true, 403))
        assertFalse(permitted(true, 503, server = true, ray = true))
    }

    @Test fun nativeNetworkFailureCanBeCheckedInPublishedBrowser() {
        assertTrue(AfterDarkDomainResolver.browserProbeUseful("GoStrm : connexion impossible (UnknownHostException)"))
        assertFalse(AfterDarkDomainResolver.browserProbeUseful("GoStrm : HTTP 403"))
        assertFalse(AfterDarkDomainResolver.browserProbeUseful("GoStrm : accès refusé par le serveur (HTTP 403)"))
        assertFalse(AfterDarkDomainResolver.browserProbeUseful("GoStrm : HTTP 404"))
        assertFalse(AfterDarkDomainResolver.browserProbeUseful(null))
    }
}
