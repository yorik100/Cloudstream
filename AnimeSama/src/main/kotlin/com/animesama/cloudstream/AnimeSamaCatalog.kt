package com.animesama.cloudstream

import com.animesama.cloudstream.AnimeSamaParser.Edition
import com.animesama.cloudstream.AnimeSamaParser.Kind
import com.animesama.cloudstream.AnimeSamaParser.SeasonPage

/** The site's saisonN is a route. Its published caption can describe a
 * numbered season, an independent work or a whole collection of films. */
internal object AnimeSamaCatalog {
    private val regular = Regex("""^(?:saison|season|partie|part|saga|arc)\s*[-_. ]*\d+\b""", RegexOption.IGNORE_CASE)
    private val film = Regex("""^(?:films?|movies?)(?:\b|\d|_)""", RegexOption.IGNORE_CASE)
    private val bonus = Regex("""^(?:oav|ova|ona|sp[eé]cia(?:l|ux)|specials?|hors[- ]s[eé]rie|spin[- ]off)s?(?:\b|\d|_)""", RegexOption.IGNORE_CASE)
    private val generic = Regex("""(?i)^(?:films?|movies?)$""")
    private val placeholder = Regex("""(?i)^(?:(?:[ée]pisode|ep\.?|film|movie)\s*[-#: ]*\s*)?\d+$""")

    fun classify(input: List<Edition>): List<Edition> {
        // Classification controls the season and episode labels inside a card.
        val numbered = input.any { it.season > 0 && regular.containsMatchIn(it.name) }
        val editions = input.map { e ->
            val kind = when {
                film.containsMatchIn(e.group) || film.containsMatchIn(e.name) -> Kind.FILM
                bonus.containsMatchIn(e.group) || bonus.containsMatchIn(e.name) -> Kind.SPECIAL
                e.season == 0 || (numbered && !regular.containsMatchIn(e.name) &&
                    !e.name.contains("saga ", true) && !e.name.contains("arc ", true)) -> Kind.NAMED
                else -> Kind.SERIES
            }
            e.copy(kind = kind)
        }
        // Separate film1 / film2 routes can both be labelled simply "Film".
        // Use the same ordinal in every language, never the reader index.
        val genericFilms = editions.filter { it.kind == Kind.FILM && generic.matches(it.name) }
        return editions.map { e ->
            if (e.kind != Kind.FILM || !generic.matches(e.name)) return@map e
            val groups = genericFilms.filter { it.name.equals(e.name, true) }.map { it.group }.distinct()
            val caption = if (e.name.endsWith('s', true)) "Films" else "Film"
            val name = if (groups.size > 1) "$caption ${groups.indexOf(e.group) + 1}" else caption
            e.copy(name = name)
        }
    }

    fun candidates(published: List<Edition>): List<Edition> {
        val result = published.toMutableList()
        for ((group, variants) in published.groupBy { it.group }) {
            val langs = variants.map { it.lang }
            val missing = when {
                "vostfr" in langs && langs.none { it.startsWith("vf") } -> "vf"
                "vostfr" !in langs && langs.any { it.startsWith("vf") } -> "vostfr"
                else -> continue
            }
            result += variants.first().copy(path = "$group/$missing", lang = missing)
        }
        return result
    }

    // Older favourites can carry series-vf, film-film-vostfr or extra-oav-vf.
    // Keep the original route/language on every episode, including VF1 and VF2.
    fun language(key: String): String = when (val lang = key.substringAfterLast('-').lowercase()) {
        "vf1", "vf2" -> "vf"
        else -> lang
    }

    /** One real entry URL per language. Never let a film or OAV listed first
     * displace an available regular season. Film-only catalogues still work. */
    fun cards(editions: List<Edition>): List<Edition> =
        editions.groupBy { it.cardLang }.values.map { group ->
            group.minWith(compareBy<Edition>(
                { it.kind != Kind.SERIES },
                { if (it.season > 0) it.season else Int.MAX_VALUE },
                { it.lang != it.cardLang },
                { it.path },
            ))
        }

    fun select(editions: List<Edition>, key: String?): List<Edition> {
        val lang = key?.let { language(it) }
        return editions.filter { lang == null || it.cardLang == lang }.distinctBy { it.path }
    }

    fun isSingleMovie(group: List<Edition>, count: Int?): Boolean =
        group.singleOrNull()?.isMovie(count) == true

    fun caption(e: Edition, count: Int?): String = when {
        e.kind == Kind.FILM && count != null && count > 1 && generic.matches(e.name) -> "Films"
        e.kind == Kind.NAMED && count == 1 -> "Film · ${e.name}"
        else -> e.name
    }

    fun display(title: String, e: Edition): String = "${e.cardLang.uppercase()} · $title"

    /** CloudStream keys a TV episode by (season, number). Reserve ordinary
     * seasons first, then allocate positive, non-colliding slots for extras,
     * including both languages when a saved link points to a title root. */
    fun seasonNumbers(editions: List<Edition>): Map<String, Int> {
        if (editions.size == 1 && editions[0].kind != Kind.SERIES) return mapOf(editions[0].path to 1)
        val assigned = mutableMapOf<String, Int>()
        val used = mutableSetOf<Int>()
        var next = (editions.maxOfOrNull { it.season } ?: 0) + 1
        for (edition in editions.sortedBy { it.kind != Kind.SERIES }) {
            val index = if (edition.season > 0 && used.add(edition.season)) edition.season else next++
            assigned[edition.path] = index
        }
        return assigned
    }

    fun itemLabel(e: Edition, page: SeasonPage, index: Int): String {
        val number = page.episodeNumber(index)
        val lang = e.lang.uppercase()
        val name = page.itemNames.getOrNull(index)?.takeUnless { it.isBlank() || placeholder.matches(it) }
        val collection = e.kind == Kind.FILM && page.count > 1
        val label = when {
            collection -> "Film $number" + (name?.let { " · $it" } ?: "")
            e.isMovie(page.count) -> name ?: caption(e, page.count)
            e.kind == Kind.SPECIAL -> "${e.name} $number" + (name?.let { " · $it" } ?: "")
            else -> "Épisode $number · ${name ?: e.name}"
        }
        return "$label · $lang"
    }
}
