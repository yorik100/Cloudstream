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

    @Test fun twoLanguageCardsIncludeAllSeasonsFilmsShortsAndSpinOffs() {
        val editions = AnimeSamaCatalog.candidates(slime)
        val cards = AnimeSamaCatalog.cards(editions)
        assertEquals(2, cards.size)
        assertEquals(setOf("saison1/vf", "saison1/vostfr"), cards.map { it.path }.toSet())
        for (main in cards) {
            val lang = main.cardLang
            val group = AnimeSamaCatalog.select(editions, lang)
            assertEquals(8, group.size)
            assertTrue(group.all { it.lang == lang })
            assertEquals("${lang.uppercase()} · Série", AnimeSamaCatalog.display("Série", main))
            assertEquals(8, AnimeSamaCatalog.seasonNumbers(group).values.toSet().size)
            assertFalse(AnimeSamaCatalog.isSingleMovie(group, 1))
            for (route in listOf("film", "oav", "saison5", "saison6")) {
                val extra = group.single { it.path == "$route/$lang" }
                assertEquals(group, AnimeSamaCatalog.select(editions, extra.cardLang))
                assertEquals(listOf(main), AnimeSamaCatalog.cards(listOf(extra) + group))
            }
            assertEquals("Film · Les larmes de la mer azur",
                AnimeSamaCatalog.caption(group.single { it.group == "saison5" }, 1))
            assertEquals("The Slime Diaries",
                AnimeSamaCatalog.caption(group.single { it.group == "saison6" }, 12))
        }
    }

    @Test fun legacyCardsAndRecommendationsUseTheWholeLanguage() {
        val editions = AnimeSamaCatalog.candidates(slime)
        for (old in listOf("series-vf", "film-film-vf", "extra-oav-vf", "extra-saison6-vf")) {
            val group = AnimeSamaCatalog.select(editions, old)
            assertEquals(8, group.size)
            assertEquals("saison1/vf", AnimeSamaCatalog.cards(group).single().path)
            val other = editions.filter { it.cardLang != AnimeSamaCatalog.language(old) }
            assertEquals("saison1/vostfr", AnimeSamaCatalog.cards(other).single().path)
        }
    }

    @Test fun alternateDubsKeepTheirOwnEpisodePathsWithinOneCard() {
        val one = title("saison1" to "Saison 1").single()
        val dubs = listOf("vf1", "vf2").map { one.copy(lang = it, path = "saison1/$it") }
        val editions = listOf(one) + dubs
        assertEquals(2, AnimeSamaCatalog.cards(editions).size)
        assertEquals(dubs, AnimeSamaCatalog.select(editions, "series-vf2"))
        assertEquals(2, AnimeSamaCatalog.seasonNumbers(dubs).values.toSet().size)
    }

    @Test fun singleFilmAndExtrasOnlyTitlesKeepARealEntryPoint() {
        val film = title("film" to "Film").single()
        assertTrue(AnimeSamaCatalog.isSingleMovie(listOf(film), 1))
        assertFalse(AnimeSamaCatalog.isSingleMovie(listOf(film), 3))
        val extras = title("film" to "Film", "oav" to "OAV")
        val card = AnimeSamaCatalog.cards(extras).single()
        assertEquals("VOSTFR · Série", AnimeSamaCatalog.display("Série", card))
        assertTrue(card in extras)
        assertEquals(extras, AnimeSamaCatalog.select(extras, card.cardLang))
        assertFalse(AnimeSamaCatalog.isSingleMovie(extras, 1))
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
        assertEquals(4, AnimeSamaCatalog.seasonNumbers(movies).values.toSet().size)
        assertEquals(4, movies.map { it.discoveryKey() }.distinct().size)
        assertEquals(2, AnimeSamaCatalog.cards(AnimeSamaCatalog.candidates(movies)).size)
        assertEquals(movies, AnimeSamaCatalog.select(movies, "film-film1-vostfr"))
    }

    @Test fun allNamedSeasonsShareACardWithTheFilm() {
        val editions = title("saison1" to "Steins;Gate", "saison2" to "Steins;Gate 0", "film" to "FILM")
        assertEquals("saison1/vostfr", AnimeSamaCatalog.cards(editions).single().path)
        assertEquals(editions, AnimeSamaCatalog.select(editions, "film-film-vostfr"))
        assertTrue(AnimeSamaCatalog.select(editions, "vf").isEmpty())
    }

    @Test fun languageSwitchMustBeVisibleAndBelongToThisWork() {
        val page = AnimeSamaParser.season("""var eps1=["https://cdn.example/one.mp4"];""")
        fun links(html: String) = AnimeSamaParser.withPageDetails(page, html, origin, "$work/film/vostfr").linkedEditions
        assertTrue(links("""<a href="$work/film/vf" class="flex hidden">VF</a>""").isEmpty())
        assertTrue(links("""<a href="https://other.example$work/film/vf">VF</a>""").isEmpty())
        assertEquals(setOf("film/vf"), links("""<a id="switchVF" href="$work/film/vf">VF</a>"""))
    }
}
