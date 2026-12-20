package com.animesama.cloudstream

import org.junit.Assert.*
import org.junit.Test

class AnimeSamaParserTest {
    @Test fun filmUsesAvailabilityAndProfileFromTheSamePage() {
        val page = AnimeSamaParser.season("""
            <script>window.__PROFILE = { loggedIn: false, csrf: "guest-1", library: {} };</script>
            <script>window.__EPISODE_NUMBERS = [1]; var eps1 = ["1"]; var eps2 = ["1"];</script>
        """, singleFilm = true)
        assertTrue(page.valid)
        assertTrue(page.hasAvailability)
        assertEquals("guest-1", page.csrf)
        assertEquals(listOf(1, 2), page.players.single().map { it.rank })
        assertTrue(page.players.single().all { it.signed && it.id == null && it.url == null })
    }

    @Test fun missingReaderOrEpisodeDoesNotShiftTheNextNumber() {
        val page = AnimeSamaParser.season("""
            window.__PROFILE = { "csrf": "test" };
            window.__EPISODE_NUMBERS = [62, 63, 65, 66];
            var eps1 = ["1", "", "", ""];
            window.eps3 = [null,,1,""];
        """)
        assertEquals(4, page.count)
        assertEquals(listOf(0, 2), page.players.indices.filter(page::showEpisode))
        assertEquals(3, page.players[2].single().rank)
        assertEquals(65, page.episodeNumber(2))
    }

    @Test fun vfWithoutALastSourceDoesNotCreateAnUnplayableEpisode() {
        val vf = AnimeSamaParser.season("""
            window.__EPISODE_NUMBERS = [24,25,26];
            var eps1 = ["1","1",""]; var eps2 = ["1","1",""]; var eps3 = ["1","1",""];
        """)
        assertEquals(listOf(24, 25), vf.players.indices.filter(vf::showEpisode).map(vf::episodeNumber))
    }

    @Test fun legacyManifestsAndListOnlyPagesStillWork() {
        val old = AnimeSamaParser.season("""
            var epsJeton = "token"; var epsMeta = {"2":["off",1]};
            var eps1 = ["lien:1","lien:2","https://cdn.example/episode.mp4"];
            creerListe(7,9);
        """)
        assertFalse(old.hasAvailability)
        assertEquals("1", old.players[0].single().id)
        assertTrue(old.players[0].single().usable(old.token))
        assertFalse(old.showEpisode(1))
        assertEquals("https://cdn.example/episode.mp4", old.players[2].single().url)
        assertEquals(9, old.episodeNumber(2))
        val listing = AnimeSamaParser.season("creerListe(1, 2);")
        assertFalse(listing.valid)
        assertTrue(listing.showEpisode(1))
    }
    @Test fun readersTwoAndThreeCanLiveInArbitrarilyNamedSameOriginJs() {
        val html = """
            <script>window.__PROFILE = { csrf: "valid" };
            window.__EPISODE_NUMBERS = [1,2]; var eps1 = ["1","1"];</script>
            <script src="/assets/47f2bd.js?v=3"></script>
            <script src="https://ads.example/evil.js"></script>
        """.trimIndent()
        assertEquals(listOf("https://animes-sama.fr/assets/47f2bd.js?v=3"),
            AnimeSamaParser.seasonScriptUrls(html, "https://animes-sama.fr", "/catalogue/dr-stone/saison1/vf"))
        val supplemental = "var eps2 = ["1","1"]; var eps3 = ["1","1"];"
        val merged = AnimeSamaParser.season(html + "<script>" + supplemental + "</script>")
        assertEquals(2, merged.count)
        assertEquals(listOf(1,2,3), merged.players[0].map { it.rank })
        assertEquals(listOf(1,2,3), merged.players[1].map { it.rank })
    }

    @Test fun duplicateSparseDeclarationDoesNotErasePreviousReaderSlots() {
        val html = """window.__PROFILE = {csrf:"x"}; window.__EPISODE_NUMBERS = [1,2];
          var eps1 = ["1","1"]; var eps2 = ["1",""]; var eps2 = ["","1"]; var eps3=["1","1"];"""
        val page = AnimeSamaParser.season(html)
        assertEquals(listOf(1,2,3),page.players[0].map{it.rank})
        assertEquals(listOf(1,2,3),page.players[1].map{it.rank})
    }

}
