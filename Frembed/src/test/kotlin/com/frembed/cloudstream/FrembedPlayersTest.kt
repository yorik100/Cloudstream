package com.frembed.cloudstream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FrembedPlayersTest {
    @Test fun escapedTitleKeepsVipOnlyEpisodesAndUsesFlagsPerSeason() {
        val seasons = """[{"sa":1,"episodes":[
            {"epi":1,"title":"Test \"[HD]\"","hasLinks":false,"hasVip":true},
            {"epi":2,"hasLinks":false,"hasVip":false}]},
            {"sa":3,"episodes":[{"epi":2,"hasLinks":true,"hasVip":false}]}]"""
        val rsc = """5:["x",{"seasons":"Saisons"},{"seasons":[{"name":"unrelated"}]},{"seasons":$seasons}]"""
        val html = "<script>self.__next_f.push(${JSONArray().put(1).put(rsc)})</script>"
        val players = FrembedAvailability.fromTitle(html)!!
        assertEquals(FrembedPlayers(false, true), players[1]?.get(1))
        assertEquals(false, players[1]?.get(2)?.available)
        assertEquals(FrembedPlayers(true, false), players[3]?.get(2))
        assertNull(players[3]?.get(1))
    }

    @Test fun legacySeasonsAndUnknownPageSchemas() {
        val old = """<script type="application/json">{"initialSeasons":[
            {"sa":0,"episodes":[{"epi":1,"hasLinks":true}]}]}</script>"""
        assertEquals(FrembedPlayers(true, null), FrembedAvailability.fromTitle(old)?.get(0)?.get(1))
        assertNull(FrembedAvailability.fromTitle("<script>var i = 1;</script>"))
        assertNull(FrembedAvailability.fromTitle("""<script>{"seasons":[{"number":1}]}</script>"""))
        assertNull(FrembedAvailability.episodes(JSONArray("""[{"epi":1}]""")))
    }

    @Test fun seasonEndpointReportsBothReadersIndependently() {
        val entries = JSONArray("""[{"epi":4,"hasVip":true,"hasLinks":true},
            {"epi":5,"hasVip":false,"hasLinks":true}]""")
        val season = FrembedAvailability.episodes(entries)!!
        assertEquals(FrembedPlayers(true, true), season[4])
        assertEquals(FrembedPlayers(true, false), season[5])
    }

    @Test fun movieCatalogueConfirmsTheRequestedId() {
        val movie = JSONObject("""{"result":{"items":[{"tmdb":"620"}]}}""")
        assertEquals(true, FrembedAvailability.inMovieCatalogue(movie, 620))
        assertEquals(false, FrembedAvailability.inMovieCatalogue(movie, 621))
        assertEquals(false, FrembedAvailability.inMovieCatalogue(JSONObject("""{"result":{"items":[]}}"""), 620))
        assertNull(FrembedAvailability.inMovieCatalogue(JSONObject(), 620))
    }

    @Test fun savedEpisodesStillOpenAndNewRequestsRetainChoice() {
        val old = FrembedPlaybackRequest.decode("tmdbId=86031&type=tv&season=3&episode=2")!!
        assertEquals(FrembedPlayers(), old.players)
        val current = old.copy(players = FrembedPlayers(false, true))
        assertEquals(current, FrembedPlaybackRequest.decode(current.encode()))
        assertNull(FrembedPlaybackRequest.decode("tmdbId=86031&type=tv&season=3&episode=0"))
        assertNull(FrembedPlaybackRequest.decode("tmdbId=620&type=%"))
    }

    @Test fun onlyConfirmedVipOnlyTitlesGetAnAvailabilityNote() {
        assertTrue(FrembedPlayers(false, true).describeNativeAvailability("Résumé")!!.endsWith("\n\nRésumé"))
        assertTrue(FrembedPlayers(false, true).describeNativeAvailability(null)!!.contains("Lecture native indisponible"))
        assertEquals("Résumé", FrembedPlayers(true, true).describeNativeAvailability("Résumé"))
        assertNull(FrembedPlayers(null, true).describeNativeAvailability(null))
    }

    @Test fun uqloadLabelsMirrorsAndNamedRedirectsUseNativeResolver() {
        assertTrue(FrembedUqloadMediaPolicy.isUqloadName("VF · UqLoad"))
        assertTrue(FrembedUqloadMediaPolicy.isUqloadName("UQ-load HD"))
        assertTrue(FrembedUqloadMediaPolicy.isUqloadUrl("https://cdn.uqload.cx/embed-abc.html"))
        assertTrue(FrembedUqloadMediaPolicy.isUqloadUrl("https://frembed.rest/stream?server=UqLoad"))
        assertFalse(FrembedUqloadMediaPolicy.isUqloadUrl("https://voe.sx/embed/abc"))
        assertFalse(FrembedUqloadMediaPolicy.isUqloadUrl("https://example.org/poster/uqload.jpg"))
    }
}
