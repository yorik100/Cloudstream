package com.animesama.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class AnimeSamaProvider : MainAPI() {
    override var name = "Anime-Sama"
    override var mainUrl = AnimeSamaDomainResolver.DEFAULT_ORIGIN
    override var lang = "fr"
    override val hasMainPage = true
    override val usesWebView = false
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)
    override val mainPage = mainPageOf(
        "catalogue" to "Catalogue Anime-Sama",
        "recent" to "Derniers ajouts Anime-Sama",
    )

    private val domain = AnimeSamaDomainResolver()
    private data class CachedSeason(val at: Long, val value: AnimeSamaParser.SeasonPage)
    private val seasonCache = ConcurrentHashMap<String, CachedSeason>()
    private var sitemapCache: Pair<Long, List<String>>? = null

    internal suspend fun prepareDomain() {
        runCatching { resolve() }.onFailure { Log.w(TAG, "Résolution initiale impossible") }
    }

    private suspend fun resolve(failed: String? = null): String {
        val current = domain.resolve(failed)
        if (current != mainUrl) sitemapCache = null
        mainUrl = current
        return current
    }

    private data class FetchedPage(val html: String, val cookies: Map<String, String>)

    private suspend fun getHtml(url: String, referer: String? = null, expectedPath: String? = null): String? =
        getPage(url, referer, expectedPath)?.html

    private suspend fun getPage(url: String, referer: String?, expectedPath: String?): FetchedPage? {
        return try {
            val response = app.get(
                url = url, headers = AnimeSamaDomainResolver.HEADERS,
                referer = referer ?: "$mainUrl/", timeout = 12L, cacheTime = 0,
            )
            try {
                val finalUrl = URI(response.url)
                if (expectedPath != null && (finalUrl.path?.trimEnd('/') != expectedPath ||
                        finalUrl.scheme != "https" || finalUrl.rawAuthority != URI(url).rawAuthority)) {
                    Log.w(TAG, "Route de saison redirigée : $expectedPath (HTTP ${response.code})")
                    return null
                }
                if (response.isSuccessful) FetchedPage(response.text, response.cookies) else {
                    Log.w(TAG, "Page HTTP ${response.code} route=${URI(url).path}")
                    null
                }
            } finally {
                response.body.close()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Page indisponible (${error.javaClass.simpleName})")
            null
        }
    }

    private suspend fun requiredPage(route: String): Pair<String, String> {
        val first = resolve()
        getHtml(first + route)?.let { return first to it }
        // A missing title alone does not mean that the entire domain is down.
        val root = getHtml("$first/")
        if (root == null || !root.contains("catalogue", true)) {
            val next = resolve(first)
            getHtml(next + route)?.let { return next to it }
        }
        throw ErrorLoadingException("Page Anime-Sama inaccessible")
    }

    private fun AnimeSamaParser.Edition.isFilm() =
        group.startsWith("film", true) || group.startsWith("movie", true) ||
            name.trim().startsWith("film", true)

    private fun AnimeSamaParser.Edition.key(): String {
        val kind = if (isFilm()) "film-$group" else "series"
        return "$kind-${lang.lowercase()}"
    }

    private fun AnimeSamaParser.Edition.display(title: String): String {
        val suffix = if (isFilm()) " · ${name.ifBlank { "Film" }}" else ""
        return "$title$suffix · ${lang.uppercase()}"
    }

    private fun candidates(info: AnimeSamaParser.Work): List<AnimeSamaParser.Edition> {
        val editions = info.editions.toMutableList()
        // Some titles publish only the default language on their landing page.
        for ((group, variants) in info.editions.groupBy { it.group }) {
            val langs = variants.map { it.lang.lowercase() }
            val missing = when {
                "vostfr" in langs && langs.none { it.startsWith("vf") } -> "vf"
                "vostfr" !in langs && langs.any { it.startsWith("vf") } -> "vostfr"
                else -> continue
            }
            editions += variants.first().copy(path = "$group/$missing", lang = missing)
        }
        return editions
    }

    /** Pick a concrete published season for a series card (prefer S1 over S2).
     * This only changes the public URL; all matching seasons still load below.
     */
    private fun representative(editions: List<AnimeSamaParser.Edition>): AnimeSamaParser.Edition =
        editions.minWithOrNull(compareBy<AnimeSamaParser.Edition> {
            if (it.season > 0) 0 else 1
        }.thenBy { if (it.season > 0) it.season else Int.MAX_VALUE })
            ?: throw IllegalArgumentException("Éditions vides")

    private val detailsLimit = Semaphore(6)
    private fun preview(banner: String?, film: Boolean): String? {
        if (banner.isNullOrBlank()) return banner
        val uri = runCatching { URI(banner) }.getOrNull() ?: return banner
        if (uri.scheme != "https" || uri.host !in setOf("media.themoviedb.org",
                "image.tmdb.org", "www.themoviedb.org", "themoviedb.org")) return banner
        val file = Regex("""^/t/p/[^/]+/([A-Za-z0-9_-]+[.](?:jpg|png|webp))$""")
            .matchEntire(uri.rawPath ?: return banner)?.groupValues?.get(1) ?: return banner
        val type = if (film) "movie" else "tv"
        val poster = AnimeSamaPosters.byBackdrop["$type/$file"] ?: return banner
        return "https://image.tmdb.org/t/p/w342/$poster"
    }

    private suspend fun editionCards(origin: String, path: String, info: AnimeSamaParser.Work,
                                     fallback: AnimeSamaParser.Card): List<SearchResponse> = coroutineScope {
        val title = info.title.ifBlank { fallback.title }
        val banner = info.poster ?: fallback.poster
        // Explicit links remain visible even if a player page is offline.
        val visible = info.editions.groupBy { it.key() }
            .values.map(::representative)
        val published = visible.map { it.key() }.toSet()
        val missing = candidates(info).filter { it.key() !in published }
            .groupBy { it.key() }
        // Some titles list only VO. Check the language switcher on the
        // published season, without parsing any players or episode scripts.
        val extra = missing.values.map { variants -> async {
            withTimeoutOrNull(3500L) {
                variants.firstOrNull { candidate ->
                    val source = info.editions.first { it.group == candidate.group }
                    val route = "$path/${source.path}"
                    val html = detailsLimit.withPermit {
                        getHtml(origin + route, "$origin$path", route)
                    } ?: return@firstOrNull false
                    val doc = Jsoup.parse(html, "$origin$route/")
                    doc.select("a[href]:not(.hidden):not([hidden]):not([aria-disabled=true])").any { link ->
                        AnimeSamaParser.safeSeason(link.absUrl("href"), path, origin) == candidate.path
                    }
                }
            }
        } }.awaitAll().filterNotNull()
        (visible + extra).map { edition ->
            // Real Anime-Sama URL. An internal ?edition= query is not a site route;
            // it breaks "Ouvrir dans le navigateur" and cannot be loaded directly.
            val url = "$origin$path/${edition.path}"
            val label = edition.display(title)
            val cover = preview(banner, edition.isFilm())
            if (edition.isFilm()) {
                newMovieSearchResponse(label, url, TvType.AnimeMovie) { posterUrl = cover }
            } else {
                newTvSeriesSearchResponse(label, url, TvType.Anime) { posterUrl = cover }
            }
        }
    }

    private suspend fun expand(cards: List<AnimeSamaParser.Card>, origin: String): List<SearchResponse> =
        coroutineScope {
            cards.distinctBy { it.slug }.map { card -> async {
                val path = "/catalogue/${card.slug}"
                val html = detailsLimit.withPermit {
                    withTimeoutOrNull(6000L) { getHtml(origin + path) }
                }
                if (html == null) emptyList<SearchResponse>()
                else editionCards(origin, path, AnimeSamaParser.title(html, origin, path), card)
            } }.awaitAll().flatten()
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val route = if (request.data == "recent") "/" else {
            if (page == 1) "/catalogue/" else "/catalogue/?page=$page"
        }
        if (page > 1 && request.data == "recent") {
            return newHomePageResponse(request, emptyList<SearchResponse>(), false)
        }
        val (origin, html) = requiredPage(route)
        val source = if (request.data == "recent") {
            val doc = Jsoup.parse(html, origin)
            val first = doc.select("h2").firstOrNull { it.text().contains("Derniers épisodes", true) }
            val links = doc.select("h2, a[href*=/catalogue/]")
                .dropWhile { it != first }.drop(1).takeWhile { it.tagName() != "h2" }
            if (links.isEmpty()) html else links.joinToString("") { it.outerHtml() }
        } else html
        val cards = AnimeSamaParser.catalogue(source, origin)
        if (cards.isEmpty()) throw ErrorLoadingException("Catalogue Anime-Sama : aucun titre reconnu")
        val hasNext = request.data != "recent" &&
            (Jsoup.parse(html).select("a[rel=next],a[href*='page=${page + 1}'],a[href*='p=${page + 1}']").isNotEmpty() || cards.size >= 24)
        val results = expand(if (request.data == "recent") cards.take(16) else cards, origin)
        return newHomePageResponse(request, results, hasNext)
    }

    private fun normalize(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("[\\u0300-\\u036f]"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

    /** Sitemap search avoids guessing an unpublished search API. Cache to avoid crawling. */
    private suspend fun allSlugs(origin: String): List<String> {
        val now = System.currentTimeMillis()
        sitemapCache?.takeIf { now - it.first < 3_600_000L }?.let { return it.second }
        val paths = listOf("/sitemap.xml", "/sitemap_index.xml")
        val discovered = linkedSetOf<String>()
        for (path in paths) {
            val xml = getHtml(origin + path) ?: continue
            discovered += AnimeSamaParser.sitemap(xml)
            if (discovered.isNotEmpty()) break
            val nested = Regex("""<loc>\s*(https://[^<\s]+\.xml)\s*</loc>""", RegexOption.IGNORE_CASE)
                .findAll(xml).map { it.groupValues[1] }.filter { runCatching { URI(it).host }.getOrNull() == URI(origin).host }
                .take(6)
            for (url in nested) discovered += AnimeSamaParser.sitemap(getHtml(url).orEmpty())
            if (discovered.isNotEmpty()) break
        }
        val result = discovered.toList()
        if (result.isNotEmpty()) sitemapCache = now to result
        return result
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val origin = resolve()
        val wanted = normalize(query)
        // Exact-title shortcut. A direct slug is cheap and makes searches work
        // even while the public sitemap is temporarily unavailable.
        val directSlug = wanted.replace(' ', '-').takeIf {
            it.length in 4..100 && it.matches(Regex("[a-z0-9-]+"))
        }
        if (directSlug != null) {
            val route = "/catalogue/$directSlug"
            val directHtml = getHtml(origin + route)
            if (directHtml != null) {
                val directInfo = AnimeSamaParser.title(directHtml, origin, route)
                if (directInfo.editions.isNotEmpty()) {
                    return editionCards(origin, route, directInfo,
                        AnimeSamaParser.Card(directSlug, directInfo.title, directInfo.poster))
                }
            }
        }
        val slugs = allSlugs(origin)
        val matching = slugs.filter { normalize(it.replace('-', ' ')).contains(wanted) }.take(30)
        if (matching.isNotEmpty()) {
            val matches = expand(matching.take(14).map { slug ->
                AnimeSamaParser.Card(slug, slug.replace('-', ' '), null)
            }, origin)
            if (matches.isNotEmpty()) return matches
        }
        // If a sitemap is unavailable, the published catalogue still offers a
        // useful restricted search. Never invent results or query a random API.
        val results = linkedMapOf<String, AnimeSamaParser.Card>()
        for (page in 1..5) {
            val route = if (page == 1) "/catalogue/" else "/catalogue/?page=$page"
            val html = getHtml(origin + route) ?: break
            for (card in AnimeSamaParser.catalogue(html, origin)) {
                if (normalize(card.title).contains(wanted) || normalize(card.slug.replace('-', ' ')).contains(wanted))
                    results[card.slug] = card
            }
            if (results.size >= 15) break
        }
        return expand(results.values.take(30), origin)
    }

    private data class Playback(val page: String, val episodeIndex: Int) {
        fun encode(): String = JSONObject().put("page", page).put("episodeIndex", episodeIndex).toString()
        companion object {
            fun decode(raw: String): Playback? = runCatching {
                val json = JSONObject(raw)
                val page = json.getString("page")
                val episode = json.getInt("episodeIndex")
                val slug = page.split('/').getOrNull(2) ?: return@runCatching null
                val work = AnimeSamaParser.workPath("/catalogue/$slug") ?: return@runCatching null
                val season = AnimeSamaParser.safeSeason(page, work, "https://local.invalid") ?: return@runCatching null
                if (page != "$work/$season" || episode < 0) null else Playback(page, episode)
            }.getOrNull()
        }
    }

    private suspend fun readSeason(origin: String, pagePath: String, fresh: Boolean = false): AnimeSamaParser.SeasonPage? {
        val url = origin + pagePath
        val now = System.currentTimeMillis()
        if (!fresh) seasonCache[url]?.takeIf { now - it.at < 120_000L }?.let { return it.value }
        // Preserve the published URL first. On some deployments the trailing
        // slash variant is handled by a different route or a redirect.
        val fetched = getPage(url, "$origin/catalogue/", pagePath)
            ?: getPage("$url/", "$origin/catalogue/", pagePath)
        if (fetched == null) {
            Log.w(TAG, "Saison inaccessible ou redirigée : $pagePath (aucun HTML exploitable)")
            return null
        }
        val html = fetched.html
        val filmPage = pagePath.split('/').drop(3).firstOrNull()
            ?.startsWith("film", ignoreCase = true) == true
        var result = AnimeSamaParser.season(html, singleFilm = filmPage)
        if (!result.hasAvailability && (!result.valid || result.count == 0 ||
                (result.token.isNullOrBlank() && result.players.any { row -> row.any { it.id != null } }))) {
            // Some deployments split the published token and eps arrays across
            // the inline season page and one or more related same-origin scripts.
            // Parse the combined declarations, otherwise a source ID from one
            // script cannot be resolved using the token on the original page.
            val scriptUrls = Jsoup.parse(html, "$url/").select("script[src]")
                .mapNotNull { element -> element.absUrl("src").takeIf(String::isNotBlank) }
                .filter { candidate ->
                    val uri = runCatching { URI(candidate) }.getOrNull()
                    uri?.host == URI(origin).host && uri.scheme == "https" &&
                        Regex("""(?:episodes?|lecteurs?|players?|videos?|saisons?)(?:[-._][^/]*)?\.js$""", RegexOption.IGNORE_CASE)
                            .containsMatchIn(uri.path.orEmpty())
                }.distinct().take(5)
            if (scriptUrls.isNotEmpty()) {
                val combined = StringBuilder(html)
                for (scriptUrl in scriptUrls) {
                    val js = getHtml(scriptUrl, "$url/") ?: continue
                    if (js.length > 500_000) continue
                    combined.append("\n<script>").append(js).append("</script>")
                    val parsed = AnimeSamaParser.season(combined.toString(), singleFilm = filmPage)
                    result = parsed
                    if (parsed.valid && !parsed.token.isNullOrBlank()) break
                }
            }
        }
        if (result.count == 0) {
            Log.w(TAG, "Page de saison sans épisodes reconnus : $pagePath " +
                "tailleHTML=${html.length} epsVars=${Regex("""\beps[0-9]+\s*=""").findAll(html).count()} " +
                "scripts=${Jsoup.parse(html).select("script[src]").size} " +
                "lecteursDéclarés=${result.valid} jetonPrésent=${!result.token.isNullOrBlank()} " +
                "creerListe=${Regex("""\bcreerListe\s*\(""").containsMatchIn(html)} " +
                "languesDispo=${html.contains("languesDispo")}")
            return null
        }
        if (!result.valid) {
            Log.i(TAG, "Saison avec ${result.count} épisodes déclarés, " +
                "mais aucun lecteur disponible dans la réponse HTML : $pagePath; " +
                "jetonPrésent=${!result.token.isNullOrBlank()}")
        }
        seasonCache.entries.filter { now - it.value.at >= 120_000L }.forEach { seasonCache.remove(it.key, it.value) }
        // The CSRF value only works with the cookie set by this exact GET.
        val metadata = result.copy(csrf = null)
        seasonCache[url] = CachedSeason(now, metadata)
        return if (fresh) result.copy(cookies = fetched.cookies) else metadata
    }

    override suspend fun load(url: String): LoadResponse {
        val path = AnimeSamaParser.workForLoad(url) ?: throw ErrorLoadingException("URL Anime-Sama invalide")
        val (origin, html) = requiredPage(path)
        val info = AnimeSamaParser.title(html, origin, path)
        val directEditionPath = AnimeSamaParser.safeSeason(
            URI(url).path.orEmpty(), path, origin,
        )
        // Accept old saved CloudStream cards with ?edition=..., but never publish
        // that internal query again in the search result or LoadResponse URL.
        val legacyKey = URI(url).rawQuery?.split('&')?.firstOrNull { it.startsWith("edition=") }
            ?.substringAfter('=')
        val available = candidates(info)
        val directEdition = directEditionPath?.let { route ->
            available.firstOrNull { it.path == route }
                ?: AnimeSamaParser.editionForPath(route)
        }
        val selectedKey = directEdition?.key() ?: legacyKey
        val editions = (available + listOfNotNull(directEdition))
            .filter { selectedKey == null || it.key() == selectedKey }
            .distinctBy { it.path }
        if (editions.isEmpty()) throw ErrorLoadingException("Édition Anime-Sama introuvable")
        // Film metadata is already known from the catalogue edition. It is a
        // single playable work and must not disappear merely because a player
        // script was unavailable at fiche-loading time. Video links are still
        // resolved lazily by loadLinks(), never invented here.
        val onlyFilmEdition = editions.size == 1 && editions[0].isFilm()
        // Use the requested real season/film URL whenever it was supplied,
        // otherwise the first published, concrete edition URL.
        val published = editions.filter { candidate ->
            info.editions.any { it.path == candidate.path }
        }
        val responseUrl = "$origin$path/${directEditionPath ?: representative(published.ifEmpty { editions }).path}"
        val responseTitle = if (selectedKey == null) info.title else editions.first().display(info.title)
        if (onlyFilmEdition) {
            val edition = editions.single()
            Log.i(TAG, "Film reconnu depuis le catalogue : $path/${edition.path} (résolution des lecteurs différée)")
            return newMovieLoadResponse(
                responseTitle, responseUrl, TvType.AnimeMovie,
                Playback("$path/${edition.path}", 0).encode(),
            ) {
                posterUrl = info.poster
                plot = info.description
                year = info.year
            }
        }
        // Avoid opening dozens of season requests at once for very long anime.
        val seasons = editions.chunked(6).flatMap { batch ->
            coroutineScope {
                batch.map { edition -> async {
                    val pagePath = "$path/${edition.path}"
                    val seasonPage = withTimeoutOrNull(12_000L) { readSeason(origin, pagePath) }
                    seasonPage?.let { edition to it }
                } }.awaitAll()
            }
        }.filterNotNull()
        if (seasons.isEmpty()) {
            Log.w(TAG, "Fiche série sans manifeste : $path, éditions=${editions.map { it.path }}, " +
                "domaine=${URI(origin).host}; aucune liste d'épisodes fiable disponible")
            throw ErrorLoadingException("Anime-Sama : manifestes d'épisodes introuvables dans les saisons")
        }
        val onlyFilm = seasons.all { it.first.isFilm() }
        if (onlyFilm && seasons.size == 1 && seasons.first().second.count == 1) {
            val edition = seasons.first().first
            return newMovieLoadResponse(responseTitle, responseUrl, TvType.AnimeMovie,
                Playback("$path/${edition.path}", 0).encode()) {
                posterUrl = info.poster
                plot = info.description
                year = info.year
            }
        }
        val episodes = seasons.flatMap { (edition, seasonPage) ->
            seasonPage.players.mapIndexedNotNull { episodeIndex, _ ->
                // Show only episodes which have explicitly declared sources,
                // or an episode tile published by the season page. Missing
                // tokens must not make an otherwise valid episode disappear.
                if (!seasonPage.showEpisode(episodeIndex)) return@mapIndexedNotNull null
                val file = edition.isFilm()
                val number = seasonPage.episodeNumber(episodeIndex)
                val label = when {
                    file -> "${edition.name} · ${edition.lang.uppercase()}"
                    else -> "Épisode $number · ${edition.lang.uppercase()} · ${edition.name}"
                }
                newEpisode(Playback("$path/${edition.path}", episodeIndex).encode()) {
                    name = label
                    season = edition.season
                    episode = number
                }
            }
        }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }, { it.name ?: "" }))
        if (episodes.isEmpty()) throw ErrorLoadingException("Anime-Sama : aucun épisode déclaré dans les saisons accessibles")
        Log.i(TAG, "Fiche ${path.substringAfterLast('/')} : ${seasons.size} éditions, ${episodes.size} épisodes")
        return newTvSeriesLoadResponse(responseTitle, responseUrl, TvType.Anime, episodes) {
            posterUrl = info.poster
            plot = info.description
            year = info.year
        }
    }

    private fun mediaType(url: String): ExtractorLinkType? {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return when {
            path.endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
            path.endsWith(".mp4", true) || path.endsWith(".mkv", true) || path.endsWith(".webm", true) -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private suspend fun linkFromPage(origin: String, pagePath: String, token: String, id: String): String? {
        if (!id.matches(Regex("[0-9]{1,14}"))) return null
        val j = URLEncoder.encode(token, "UTF-8")
        val url = "$origin/api/lien.php?j=$j&l=$id"
        val headers = AnimeSamaDomainResolver.HEADERS + mapOf(
            "Accept" to "*/*",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
        )
        return try {
            val result = app.get(url, referer = origin + pagePath, headers = headers, timeout = 10L, cacheTime = 0)
            if (result.code == 429) return RATE_LIMIT
            val obj = runCatching { JSONObject(result.text) }.getOrNull()
            if (obj == null) {
                Log.w(TAG, "Réponse de /api/lien.php non JSON : HTTP ${result.code}")
                return null
            }
            when (obj.optString("erreur")) {
                "absent" -> return null
                "trop" -> { Log.w(TAG, "Quota du site atteint : aucun nouvel essai automatique"); return RATE_LIMIT }
                "jeton", "expire" -> { Log.w(TAG, "Jeton de saison expiré"); return TOKEN_EXPIRED }
                "origine" -> { Log.w(TAG, "Site : origine de lecteur refusée"); return null }
            }
            obj.optString("u").takeIf { it.startsWith("https://") || it.startsWith("http://") }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Lien joueur indisponible (${error.javaClass.simpleName})")
            null
        }
    }

    private suspend fun emitSource(
        source: String, label: String, referer: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val uri = runCatching { URI(source) }.getOrNull() ?: return false
        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) return false
        val directType = mediaType(source)
        if (directType != null) {
            callback(newExtractorLink(
                source = this.name,
                name = "Anime-Sama · $label",
                url = source,
                type = directType,
            ) {
                this.referer = referer
                quality = getQualityFromName(label)
                headers = AnimeSamaDomainResolver.HEADERS
            })
            return true
        }
        val emitted = AtomicBoolean(false)
        return withTimeoutOrNull(9_000L) {
            try {
                loadExtractor(source, referer, subtitleCallback) { extracted ->
                    emitted.set(true)
                    callback(extracted)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Extracteur $label indisponible (${error.javaClass.simpleName})")
            }
            emitted.get()
        } ?: emitted.get()
    }

    private suspend fun emitSigned(
        rank: Int, source: AnimeSamaPlayer.Source,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val label = "Lecteur $rank"
        val type = when (source.type) {
            AnimeSamaPlayer.Type.EMBED ->
                return emitSource(source.url, label, source.referer, subtitleCallback, callback)
            AnimeSamaPlayer.Type.HLS -> ExtractorLinkType.M3U8
            AnimeSamaPlayer.Type.MP4 -> ExtractorLinkType.VIDEO
        }
        // The site's /player/media URLs have no extension. Use the format
        // returned by the player and keep its HTTP context for the stream.
        callback(newExtractorLink(this.name, "Anime-Sama · $label", source.url, type) {
            referer = source.referer
            headers = source.headers
        })
        for (track in source.subtitles) {
            subtitleCallback(newSubtitleFile(track.language, track.url) {
                if (URI(track.url).rawAuthority == URI(source.url).rawAuthority) {
                    headers = source.headers + ("Referer" to source.referer)
                }
            })
        }
        return true
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val playback = Playback.decode(data) ?: return false
        var origin = resolve()
        var initial = readSeason(origin, playback.page, fresh = true)
        if (initial == null && getHtml("$origin/")?.contains("catalogue", true) != true) {
            origin = resolve(origin)
            initial = readSeason(origin, playback.page, fresh = true)
        }
        var page = initial ?: run {
            Log.w(TAG, "Lecture : page de saison introuvable ${playback.page}")
            return false
        }
        if (page.players.getOrNull(playback.episodeIndex)?.any { it.signed } == true) {
            for (attempt in 0..1) {
                val player = AnimeSamaPlayer(app, origin, playback.page, page)
                when (player.play(playback.episodeIndex) { rank, source ->
                    emitSigned(rank, source, subtitleCallback, callback)
                }) {
                    AnimeSamaPlayer.Result.PLAYED -> return true
                    AnimeSamaPlayer.Result.LIMITED -> {
                        Log.w(TAG, "Quota de lecture atteint, arrêt des essais")
                        return false
                    }
                    AnimeSamaPlayer.Result.EXPIRED -> {
                        if (attempt != 0) break
                        page = readSeason(origin, playback.page, fresh = true) ?: return false
                    }
                    AnimeSamaPlayer.Result.UNAVAILABLE -> break
                }
            }
            // Mixed manifests can still contain direct URLs or old lien: IDs.
            if (page.players.getOrNull(playback.episodeIndex).orEmpty().none { it.usable(page.token) }) {
                Log.w(TAG, "Aucun lecteur disponible pour ${playback.page} épisode=${page.episodeNumber(playback.episodeIndex)}")
                return false
            }
        }
        val referer = origin + playback.page + "/"
        Log.i(TAG, "Lecture ${playback.page} épisode=${playback.episodeIndex + 1}: " +
            "total=${page.count} lecteurs=${page.players.getOrNull(playback.episodeIndex)?.size ?: 0} " +
            "jetonPrésent=${!page.token.isNullOrBlank()}")
        val links = linkedMapOf<String, Int>()
        var refreshed = false
        var limited = false
        // Resolve IDs in order, respecting quotas. Restart from the new manifest once.
        restart@ while (true) {
            val row = page.players.getOrNull(playback.episodeIndex).orEmpty()
            for (player in row) {
                if (!player.usable(page.token) || player.rank in links.values) continue
                val url = player.url ?: run {
                    if (limited) null else player.id?.let { id ->
                        page.token?.let { token -> linkFromPage(origin, playback.page + "/", token, id) }
                    }
                } ?: continue
                when (url) {
                    RATE_LIMIT -> limited = true
                    TOKEN_EXPIRED -> if (!refreshed) {
                        refreshed = true
                        page = readSeason(origin, playback.page, fresh = true) ?: break@restart
                        continue@restart
                    } else limited = true
                    else -> links.putIfAbsent(url, player.rank)
                }
            }
            break
        }
        if (links.isEmpty()) {
            Log.w(TAG, "Aucun lien joueur résolu pour ${playback.page} " +
                "épisode=${playback.episodeIndex + 1} (ne pas confondre avec une fiche vide)")
        }
        val safeCallback: (ExtractorLink) -> Unit = { synchronized(callback) { callback(it) } }
        val safeSubtitle: (SubtitleFile) -> Unit = { synchronized(subtitleCallback) { subtitleCallback(it) } }
        var found = false
        for (batch in links.entries.chunked(3)) {
            val results = coroutineScope {
                batch.map { (url, rank) -> async {
                    val label = if (rank == 1) "Lecteur 1" else "Secours $rank"
                    emitSource(url, label, referer, safeSubtitle, safeCallback)
                } }.awaitAll()
            }
            if (results.any { it }) found = true
        }
        if (!found && links.isNotEmpty()) {
            Log.w(TAG, "${links.size} adresses reçues mais aucun extracteur CloudStream compatible")
        }
        return found
    }

    private companion object {
        const val TAG = "AnimeSamaProvider"
        const val TOKEN_EXPIRED = "@token-expired"
        const val RATE_LIMIT = "@rate-limited"
    }
}
