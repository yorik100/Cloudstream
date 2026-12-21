package com.animesama.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SeasonData
import com.animesama.cloudstream.AnimeSamaParser.Edition
import com.animesama.cloudstream.AnimeSamaParser.Kind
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
import com.lagradost.cloudstream3.extractors.Voe
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import java.util.concurrent.CopyOnWriteArrayList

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
    private val sourceSessions = AnimeSamaSourceSessions<Playback, ExtractorLink, SubtitleFile>()
    // All candidates are buffered until the search finishes; sending the first
    // link early makes some hosts auto-play before remaining readers resolve.
    // Keep the worker independent of a host-side premature cancellation.
    private val sourceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class CachedSeason(val at: Long, val value: AnimeSamaParser.SeasonPage)
    private val seasonCache = ConcurrentHashMap<String, CachedSeason>()
    private var sitemapCache: Pair<Long, List<String>>? = null
    // A named spin-off can share its parent's slug and be absent from the sitemap.
    // Keep only public cards discovered in this session, never playback data.
    private val namedCards = linkedMapOf<String, Pair<Set<String>, SearchResponse>>()

    internal suspend fun prepareDomain() {
        runCatching { resolve() }.onFailure { Log.w(TAG, "Résolution initiale impossible") }
    }

    private suspend fun resolve(failed: String? = null): String {
        val current = domain.resolve(failed)
        if (current != mainUrl) {
            sitemapCache = null
            synchronized(namedCards) { namedCards.clear() }
        }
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

    private val detailsLimit = Semaphore(6)
    private val homeLocks = Array(64) { Mutex() }
    private val homeRequests = Semaphore(6)
    private data class HomeCards(val at: Long, val cards: List<SearchResponse>)
    private val homeCards = linkedMapOf<String, HomeCards>()
    private val homeTtl = 30 * 60_000L

    // Language discovery needs only the season HTML, not player scripts.
    private suspend fun homeSeason(origin: String, path: String): AnimeSamaParser.SeasonPage? {
        val html = homeRequests.withPermit { getHtml(origin + path, "$origin/catalogue/", path) } ?: return null
        val parsed = AnimeSamaParser.season(html, singleFilm = path.split('/').getOrNull(3)?.startsWith("film", true) == true)
        return AnimeSamaParser.withPageDetails(parsed, html, origin, path)
    }

    private suspend fun expandHome(cards: List<AnimeSamaParser.Card>, origin: String): List<SearchResponse> = coroutineScope {
        cards.distinctBy { it.slug }.map { card -> async {
            val key = "$origin/catalogue/${card.slug}"
            homeLocks[(key.hashCode() and Int.MAX_VALUE) % homeLocks.size].withLock {
                val cached = synchronized(homeCards) { homeCards[key] }
                if (cached != null && System.currentTimeMillis() - cached.at < homeTtl) cached.cards
                else {
                    val html = homeRequests.withPermit { withTimeoutOrNull(6000L) { getHtml(key) } }
                    if (html == null) cached?.cards.orEmpty()
                    else {
                        val result = editionCards(origin, "/catalogue/${card.slug}", AnimeSamaParser.title(html, origin, "/catalogue/${card.slug}"), card, home = true)
                        if (result.isNotEmpty()) synchronized(homeCards) {
                            homeCards[key] = HomeCards(System.currentTimeMillis(), result)
                            if (homeCards.size > 1000) homeCards.remove(homeCards.keys.first())
                        }
                        result.ifEmpty { cached?.cards.orEmpty() }
                    }
                }
            }
        } }.awaitAll().flatten()
    }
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

    private fun cachedSeason(origin: String, path: String, edition: Edition) =
        seasonCache["$origin$path/${edition.path}"]?.takeIf {
            System.currentTimeMillis() - it.at < 120_000L
        }?.value

    private suspend fun cardsFor(
        origin: String, path: String, title: String, banner: String?, editions: List<Edition>,
    ): List<SearchResponse> = AnimeSamaCatalog.cards(editions).map { edition ->
        val group = AnimeSamaCatalog.select(editions, edition.cardLang)
        val url = "$origin$path/${edition.path}"
        val count = cachedSeason(origin, path, edition)?.count
            ?: editions.firstNotNullOfOrNull { other ->
                if (other.group == edition.group) cachedSeason(origin, path, other)?.count else null
            }
        val movie = AnimeSamaCatalog.isSingleMovie(group, count)
        val label = AnimeSamaCatalog.display(title, edition)
        val cover = preview(banner, movie)
        val card: SearchResponse = if (movie) {
            newMovieSearchResponse(label, url, TvType.AnimeMovie) { posterUrl = cover }
        } else {
            newTvSeriesSearchResponse(label, url, TvType.Anime) { posterUrl = cover }
        }
        // A search for a known spin-off should open the same language card
        // as a search for the parent title, even if several aliases match.
        val aliases = group.filter { it.kind != Kind.SERIES }.map { normalize(it.name) }
            .filter { it.length >= 6 && it != normalize(title) }.toSet()
        if (aliases.isNotEmpty()) synchronized(namedCards) {
            val id = "$path/${edition.cardLang}"
            namedCards[id] = aliases to card
            if (namedCards.size > 256) namedCards.remove(namedCards.keys.first())
        }
        card
    }

    private suspend fun editionCards(origin: String, path: String, info: AnimeSamaParser.Work,
                                     fallback: AnimeSamaParser.Card, home: Boolean = false): List<SearchResponse> = coroutineScope {
        val published = info.editions
        val explicit = published.map { it.discoveryKey() }.toSet()
        val missing = AnimeSamaCatalog.candidates(published).filter { it.discoveryKey() !in explicit }
            .groupBy { it.discoveryKey() }
        val inspections = mutableMapOf<String, AnimeSamaParser.SeasonPage?>()
        val inspectionLock = Mutex()
        suspend fun inspect(edition: Edition): AnimeSamaParser.SeasonPage? {
            if (!home) return readSeason(origin, "$path/${edition.path}")
            return inspectionLock.withLock {
                if (!inspections.containsKey(edition.path)) inspections[edition.path] = homeSeason(origin, "$path/${edition.path}")
                inspections[edition.path]
            }
        }
        // Check the switch for each distinct title, with one time budget per
        // group (not per season). Start it only after waiting for a free slot.
        val extra = missing.values.map { variants -> async {
            detailsLimit.withPermit {
                withTimeoutOrNull(8_000L) {
                    variants.sortedBy { it.season }.firstOrNull { candidate ->
                        val source = published.first { it.group == candidate.group }
                        val page = inspect(source)
                        if (page != null) candidate.path in page.linkedEditions
                        else source.kind != Kind.SERIES && inspect(candidate)?.valid == true
                    }
                }
            }
        } }
        // When both languages are already published, still distinguish a
        // single film from a list of films on the same page.
        val knownGroups = missing.values.flatten().map { it.group }.toSet()
        published.filter { !home && it.group !in knownGroups && it.kind in setOf(Kind.FILM, Kind.NAMED) }
            .distinctBy { it.group }.map { edition -> async {
                detailsLimit.withPermit { withTimeoutOrNull(8_000L) { inspect(edition) } }
            } }.awaitAll()
        cardsFor(origin, path, info.title.ifBlank { fallback.title }, info.poster ?: fallback.poster,
            published + extra.awaitAll().filterNotNull())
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
        val results = expandHome(if (request.data == "recent") cards.take(16) else cards, origin)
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
        val work = AnimeSamaParser.workForLoad(query.trim())
        val wanted = normalize(work?.substringAfterLast('/') ?: query)
        if (wanted.isBlank()) return emptyList()
        if (work == null) {
            val known = synchronized(namedCards) {
                namedCards.values.filter { wanted in it.first }.map { it.second }
            }
            if (known.isNotEmpty()) return known
        }
        // Exact-title shortcut. A direct slug is cheap and makes searches work
        // even while the public sitemap is temporarily unavailable.
        val directSlug = work?.substringAfterLast('/') ?: wanted.replace(' ', '-').takeIf {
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
        // An available reader 1 does NOT prove that the season HTML contains
        // readers 2/3. On some published seasons the remaining epsN arrays are
        // provided by a separate same-origin script. v17 skipped these scripts
        // as soon as the inline HTML exposed one valid reader.
        // A season can publish eps2/eps3 in a JS file with an unrelated name
        // (e.g. a hashed /assets file). Do not rely on filename keywords.
        // Same-origin HTTPS scripts only; no third-party, inline or dynamic JS.
        val scriptUrls = AnimeSamaParser.seasonScriptUrls(html, origin, pagePath)
        ASDebug.log("SEASON html=${html.length} scripts=${scriptUrls.size} episodes=${result.count} ranks=${result.players.flatten().map { it.rank }.distinct()}")
        if (scriptUrls.isNotEmpty()) {
            // Fetch in parallel with a small limit: a slow auxiliary script
            // must not consume the entire 60-second reader resolution budget.
            val scriptBodies = coroutineScope {
                val slots = Semaphore(4)
                scriptUrls.map { scriptUrl ->
                    async {
                        slots.withPermit {
                            withTimeoutOrNull(6_000L) { getHtml(scriptUrl, "$url/") }
                        }
                    }
                }.awaitAll()
            }
            val combined = StringBuilder(html)
            var addedScripts = 0
            for (js in scriptBodies) {
                if (js == null || js.length > 500_000 ||
                    !Regex("""\beps\d+\s*=""").containsMatchIn(js) &&
                    !js.contains("epsJeton") && !js.contains("__EPISODE_NUMBERS")) continue
                combined.append("\n<script>").append(js).append("</script>")
                addedScripts++
            }
            if (addedScripts > 0) {
                val parsed = AnimeSamaParser.season(combined.toString(), singleFilm = filmPage)
                // Prefer the combined page only when it keeps all existing
                // episode slots and actually adds declared reader slots.
                // Never let an unrelated script replace the season list.
                val before = result.players.sumOf { row -> row.map { it.rank }.distinct().size }
                val after = parsed.players.sumOf { row -> row.map { it.rank }.distinct().size }
                if (parsed.count >= result.count && (after > before ||
                        !result.valid && parsed.valid || result.token.isNullOrBlank() && !parsed.token.isNullOrBlank())) {
                    result = parsed
                }
                Log.i(TAG, "Scripts saison examinés=$addedScripts lecteursDéclarésAvant=$before " +
                    "lecteursDéclarésAprès=$after")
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
        result = AnimeSamaParser.withPageDetails(result, html, origin, pagePath)
        val metadata = result.copy(csrf = null, token = null)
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
        val available = AnimeSamaCatalog.candidates(info.editions)
        val directEdition = directEditionPath?.let { route ->
            available.firstOrNull { it.path == route } ?: AnimeSamaParser.editionForPath(route)
        }
        val selectedLang = directEdition?.cardLang ?: legacyKey?.let { AnimeSamaCatalog.language(it) }
        val editions = AnimeSamaCatalog.select(available + listOfNotNull(directEdition), selectedLang)
        if (editions.isEmpty()) throw ErrorLoadingException("Édition Anime-Sama introuvable")

        // Avoid opening dozens of season requests at once for very long anime.
        val seasons = editions.chunked(6).flatMap { batch ->
            coroutineScope {
                batch.map { edition -> async {
                    val pagePath = "$path/${edition.path}"
                    val seasonPage = withTimeoutOrNull(12_000L) { readSeason(origin, pagePath) }
                    seasonPage?.takeIf { page -> page.players.indices.any(page::showEpisode) }
                        ?.let { edition to it }
                } }.awaitAll()
            }
        }.filterNotNull()
        if (seasons.isEmpty()) {
            Log.w(TAG, "Fiche série sans manifeste : $path, éditions=${editions.map { it.path }}, " +
                "domaine=${URI(origin).host}; aucune liste d'épisodes fiable disponible")
            throw ErrorLoadingException("Anime-Sama : manifestes d'épisodes introuvables dans les saisons")
        }
        val loaded = seasons.map { it.first }
        // Canonicalize old saved film, OAV and spin-off URLs to the same
        // language card, while keeping playback paths on the original pages.
        val selected = AnimeSamaCatalog.cards(loaded).first()
        val responseUrl = if (selectedLang == null) origin + path else "$origin$path/${selected.path}"
        val responseTitle = if (selectedLang == null) info.title else AnimeSamaCatalog.display(info.title, selected)
        val confirmed = info.editions.map { it.path }.toMutableSet()
        for (edition in available) {
            val page = cachedSeason(origin, path, edition) ?: continue
            if (page.valid) confirmed += edition.path
            confirmed += page.linkedEditions
        }
        val related = cardsFor(origin, path, info.title, info.poster, available.filter {
            it.path in confirmed && it.cardLang != selectedLang
        })
        // A single film *route* may actually contain many numbered films.
        // Decide from the manifest before choosing CloudStream's response type.
        val single = seasons.singleOrNull()
        if (single != null && AnimeSamaCatalog.isSingleMovie(loaded, single.second.count) && single.second.showEpisode(0)) {
            return newMovieLoadResponse(responseTitle, responseUrl, TvType.AnimeMovie,
                Playback("$path/${single.first.path}", 0).encode()) {
                posterUrl = info.poster
                plot = info.description
                year = info.year
                recommendations = related
            }
        }

        val numbers = AnimeSamaCatalog.seasonNumbers(editions)
        val labels = seasons.sortedBy { numbers.getValue(it.first.path) }.map { (edition, page) ->
            val label = AnimeSamaCatalog.caption(edition, page.count)
            SeasonData(numbers.getValue(edition.path), "$label · ${edition.lang.uppercase()}", null)
        }
        val episodes = seasons.flatMap { (edition, page) ->
            page.players.indices.mapNotNull { index ->
                if (!page.showEpisode(index)) return@mapNotNull null
                // Keep the original index, even when some VF entries have no sources.
                newEpisode(Playback("$path/${edition.path}", index).encode()) {
                    name = AnimeSamaCatalog.itemLabel(edition, page, index)
                    season = numbers.getValue(edition.path)
                    episode = page.episodeNumber(index)
                }
            }
        }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }, { it.name ?: "" }))
        if (episodes.isEmpty()) throw ErrorLoadingException("Anime-Sama : aucun épisode déclaré dans les saisons accessibles")
        Log.i(TAG, "Fiche ${path.substringAfterLast('/')} : ${seasons.size} éditions, ${episodes.size} épisodes")
        return newTvSeriesLoadResponse(responseTitle, responseUrl, TvType.Anime, episodes) {
            posterUrl = info.poster
            plot = info.description
            year = info.year
            seasonNames = labels
            recommendations = related
        }
    }

    private fun mediaType(url: String): ExtractorLinkType? {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return when {
            path.endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
            path.endsWith(".mpd", true) -> ExtractorLinkType.DASH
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
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Boolean,
    ): Boolean {
        val uri = runCatching { URI(source) }.getOrNull() ?: return false
        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) return false
        val directType = mediaType(source)
        // Keep Ansembed's existing fast path: it is a separate, known player
        // family and does not need a VOE metadata probe before HLS fallback.
        val isAnsembed = uri.host == "ansembed.net" || uri.host.endsWith(".ansembed.net")
        val isSendvid = AnimeSamaSendvidFallback.isSendvid(uri.host)
        ASDebug.log("EXTRACT $label host=${uri.host} direct=$directType")
        val links = CopyOnWriteArrayList<ExtractorLink>()
        val tracks = CopyOnWriteArrayList<SubtitleFile>()
        if (directType != null) {
            links.add(newExtractorLink(this.name, "Anime-Sama · $label", source, directType) {
                this.referer = referer
                quality = getQualityFromName(label)
                headers = AnimeSamaDomainResolver.HEADERS
            })
        } else {
            // Native CloudStream extraction is always the primary path for all
            // three readers. A successful dispatch is NOT proof of a link:
            // loadExtractor can return true without calling the callback.
            withTimeoutOrNull(20_000L) {
                try {
                    val routed = loadExtractor(source, referer,
                        subtitleCallback = { tracks.add(it) }) { links.add(it) }
                    ASDebug.log("NATIVE $label routed=$routed candidates=${links.size} host=${uri.host}")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ASDebug.log("NATIVE $label error=${error.javaClass.simpleName}")
                    Log.w(TAG, "Extracteur $label indisponible (${error.javaClass.simpleName})")
                }
            } ?: ASDebug.log("NATIVE $label timeout=20000ms host=${uri.host}")

            // CloudStream's built-in Sendvid extractor currently only handles
            // og:video:secure_url when it is HLS. HTML5 video/source tags and
            // direct MP4 metadata are invisible to it. Preserve native first;
            // only inspect the official Sendvid page if it returned no link.
            if (links.isEmpty() && isSendvid) {
                val attemptedPages = linkedSetOf(source)
                AnimeSamaSendvidFallback.embedPage(source)?.let(attemptedPages::add)
                withTimeoutOrNull(15_000L) {
                    for (playerUrl in attemptedPages) {
                        try {
                            val page = app.get(playerUrl,
                                referer = if (playerUrl == source) referer else source,
                                headers = AnimeSamaDomainResolver.HEADERS,
                                cacheTime = 0, timeout = 7L)
                            val candidates = AnimeSamaSendvidFallback.parse(page.text, page.url)
                            ASDebug.log("SENDVID HTML5 $label code=${page.code} " +
                                "pageHost=${ASDebug.host(page.url)} candidates=${candidates.size}")
                            val mediaOrigin = URI(page.url).let { "${it.scheme}://${it.rawAuthority}" }
                            for (candidate in candidates) {
                                links.add(newExtractorLink(this@AnimeSamaProvider.name,
                                    "Anime-Sama · $label · Sendvid HTML5", candidate.url,
                                    if (candidate.format == AnimeSamaSendvidFallback.Format.HLS)
                                        ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                                    this.referer = page.url
                                    headers = AnimeSamaDomainResolver.HEADERS + ("Origin" to mediaOrigin)
                                })
                            }
                            if (links.isNotEmpty()) break
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            ASDebug.log("SENDVID HTML5 ERROR $label " +
                                "host=${ASDebug.host(playerUrl)} error=${error.javaClass.simpleName}")
                        }
                    }
                } ?: ASDebug.log("SENDVID HTML5 TIMEOUT $label")
            }

            // The URL comes from Anime-Sama's own player API. VOE rotates its
            // domains, sometimes through several HTTP 302s. Never identify
            // VOE by hostname: try the *native* Voe extractor on /e/<id>
            // URLs, or on pages whose metadata identifies VOE. An /e/ URL is
            // only a candidate, not proof: native Voe must produce a stream.
            if (links.isEmpty() && uri.scheme.equals("https", true) && !isAnsembed && !isSendvid) {
                val playerShape = AnimeSamaNativeVoeRouting.isVoeEmbedCandidate(source)
                var pageEvidence = false
                if (!playerShape) {
                    withTimeoutOrNull(7_000L) {
                        try {
                            // app.get follows the usual HTTP redirects; we
                            // inspect the destination's metadata, not its host.
                            val page = app.get(source, referer = referer,
                                cacheTime = 0, timeout = 6L)
                            pageEvidence = AnimeSamaNativeVoeRouting.isVoePage(page.text)
                            ASDebug.log("VOE IDENTIFY $label code=${page.code} " +
                                "finalHost=${ASDebug.host(page.url)} metadata=$pageEvidence")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            ASDebug.log("VOE IDENTIFY $label error=${error.javaClass.simpleName}")
                        }
                    } ?: ASDebug.log("VOE IDENTIFY $label timeout=7000ms")
                }
                if (playerShape || pageEvidence) {
                    ASDebug.log("VOE NATIVE TRY $label evidence=${if (playerShape) "embed-path" else "page-metadata"} " +
                        "host=${uri.host}")
                    withTimeoutOrNull(20_000L) {
                        try {
                            // Use CloudStream's Voe class *unchanged*: its
                            // own redirect handling, F7 decoding and stream
                            // Origin/Referer behavior apply to every alias.
                            Voe().getUrl(source, referer,
                                subtitleCallback = { tracks.add(it) }) { links.add(it) }
                            ASDebug.log("VOE NATIVE RESULT $label " +
                                "candidates=${links.size} host=${uri.host}")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            ASDebug.log("VOE NATIVE ERROR $label error=${error.javaClass.simpleName}")
                        }
                    } ?: ASDebug.log("VOE NATIVE TIMEOUT $label timeout=20000ms")
                }
            }
        }
        if (directType == null && links.isEmpty() && isAnsembed) {
            try {
                val response = app.get(source, referer = referer,
                    headers = AnimeSamaDomainResolver.HEADERS, cacheTime = 0, timeout = 8L)
                ASDebug.log("ANSEMBED HTTP code=${response.code} length=${response.text.length}")
                val embedOrigin = "${uri.scheme}://${uri.rawAuthority}"
                val candidates = Regex("""(?:["']?file["']?)\s*:\s*["']([^"']+)["']""")
                    .findAll(response.text).mapNotNull { match ->
                        val raw = match.groupValues[1].replace("\\/", "/")
                        runCatching { uri.resolve(raw) }.getOrNull()?.takeIf {
                            it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null &&
                                it.path.endsWith(".m3u8", true)
                        }?.toString()
                    }.distinct().toList()
                ASDebug.log("ANSEMBED HLS candidates=${candidates.size}")
                for (url in candidates) {
                    links.add(newExtractorLink(this.name, "Anime-Sama · $label", url, ExtractorLinkType.M3U8) {
                        this.referer = "$embedOrigin/"
                        headers = AnimeSamaDomainResolver.HEADERS + ("Origin" to embedOrigin)
                    })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ASDebug.log("ANSEMBED ERROR ${error.javaClass.simpleName}")
            }
        }
        ASDebug.log("EXTRACT END $label candidates=${links.size}")
        val verified = mutableListOf<ExtractorLink>()
        for (link in links.distinctBy { Triple(it.url, it.type, it.referer) }) {
            val format = when (link.type) {
                ExtractorLinkType.M3U8 -> AnimeSamaMedia.Format.HLS
                ExtractorLinkType.DASH -> AnimeSamaMedia.Format.DASH
                ExtractorLinkType.VIDEO -> AnimeSamaMedia.Format.VIDEO
                else -> continue
            }
            val mediaStatus = AnimeSamaMedia.check(app, link.url, link.referer, link.headers, format)
            ASDebug.log("VALIDATION $label type=${link.type} status=$mediaStatus")
            if (mediaStatus == AnimeSamaMedia.Status.LIMITED) {
                Log.i(TAG, "Validation $label : ${uri.host} média=${link.type} statut=$mediaStatus")
                continue
            }
            if (mediaStatus != AnimeSamaMedia.Status.VALID) Log.i(TAG, "Validation non concluante $label : $mediaStatus, candidat extracteur conservé")
            verified.add(link)
        }
        // Rank only candidates belonging to this reader. Reject confirmed
        // silent renditions and prefer HLS when audio evidence is comparable.
        var emitted = false
        val ranked = NativeAudioSelection.ranked(verified)
        // With progressive links, subtitles must reach the host before the
        // first video callback (which may trigger immediate playback).
        if (ranked.isNotEmpty()) tracks.forEach(subtitleCallback)
        for (link in ranked) {
            // Preserve specialized link classes. Standard extractor links can
            // also show the reader number and whether this is the backup.
            val accepted = if (directType != null || link.javaClass != ExtractorLink::class.java) {
                callback(link)
            } else {
                callback(newExtractorLink(link.source, "Anime-Sama · $label · ${link.name}", link.url, link.type) {
                    this.referer = link.referer
                    headers = link.headers
                    quality = link.quality
                    extractorData = link.extractorData
                    audioTracks = link.audioTracks
                })
            }
            if (accepted) {
                emitted = true
                break // One working source per published reader.
            }
        }
        if (!emitted) Log.i(TAG, "Aucun lien exploitable $label : hébergeur=${uri.host} " +
            "candidatsExtracteur=${links.size} typeDirect=${directType != null}")
        return emitted
    }

    private suspend fun emitSigned(
        rank: Int, source: AnimeSamaPlayer.Source, label: String,
        subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Boolean,
    ): Boolean {
        // Keep the upstream raw rank for signing and de-duplication, while
        // the source label follows the visible ordinal in the episode UI.
        ASDebug.log("SIGNED EMIT rank=$rank type=${source.type} backup=${source.backup} host=${ASDebug.host(source.url)}")
        val type = when (source.type) {
            AnimeSamaPlayer.Type.EMBED ->
                return emitSource(source.url, label, source.referer, subtitleCallback, callback)
            AnimeSamaPlayer.Type.HLS -> ExtractorLinkType.M3U8
            AnimeSamaPlayer.Type.MP4 -> ExtractorLinkType.VIDEO
        }
        // The site's /player/media URLs have no extension. Use the format
        // returned by the player and keep its HTTP context for the stream.
        val nativeLink = newExtractorLink(this.name, "Anime-Sama · $label", source.url, type) {
            referer = source.referer
            headers = source.headers
        }
        // Signed direct media must follow the same audio rules as extracted
        // embeds. If it is provably silent, let this reader try its fallback.
        val selected = NativeAudioSelection.best(listOf(nativeLink)) ?: run { ASDebug.log("AUDIO REJECT rank=$rank"); return false }
        for (track in source.subtitles) {
            subtitleCallback(newSubtitleFile(track.language, track.url) {
                if (URI(track.url).rawAuthority == URI(source.url).rawAuthority) {
                    headers = source.headers + ("Referer" to source.referer)
                }
            })
        }
        val accepted = callback(selected)
        ASDebug.log("SIGNED CALLBACK rank=$rank accepted=$accepted")
        return accepted
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        ASDebug.log("LOAD LINKS v30 casting=$isCasting")
        val playback = Playback.decode(data) ?: run { ASDebug.log("DECODE FAILED"); return false }
        val (session, created) = sourceSessions.begin(playback, callback, subtitleCallback)
        ASDebug.log("SESSION created=$created episode=${playback.episodeIndex + 1} ranks=${session.acceptedRanks()}")
        if (created) {
            val worker = sourceScope.launch {
                try {
                    withTimeout(150_000L) { loadEpisodeLinks(playback, session) }
                } catch (e: CancellationException) {
                    ASDebug.log("WORKER CANCEL ${e.javaClass.simpleName}")
                    // Time limit / player closed: any validated links were already delivered.
                } catch (error: Exception) {
                    Log.w(TAG, "Résolution des autres lecteurs interrompue (${error.javaClass.simpleName})")
                } finally {
                    ASDebug.log("WORKER FINISH ranks=${session.acceptedRanks()}")
                    session.finish()
                    Log.i(TAG, "Recherche complète, sources transmises au fil de l'eau : ${session.acceptedRanks().size} lecteurs")
                }
            }
            session.start(worker)
        }
        // Keep loadLinks alive while the independent worker searches the other
        // readers, but deliver each validated reader immediately in publish().
        // Returning before the first callback can make some hosts treat the
        // episode as empty. A cancelled host request cannot stop the worker.
        session.worker?.join()
        ASDebug.log("LOAD LINKS END ranks=${session.acceptedRanks()}")
        return session.hasSources()
    }

    private suspend fun loadEpisodeLinks(
        playback: Playback, session: AnimeSamaSourceSessions<Playback, ExtractorLink, SubtitleFile>.Session,
    ): Boolean = coroutineScope {
        var origin = resolve()
        var initial = readSeason(origin, playback.page, fresh = true)
        if (initial == null && getHtml("$origin/")?.contains("catalogue", true) != true) {
            origin = resolve(origin)
            initial = readSeason(origin, playback.page, fresh = true)
        }
        var page = initial ?: run {
            Log.w(TAG, "Lecture : page de saison introuvable ${playback.page}")
            return@coroutineScope false
        }
        val declared = page.players.getOrNull(playback.episodeIndex).orEmpty()
        // Example: upstream exposes eps1,eps2,eps3,eps5. The fourth visible
        // reader is still raw rank 5 for signing, but should be named Lecteur 4.
        val visibleRanks = declared.filterNot { it.removed }.map { it.rank }.distinct().sorted()
        val displayByRank = visibleRanks.mapIndexed { index, rank -> rank to index + 1 }.toMap()
        fun displayLabel(rawRank: Int): String = "Lecteur ${displayByRank[rawRank] ?: rawRank}"
        ASDebug.log("DISPLAY RANKS " + displayByRank.entries.joinToString { "${it.key}->${it.value}" })
        ASDebug.log("DISCOVERY episode=${playback.episodeIndex + 1} readers=${declared.map { "${it.rank}:signed=${it.signed}:removed=${it.removed}:id=${it.id != null}:url=${it.url != null}" }} csrf=${!page.csrf.isNullOrBlank()} token=${!page.token.isNullOrBlank()}")
        session.expectReaders(declared.filterNot { it.removed }.map { it.rank }.toSet())
        Log.i(TAG, "Épisode ${playback.episodeIndex + 1} : lecteurs publiés=" +
            declared.map { "${it.rank}:${when { it.removed -> "retiré"; it.signed -> "signé"; it.id != null -> "id"; it.url != null -> "lien"; else -> "vide" }}" }
                .joinToString(",").ifBlank { "aucun" } +
            " csrf=${!page.csrf.isNullOrBlank()} token=${!page.token.isNullOrBlank()}")
        val safeSubtitle: (SubtitleFile) -> Unit = { track ->
            session.subtitle(track.lang, track.url, track)
        }
        fun forReader(rank: Int): (ExtractorLink) -> Boolean = { link ->
            session.publish(rank, link.url, link).also {
                ASDebug.log("PUBLISH rank=$rank accepted=$it type=${link.type} host=${ASDebug.host(link.url)}")
                if (it) Log.i(TAG, "Source transmise immédiatement : lecteur $rank")
            }
        }
        val directSlots = Semaphore(3)
        val scheduled = mutableSetOf<Pair<Int, String>>()
        val directJobs = mutableListOf<Job>()
        val referer = origin + playback.page + "/"
        fun schedule(rank: Int, url: String) {
            ASDebug.log("SCHEDULE rank=$rank host=${ASDebug.host(url)} already=${session.hasRank(rank)}")
            if (session.hasRank(rank) || !scheduled.add(rank to url)) return
            directJobs += launch {
                directSlots.withPermit {
                    if (!session.hasRank(rank)) {
                        try {
                            emitSource(url, displayLabel(rank), referer, safeSubtitle, forReader(rank))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w(TAG, "Lecteur $rank indisponible (${error.javaClass.simpleName})")
                        }
                    }
                }
            }
        }
        fun schedulePublishedDirect() {
            // Direct readers are independent of signed reader resolution.
            for (reader in page.players.getOrNull(playback.episodeIndex).orEmpty()) {
                if (!reader.removed) reader.url?.let { schedule(reader.rank, it) }
            }
        }
        schedulePublishedDirect()
        var limited = false
        if (page.players.getOrNull(playback.episodeIndex)?.any { it.signed } == true) {
            for (attempt in 0..1) {
                val player = AnimeSamaPlayer(app, origin, playback.page, page)
                // Exactly one playable source per published reader, but try
                // every signed reader independently, including 2 and 3.
                when (player.play(playback.episodeIndex, skip = session.acceptedRanks()) { rank, source ->
                    emitSigned(rank, source, displayLabel(rank), safeSubtitle, forReader(rank))
                }.also { state -> Log.i(TAG, "Résolution lecteurs signés : $state " +
                    "rangsAcceptés=${session.acceptedRanks().sorted()}") }) {
                    AnimeSamaPlayer.Result.PLAYED, AnimeSamaPlayer.Result.UNAVAILABLE -> break
                    AnimeSamaPlayer.Result.LIMITED -> {
                        Log.w(TAG, "Quota atteint, conservation des sources déjà vérifiées")
                        limited = true
                        break
                    }
                    AnimeSamaPlayer.Result.EXPIRED -> {
                        if (attempt != 0) break
                        page = readSeason(origin, playback.page, fresh = true) ?: break
                        session.expectReaders(page.players.getOrNull(playback.episodeIndex).orEmpty()
                            .filterNot { it.removed }.map { it.rank }.toSet())
                        schedulePublishedDirect()
                    }
                }
            }
        }
        var refreshed = false
        val resolvedIds = mutableSetOf<Pair<Int, String>>()
        // Resolve legacy IDs without waiting for already scheduled extractors.
        // Stop issuing new ID requests on a server quota response.
        restart@ while (!limited) {
            val row = page.players.getOrNull(playback.episodeIndex).orEmpty()
            for (reader in row) {
                if (reader.removed || session.hasRank(reader.rank)) continue
                if (reader.url != null) {
                    schedule(reader.rank, reader.url)
                    continue
                }
                val id = reader.id ?: continue
                val token = page.token ?: continue
                if (reader.rank to id in resolvedIds) continue
                when (val url = linkFromPage(origin, playback.page + "/", token, id)) {
                    RATE_LIMIT -> { limited = true; break@restart }
                    TOKEN_EXPIRED -> if (!refreshed) {
                        refreshed = true
                        page = readSeason(origin, playback.page, fresh = true) ?: break@restart
                        session.expectReaders(page.players.getOrNull(playback.episodeIndex).orEmpty()
                            .filterNot { it.removed }.map { it.rank }.toSet())
                        schedulePublishedDirect()
                        continue@restart
                    } else break@restart
                    null -> resolvedIds.add(reader.rank to id)
                    else -> {
                        resolvedIds.add(reader.rank to id)
                        schedule(reader.rank, url)
                    }
                }
            }
            break
        }
        // This worker is independent of the host's loadLinks job, but bounded
        // to 60 seconds. Finish all scheduled direct extractors too.
        directJobs.forEach { it.join() }
        val acceptedRanks = session.acceptedRanks()
        val missing = page.players.getOrNull(playback.episodeIndex).orEmpty()
            .filterNot { it.removed || it.rank in acceptedRanks }.map { it.rank }.distinct().sorted()
        val count = acceptedRanks.size
        ASDebug.log("RESOLUTION END accepted=$acceptedRanks missing=$missing")
        Log.i(TAG, "Résolution terminée : $count lecteur(s) distinct(s) pour ${playback.page} " +
            "épisode=${playback.episodeIndex + 1} acceptés=${acceptedRanks.sorted()} manquants=$missing")
        count > 0
    }

    private companion object {
        const val TAG = "AnimeSamaProvider"
        const val TOKEN_EXPIRED = "@token-expired"
        const val RATE_LIMIT = "@rate-limited"
    }
}
