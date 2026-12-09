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
        assertTrue(FrembedPlayer.VIP.offered(season.getValue(4)))
        assertTrue(FrembedPlayer.FREE.offered(season.getValue(4)))
        assertFalse(FrembedPlayer.VIP.offered(season.getValue(5)))
        assertFalse(FrembedPlayer.FREE.offered(FrembedPlayers(false, true)))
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
        assertTrue(FrembedPlayer.VIP.offered(old.players))
        assertTrue(FrembedPlayer.FREE.offered(old.players))
        val current = old.copy(players = FrembedPlayers(false, true))
        assertEquals(current, FrembedPlaybackRequest.decode(current.encode()))
        assertNull(FrembedPlaybackRequest.decode("tmdbId=86031&type=tv&season=3&episode=0"))
        assertNull(FrembedPlaybackRequest.decode("tmdbId=620&type=%"))
    }

    @Test fun officialWebRoutesKeepTheMovieAndEpisodeIds() {
        val origin = "https://frembed.rest"
        val movie = FrembedPlaybackRequest(620, "movie")
        val episode = FrembedPlaybackRequest(86031, "tv", 3, 2)
        assertEquals("$origin/embed/movie/620", FrembedPlayer.FREE.url(origin, movie))
        assertEquals("$origin/embed/serie/86031?sa=3&epi=2", FrembedPlayer.FREE.url(origin, episode))
        assertEquals("$origin/movies/cloudstream/620#regarder", FrembedPlayer.VIP.url(origin, movie))
        assertEquals("$origin/tv-show/cloudstream/86031#regarder", FrembedPlayer.VIP.url(origin, episode))
    }

    @Test fun ordinaryPlayUsesThePublicTitleForVipOnlyAndMixedAvailability() {
        val origin = "https://frembed.rest"
        val futurama = FrembedPlaybackRequest(615, "tv", 1, 1, FrembedPlayers(true, true))
        val drStone = FrembedPlaybackRequest(86031, "tv", 3, 2, FrembedPlayers(false, true))
        val ghostbusters = FrembedPlaybackRequest(620, "movie", players = FrembedPlayers(true, true))
        assertEquals("$origin/tv-show/cloudstream/615#regarder", FrembedPlayer.SITE.url(origin, futurama))
        assertEquals("$origin/tv-show/cloudstream/86031#regarder", FrembedPlayer.SITE.url(origin, drStone))
        assertEquals("$origin/movies/cloudstream/620#regarder", FrembedPlayer.SITE.url(origin, ghostbusters))
    }

    @Test fun uqloadLabelsMirrorsAndNamedRedirectsRequireTheWebReader() {
        assertTrue(FrembedWebOnlyHost.isUqloadName("VF · UqLoad"))
        assertTrue(FrembedWebOnlyHost.isUqloadName("UQ-load HD"))
        assertTrue(FrembedWebOnlyHost.isUqloadUrl("https://cdn.uqload.cx/embed-abc.html"))
        assertTrue(FrembedWebOnlyHost.isUqloadUrl("https://frembed.rest/stream?server=UqLoad"))
        assertFalse(FrembedWebOnlyHost.isUqloadUrl("https://voe.sx/embed/abc"))
        assertFalse(FrembedWebOnlyHost.isUqloadUrl("https://example.org/poster/uqload.jpg"))
    }
}
