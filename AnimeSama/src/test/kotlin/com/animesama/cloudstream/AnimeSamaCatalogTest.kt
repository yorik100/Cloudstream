package com.animesama.cloudstream

import com.animesama.cloudstream.AnimeSamaParser.Kind
import org.junit.Assert.*
import org.junit.Test

class AnimeSamaCatalogTest {
    private val origin = "https://test.example"
    private val work = "/catalogue/exemple"
    private fun title(vararg names: Pair<String, String>) = AnimeSamaParser.title(
        names.joinToString("") { (route, name) ->
            """<a href="$work/$route/vostfr"><!-- Saison 1 --><div>$name</div></a>"""
        }, origin, work,
    ).editions

    private val slime = title("film" to "FILM", "oav" to "OAV", "saison1" to "Saison 1",
        "saison2" to "Saison 2", "saison3" to "Saison 3", "saison4" to "Saison 4",
        "saison5" to "Les larmes de la mer azur", "saison6" to "The Slime Diaries")

    @Test fun shortsAndNamedWorksHaveTheirOwnCardsAndUrlsInBothLanguages() {
        val editions = AnimeSamaCatalog.candidates(slime)
        val cards = AnimeSamaCatalog.cards(editions)
        assertEquals(10, cards.size)
        assertEquals(10, cards.map { it.path }.distinct().size)
        for (lang in listOf("vf", "vostfr")) {
            val main = cards.single { it.key() == "series-$lang" }
            assertEquals("saison1/$lang", main.path)
            assertEquals(8, AnimeSamaCatalog.select(editions, main.key()).size)
            for (route in listOf("film", "oav", "saison5", "saison6")) {
                val extra = cards.single { it.path == "$route/$lang" }
                assertEquals(listOf(extra), AnimeSamaCatalog.select(editions, extra.key()))
            }
        }
        assertTrue(cards.single { it.path == "saison5/vf" }.isMovie(1))
        assertFalse(cards.single { it.path == "saison6/vf" }.isMovie(12))
        assertTrue(AnimeSamaCatalog.display("Série", cards.single { it.path == "film/vf" }, 1).startsWith("VF · Film"))
    }

    @Test fun rootAndMainHaveDistinctPositiveSeasonSlots() {
        val editions = AnimeSamaCatalog.candidates(slime)
        val slots = AnimeSamaCatalog.seasonNumbers(editions)
        assertEquals(16, slots.values.toSet().size)
        assertTrue(slots.values.all { it > 0 })
        assertEquals(1, slots["saison1/vostfr"])
        val series = AnimeSamaCatalog.select(editions, "series-vf")
        assertTrue(series.all { it.lang == "vf" })
        assertEquals(1, AnimeSamaCatalog.seasonNumbers(series)["saison1/vf"])
    }

    @Test fun oneRouteCanHaveManyFilmsAndHolesInVf() {
        val films = title("saison13" to "Films").single()
        val html = """
            window.__EPISODE_NUMBERS = [1,2,4]; var eps1 = ["1","","1"];
            <select id="selectEpisodes"><option>Episode 1</option><option>Deux</option>
            <option>Le retour</option></select>
        """
        val page = AnimeSamaParser.withPageDetails(AnimeSamaParser.season(html), html, origin, "$work/saison13/vostfr")
        assertFalse(films.isMovie(page.count))
        assertEquals(listOf(0, 2), page.players.indices.filter(page::showEpisode))
        assertEquals("Film 1 · VOSTFR", AnimeSamaCatalog.itemLabel(films, page, 0))
        assertEquals("Film 4 · Le retour · VOSTFR", AnimeSamaCatalog.itemLabel(films, page, 2))
    }

    @Test fun multipleFilmRoutesKeepTheirNamesAndSeparateIds() {
        val movies = title("film1" to "Film", "film2" to "FILM", "saison5" to "Film - Le train",
            "saison6" to "Film - Le château")
        assertTrue(movies.all { it.kind == Kind.FILM })
        assertEquals(listOf("Film 1", "Film 2", "Film - Le train", "Film - Le château"), movies.map { it.name })
        assertEquals(4, movies.map { it.key() }.distinct().size)
        assertEquals(8, AnimeSamaCatalog.cards(AnimeSamaCatalog.candidates(movies)).size)
    }

    @Test fun allNamedSeasonsRemainGroupedWhileFilmsAreSeparate() {
        val editions = title("saison1" to "Steins;Gate", "saison2" to "Steins;Gate 0", "film" to "FILM")
        assertEquals(2, AnimeSamaCatalog.cards(editions).size)
        assertEquals("series-vostfr", editions[1].key())
        assertEquals("film-film-vostfr", editions[2].key())
    }

    @Test fun languageSwitchMustBeVisibleAndBelongToThisWork() {
        val page = AnimeSamaParser.season("""var eps1=["https://cdn.example/one.mp4"];""")
        fun links(html: String) = AnimeSamaParser.withPageDetails(page, html, origin, "$work/film/vostfr").linkedEditions
        assertTrue(links("""<a href="$work/film/vf" class="flex hidden">VF</a>""").isEmpty())
        assertTrue(links("""<a href="https://other.example$work/film/vf">VF</a>""").isEmpty())
        assertEquals(setOf("film/vf"), links("""<a id="switchVF" href="$work/film/vf">VF</a>"""))
    }
}
