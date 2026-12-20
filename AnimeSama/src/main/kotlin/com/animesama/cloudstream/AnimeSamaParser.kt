package com.animesama.cloudstream

import org.jsoup.Jsoup
import org.json.JSONObject
import java.net.URI

/** Own parsing of the site's published HTML and season manifests. No scripts executed. */
internal object AnimeSamaParser {
    enum class Kind { SERIES, FILM, SPECIAL, NAMED }
    data class Edition(
        val name: String, val path: String, val lang: String, val group: String, val season: Int,
        val kind: Kind = Kind.SERIES,
    ) {
        val cardLang: String get() = AnimeSamaCatalog.language(lang)

        // The language switch may be present only on a film or special.
        // Discover it independently even when all routes share one card.
        fun discoveryKey() = when (kind) {
            Kind.SERIES -> "series-$lang"
            Kind.FILM -> "film-$group-$lang"
            else -> "extra-$group-$lang"
        }

        fun isMovie(count: Int?) = when (kind) {
            Kind.FILM -> count == 1 || (count == null && !name.equals("Films", true))
            Kind.NAMED -> count == 1
            else -> false
        }
    }
    data class Work(val title: String, val description: String?, val poster: String?, val year: Int?, val editions: List<Edition>)
    data class Entry(val number: Int, val language: String, val pagePath: String, val label: String)
    data class Player(val rank: Int, val id: String?, val url: String?, val host: String?, val removed: Boolean,
                      val signed: Boolean = false) {
        fun usable(token: String?) = !removed && (url != null || (id != null && !token.isNullOrBlank()))
        // Metadata and episode visibility must not depend on whether the
        // current session has already obtained a fresh URL-resolving token.
        fun declared() = !removed && (signed || url != null || id != null)
    }
    data class SeasonPage(
        val valid: Boolean,
        val token: String?,
        val count: Int,
        val players: List<List<Player>>,
        val episodeNumbers: List<Int> = emptyList(),
        val hasAvailability: Boolean = false,
        val csrf: String? = null,
        val cookies: Map<String, String> = emptyMap(),
        val itemNames: List<String> = emptyList(),
        val linkedEditions: Set<String> = emptySet(),
    ) {
        fun episodeNumber(index: Int) = episodeNumbers.getOrNull(index) ?: index + 1

        // A missing source in an explicit availability table is different
        // from an older season with only a published episode list.
        fun showEpisode(index: Int): Boolean {
            val row = players.getOrNull(index) ?: return false
            return row.any { it.declared() } || (row.isEmpty() && !hasAvailability)
        }
    }
    data class Card(val slug: String, val title: String, val poster: String?)

    private val slug = Regex("[a-z0-9][a-z0-9._-]{0,130}")
    private val panel = Regex("""panneauAnime\s*\(\s*['\"]([^'\"]+)['\"]\s*,\s*['\"]([^'\"]+)['\"]\s*\)""")
    private val epsArray = Regex("""\b(?:(?:var|const|let)\s+|(?:window|globalThis)\s*\.\s*)?eps(\d+)\s*=\s*\[([^]]*)]""", RegexOption.DOT_MATCHES_ALL)
    private val csrfField = Regex("""\b__PROFILE\s*=\s*\{[^{}]{0,1024}?\bcsrf\b["']?\s*:\s*["']([^"'\s]{1,512})["']""")
    private val numberArray = Regex("""\b__EPISODE_NUMBERS\s*=\s*\[([^]]*)]""")
    // Anime-Sama's newer season pages publish the *episode list* separately
    // from eps1/eps2 (the player declarations). These calls are static page
    // data, not JS we execute. See creerListe(1, 24), newSPF("Film"), etc.
    private val episodeCall = Regex("""\b(resetListe|creerListe|newSPF|newSP|finirListe)\s*\(([^)]*)\)""")
    // Keep nulls and sparse slots so indices always refer to the original episode.
    private val slot = Regex(""",\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)'|(1)\s*(?=,|$)|[^,]*)""")
    private val langs = setOf("vostfr", "vf", "vf1", "vf2", "vo", "vosteng", "va")
    private val originPattern = Regex("""https://[a-z0-9][a-z0-9.-]+(?::443)?/?""", RegexOption.IGNORE_CASE)

    fun origin(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val u = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        if (u.scheme != "https" || u.host.isNullOrBlank() || u.port !in setOf(-1, 443) ||
            !u.userInfo.isNullOrBlank() || !u.query.isNullOrBlank() || !u.fragment.isNullOrBlank() ||
            u.path !in listOf("", "/")) return null
        return "https://${u.host.lowercase()}".takeIf { originPattern.matches(it) }
    }

    /** Strictly the CTA described by Referia; never ads or arbitrary links. */
    fun referiaDomain(html: String): String? {
        val links = Jsoup.parse(html).select("a.btn-primary[href]").filter {
            it.text().trim().replace(Regex("\\s+"), " ").equals("Accéder à Anime-Sama", true)
        }.mapNotNull { origin(it.attr("href")) }.distinct()
        return links.singleOrNull()
    }

    fun workPath(raw: String): String? {
        val path = runCatching { URI(raw).path }.getOrNull() ?: raw.substringBefore('?')
        val m = Regex("""^/catalogue/([a-z0-9][a-z0-9._-]*)/?$""").matchEntire(path) ?: return null
        return "/catalogue/${m.groupValues[1]}"
    }

    /** Accept published season/film URLs as load entry points, not only title roots.
     * Do not turn arbitrary /catalogue/... descendants into a work URL.
     */
    fun workForLoad(raw: String): String? {
        workPath(raw)?.let { return it }
        val route = runCatching { URI(raw).path }.getOrNull() ?: return null
        val parts = route.trim('/').split('/')
        if (parts.size < 4 || parts.first() != "catalogue") return null
        val work = workPath("/catalogue/${parts[1]}") ?: return null
        return work.takeIf {
            safeSeason(route, work, "https://local.invalid")
                ?.startsWith("scan", ignoreCase = true) == false
        }
    }

    /** A direct edition URL can be loaded even if the title page omits it.
     * The season page still has to exist and contain usable players.
     */
    fun editionForPath(relative: String): Edition? {
        val parts = relative.trim('/').split('/')
        if (parts.size < 2 || parts.last().lowercase() !in langs ||
            !parts.all { slug.matches(it.lowercase()) }) return null
        val group = parts.dropLast(1).joinToString("/")
        if (group.startsWith("scan", ignoreCase = true)) return null
        val seasonNumber = Regex("""saison[-_]?(\d+)""")
            .find(group.lowercase())?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val name = if (group.startsWith("film", true)) "Film" else
            if (seasonNumber > 0) "Saison $seasonNumber" else group.replace('-', ' ')
        return AnimeSamaCatalog.classify(listOf(
            Edition(name, relative.trim('/'), parts.last().lowercase(), group, seasonNumber)
        )).single()
    }

    fun safeSeason(path: String, work: String, base: String): String? {
        val uri = runCatching { URI("$base$work/").resolve(path.trim()) }.getOrNull() ?: return null
        if (uri.rawAuthority != URI(base).rawAuthority || uri.scheme != "https") return null
        val prefix = "$work/"
        val route = uri.rawPath ?: return null
        if (!route.startsWith(prefix)) return null
        val parts = route.removePrefix(prefix).trimEnd('/').split('/')
        if (parts.size < 2 || parts.last().lowercase() !in langs ||
            !parts.all { slug.matches(it.lowercase()) }) return null
        return parts.joinToString("/")
    }

    fun title(html: String, origin: String, path: String): Work {
        val document = Jsoup.parse(html, origin)
        val title = (document.selectFirst("#titreOeuvre")
            ?: document.selectFirst("h1, meta[property=og:title]"))?.let {
            if (it.tagName() == "meta") it.attr("content") else it.text()
        }?.trim()?.takeIf(String::isNotBlank)
            ?: document.title().substringBefore('|').substringBefore(" - Streaming").trim()
        val description = document.selectFirst("#synopsisText, .oe-synopsis, meta[property=og:description]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            ?.trim()?.takeIf(String::isNotBlank)
        val posterElement = document.selectFirst(".oe-affiche img, #afficheOeuvre img, img[src*=image.tmdb.org]")
        val poster = listOfNotNull(posterElement?.absUrl("src"),
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("img#coverOeuvre")?.absUrl("src"))
            .firstOrNull { it.startsWith("https://") && it.isNotBlank() }
        val year = Regex("""\b(?:19|20)\d{2}\b""").find(document.selectFirst(".oe-meta")?.text().orEmpty())?.value?.toIntOrNull()
        val entries = mutableListOf<Edition>()
        fun add(name: String, raw: String) {
            val season = safeSeason(raw, path, origin) ?: return
            if (season.startsWith("scan", true)) return
            val language = season.substringAfterLast('/').lowercase()
            val group = season.substringBeforeLast('/')
            if (entries.any { it.path == season }) return
            val seasonNumber = Regex("""saison[-_]?(\d+)""").find(group.lowercase())?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
            entries += Edition(name.ifBlank { group }, season, language, group, seasonNumber)
        }
        // Do not expose panels disabled in HTML or JavaScript comments.
        val published = html
            .replace(Regex("""<!--[\s\S]*?-->"""), "")
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""(?m)^\s*//.*$"""), "")
        for (m in panel.findAll(published)) {
            if (!m.groupValues[1].equals("nom", true)) add(m.groupValues[1], m.groupValues[2])
        }
        // Older editions sometimes publish real hrefs instead of panneauAnime.
        for (el in document.select("a[href], [data-href], [data-url], option[value]")) {
            for (key in listOf("href", "data-href", "data-url", "value")) {
                if (el.hasAttr(key)) add(el.text(), el.attr(key))
            }
        }
        return Work(title, description, poster, year, AnimeSamaCatalog.classify(entries))
    }

    /** Published season scripts may use arbitrary hashed filenames.
     * Only return HTTPS scripts that belong to this site's own origin.
     * Keep page order and bound the fetch list to avoid long waits.
     */
    internal fun seasonScriptUrls(html: String, origin: String, pagePath: String): List<String> {
        val site = runCatching { URI(origin) }.getOrNull() ?: return emptyList()
        return Jsoup.parse(html, "$origin$pagePath/").select("script[src]")
            .mapNotNull { el ->
                val url = el.absUrl("src")
                val u = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
                url.takeIf {
                    u.scheme.equals("https", true) && u.host.equals(site.host, true) &&
                        u.port in listOf(-1, 443) && u.userInfo == null &&
                        u.rawPath.orEmpty().endsWith(".js", true)
                }
            }.distinct().take(16)
    }

    /** Keep indices aligned with epsN, including slots without a reader. */
    fun withPageDetails(page: SeasonPage, html: String, origin: String, pagePath: String): SeasonPage {
        val doc = Jsoup.parse(html, "$origin$pagePath/")
        val work = "/catalogue/" + pagePath.split('/')[2]
        val links = doc.select("a[href]:not(.hidden):not([hidden]):not([aria-disabled=true])")
            .mapNotNull { safeSeason(it.absUrl("href"), work, origin) }.toSet()
        val options = doc.select("#selectEpisodes option").map { it.text().trim() }
        val names = if (options.size == page.count) options else {
            // Some older film pages use one named newSPF call per film.
            Regex("""\bnewSPF?\s*\(\s*["']([^"']+)["']\s*\)""").findAll(html)
                .map { it.groupValues[1].trim() }.toList().takeIf { it.size == page.count }.orEmpty()
        }
        return page.copy(itemNames = names, linkedEditions = links)
    }

    /** Parse episode numbers actually published by the season listing.
     * Never assume that episode 62 in an arc is episode 1.
     * `finirListe(n)` needs a known player count to determine its endpoint.
     */
    internal fun publishedEpisodeNumbers(html: String, knownCount: Int): List<Int> {
        val code = html.replace(Regex("""<!--[\s\S]*?-->"""), "")
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""(?m)^\s*//.*$"""), "")
        val list = mutableListOf<Int>()
        var specials = 0
        val callMatches = episodeCall.findAll(code).take(10000)
        for (match in callMatches) {
            // Ignore helper function declarations; only top-level invocations
            // on the published season page describe actual episode tiles.
            if (code.substring(0, match.range.first).takeLast(24).trimEnd().endsWith("function")) continue
            val fn = match.groupValues[1]
            val args = match.groupValues[2].split(',').map(String::trim)
            fun number(i: Int) = args.getOrNull(i)?.toIntOrNull()?.takeIf { it in 1..5000 }
            when (fn) {
                "resetListe" -> { list.clear(); specials = 0 }
                "creerListe" -> {
                    val from = number(0) ?: continue
                    val to = number(1) ?: continue
                    if (to < from || to - from > 5000) continue
                    for (n in from..to) if (list.size < 5000) list += n
                }
                "finirListe" -> {
                    val from = number(0) ?: continue
                    if (knownCount <= 0) continue
                    val end = from + (knownCount - list.size - specials) - 1
                    if (end < from || end - from > 5000) continue
                    for (n in from..end) if (list.size < 5000) list += n
                }
                "newSP", "newSPF" -> {
                    // A named special or movie adds a single *published* tile.
                    // Its displayed label may not be a numeric episode.
                    if (list.size < 5000) {
                        list += (number(0) ?: ((list.lastOrNull() ?: 0) + 1))
                        specials++
                    }
                }
            }
        }
        return list.take(5000)
    }

    fun season(html: String, fallbackToken: String? = null, singleFilm: Boolean = false): SeasonPage {
        val csrf = csrfField.find(html)?.groupValues?.get(1)
        val declaredNumbers = numberArray.find(html)?.groupValues?.get(1)
        val token = Regex("""\b(?:(?:var|const|let)\s+|(?:window|globalThis)\s*\.\s*)?epsJeton\s*=\s*['\"]([^'\"]+)['\"]""")
            .find(html)?.groupValues?.getOrNull(1) ?: fallbackToken
        val metadata = Regex("""\b(?:var|const|let)\s+epsMeta\s*=\s*(\{[\s\S]*?\})\s*;""")
            .find(html)?.groupValues?.getOrNull(1)?.let { runCatching { JSONObject(it) }.getOrNull() }
        // Different same-origin scripts may declare a subset of reader ranks.
        // Merge each epsN by slot: a sparse declaration in a second script
        // must not erase already published episodes for the same reader.
        val byRank = linkedMapOf<Int, List<String>>()
        for (m in epsArray.findAll(html)) {
            val rank = m.groupValues[1].toIntOrNull()?.takeIf { it in 1..16 } ?: continue
            val body = m.groupValues[2].trimEnd().removeSuffix(",")
            val values = if (body.isBlank()) emptyList() else slot.findAll("," + body).map {
                (it.groups[1]?.value ?: it.groups[2]?.value ?: it.groups[3]?.value.orEmpty()).replace("\\/", "/")
            }.toList()
            val existing = byRank[rank]
            byRank[rank] = if (existing == null) values else List(maxOf(existing.size, values.size)) { i ->
                existing.getOrNull(i).orEmpty().ifBlank { values.getOrNull(i).orEmpty() }
            }
        }
        val arrays = byRank.entries.sortedBy { it.key }.map { it.key to it.value }
        // If a *single-film* page serializes sources without eps1=..., the
        // published lien markers still identify its player IDs. Do not apply
        // this shortcut to multi-episode seasons (there is no mapping then).
        val filmPlayers = if (singleFilm && arrays.isEmpty() && !token.isNullOrBlank()) {
            val scripts = Regex("""<script\b[^>]*>([\s\S]*?)</script\s*>""", RegexOption.IGNORE_CASE)
                .findAll(html).map { it.groupValues[1] }.joinToString("\n")
            Regex("""["']lien:([0-9]{1,14})["']""")
                .findAll(scripts).map { it.groupValues[1] }.distinct().take(6)
                .mapIndexed { rank, id -> Player(rank + 1, id, null, null, false) }
                .toList()
        } else emptyList()
        val playerCount = arrays.maxOfOrNull { it.second.size } ?: if (filmPlayers.isNotEmpty()) 1 else 0
        // Newer pages store reader availability in epsN and the actual
        // episode numbers separately. Never compact a sparse list.
        val availability = arrays.isNotEmpty() && (declaredNumbers != null || csrf != null) &&
            arrays.all { (_, values) -> values.all { it.isBlank() || it.trim() == "1" } }
        val published = declaredNumbers?.trim()?.removeSuffix(",")?.split(',')?.map {
            it.trim().trim('"', '\'').toIntOrNull() ?: 0
        }?.takeIf { it.size == playerCount && it.all { n -> n > 0 } }
            ?: if (availability) emptyList() else publishedEpisodeNumbers(html, playerCount)
        val count = maxOf(playerCount, published.size)
        val entries = (0 until count).map { index ->
            arrays.mapNotNull { (rank, a) ->
                val raw = a.getOrNull(index)?.trim().orEmpty()
                if (raw.isBlank()) return@mapNotNull null
                if (raw == "1" && rank in 1..8 && (csrf != null || declaredNumbers != null)) {
                    Player(rank, null, null, null, false, signed = true)
                } else if (raw.startsWith("lien:") && raw.drop(5).matches(Regex("[0-9]{1,14}"))) {
                    val id = raw.drop(5)
                    val flags = metadata?.optJSONArray(id)
                    val host = flags?.optString(0)?.takeIf(String::isNotBlank)
                    val removed = flags?.optInt(1, 0) in setOf(1, 2)
                    Player(rank, id, null, host, removed)
                } else if (raw.startsWith("https://") || raw.startsWith("http://")) {
                    Player(rank, null, raw, null, false)
                } else null
            }
        }
        val rows = if (filmPlayers.isNotEmpty() && entries.isNotEmpty()) {
            listOf(filmPlayers) + entries.drop(1)
        } else entries
        val valid = rows.any { row -> row.any { it.declared() } }
        if (valid || availability) return SeasonPage(valid, token, count, rows, published, availability, csrf)
        // Modern film/episode pages can declare their episode tiles in HTML,
        // before any player is selected. These are only a navigational index:
        // no fictitious player or media URL is invented.
        val document = Jsoup.parse(html)
        val numbers = document.select(
            "[data-episode], [data-episode-number], a[href*=episode], button[data-index], " +
                "button, [role=button], .episode, .episode-btn, .episode-item",
        ).mapNotNull { element ->
            val raw = listOf("data-episode", "data-episode-number", "data-index")
                .firstNotNullOfOrNull { key -> element.attr(key).toIntOrNull() }
                ?: Regex("""(?:episode|épisode|ep)[-/= ]+(\d{1,5})""", RegexOption.IGNORE_CASE)
                    .find(element.attr("href"))?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("""^(?:épisode|episode|ep|e)\s*0*(\d{1,4})$""", RegexOption.IGNORE_CASE)
                    .matchEntire(element.text().trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
            raw?.takeIf { it in 1..5000 }
        }
        // The list call is authoritative for season-page indexing, unlike
        // a generic page button containing an unrelated number.
        val episodeCount = if (count > 0) count else numbers.maxOrNull() ?: 0
        val episodeRows = if (episodeCount > rows.size) {
            rows + List(episodeCount - rows.size) { emptyList() }
        } else rows
        return SeasonPage(false, token, episodeCount, episodeRows, published)
    }

    fun catalogue(html: String, origin: String): List<Card> {
        val doc = Jsoup.parse(html, origin)
        val cards = linkedMapOf<String, Card>()
        for (a in doc.select("a[href*=/catalogue/]")) {
            val full = a.absUrl("href")
            val uri = runCatching { URI(full) }.getOrNull() ?: continue
            if (uri.scheme != "https" || uri.rawAuthority != URI(origin).rawAuthority) continue
            val parts = uri.path.trim('/').split('/')
            if (parts.size < 2 || parts.first() != "catalogue") continue
            val route = workPath("/catalogue/${parts[1]}") ?: continue
            if (parts.size > 2 && (parts[2].startsWith("scan", true) ||
                    safeSeason(full, route, origin) == null)) continue
            val slug = route.substringAfterLast('/')
            val image = a.selectFirst("img")
            val title = a.selectFirst("h2,h3,h4,.titre,.title")?.text()?.trim()
                ?: image?.attr("alt")?.trim()?.takeIf(String::isNotBlank)
                ?: a.text().trim().takeIf(String::isNotBlank)
                ?: slug.replace('-', ' ')
            val poster = listOf(image?.absUrl("data-src"), image?.absUrl("src"))
                .firstOrNull { !it.isNullOrBlank() && it.startsWith("https://") }
            cards.putIfAbsent(slug, Card(slug, title, poster))
        }
        return cards.values.toList()
    }

    fun sitemap(xml: String): List<String> = Regex("""<loc>\s*https?://[^/\s]+/catalogue/([a-z0-9][a-z0-9._-]*)/?\s*</loc>""", RegexOption.IGNORE_CASE)
        .findAll(xml).map { it.groupValues[1].lowercase() }.distinct().toList()
}
