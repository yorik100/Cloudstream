package com.afterdark.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AfterDarkDomainResolverTest {
    @Test fun recognizesGostrmAndRejectsPlaceholders() {
        assertTrue(AfterDarkDomainResolver.looksLikeAfterDarkApplication("""<title>Gostrm — Séries et films en streaming</title><script type="module" src="/assets/index-123.js"></script>"""))
        assertFalse(AfterDarkDomainResolver.looksLikeAfterDarkApplication("<title>Gostrm</title>À vendre"))
        assertFalse(AfterDarkDomainResolver.looksLikeAfterDarkApplication("""<title>Just a moment</title><script src="/assets/index-123.js"></script>"""))
    }

    @Test fun announcementSelectsOnlyPrimarySiteButton() {
        val html = """<a href="https://t.me/gstrmom">Telegram</a><a class="btn primary" href="https://gostrm.mom/watch/tv-615">Ouvrir le site</a>"""
        assertEquals(listOf("https://gostrm.mom"), AfterDarkDomainResolver.extractCurrentOrigins(html))
        assertTrue(AfterDarkDomainResolver.extractCurrentOrigins("<a href='https://advert.example'>Ouvrir le site</a>").isEmpty())
    }
}
