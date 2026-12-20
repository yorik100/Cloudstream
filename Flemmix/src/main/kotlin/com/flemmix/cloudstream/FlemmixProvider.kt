package com.flemmix.cloudstream

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.Session
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Request as OkHttpRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlin.math.max

class FlemmixProvider : MainAPI() {
    override var mainUrl = FlemmixDomainResolver.REGISTRY_ORIGIN
    override var name = "Flemmix/Wiflix"
    override var lang = "fr"

    override val hasMainPage = true
    override val usesWebView = true
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "movie" to "Derniers films Flemmix/Wiflix",
        "tv" to "Dernières séries Flemmix/Wiflix",
    )

    private val browserHeaders = mapOf(
        "User-Agent" to (
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0 Mobile Safari/537.36"
            ),
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language" to "fr-FR,fr;q=0.9,en;q=0.7",
    )

    // Aggregate information only. Never retain cookies, page addresses or titles here.
    @Volatile
    internal var playbackReport = "Aucune demande de lecture depuis le démarrage."
        private set

    private val domainResolver = FlemmixDomainResolver(browserHeaders)
    private val playerParser = FlemmixPlayerParser { value ->
        runCatching { Base64.decode(value, Base64.DEFAULT).toString(Charsets.UTF_8) }.getOrNull()
    }
    private val webViewSearchOrigins = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbImages = "https://image.tmdb.org/t/p"
    private val tmdbApiKey = "f3d757824f08ea2cff45eb8f47ca3a1e"

    private data class CataloguePage(
        val items: List<SearchResponse>,
        val hasNext: Boolean,
    )

    private data class ParsedItem(
        val response: SearchResponse,
        val originalTitle: String?,
    )

    private data class SourceDetails(
        val type: String,
        val path: String,
        val title: String,
        val originalTitle: String?,
        val year: Int?,
        val posterUrl: String?,
        val plot: String?,
        val tags: List<String>,
        val durationMinutes: Int?,
        val season: Int?,
    )

    private suspend fun ensureDomain(): String {
        val resolved = domainResolver.resolve()
        mainUrl = resolved
        // La recherche de ce déploiement est protégée par Bot Shield. Éviter
        // les essais HTTP connus comme inutiles et préparer sa session WebView
        // avant même que l'utilisateur commence à saisir une recherche.
        webViewSearchOrigins.add(resolved)
        FlemmixSearchWebViewV16.warmUp(resolved)
        return resolved
    }

    internal suspend fun prepareDomain() {
        mainUrl = domainResolver.resolve()
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val type = if (request.data == "tv") "tv" else "movie"
        val catalogue = loadCatalogue(type, page)
        return newHomePageResponse(request, catalogue.items, catalogue.hasNext)
    }

    private suspend fun loadCatalogue(type: String, page: Int): CataloguePage {
        val firstOrigin = ensureDomain()
        fetchCatalogue(firstOrigin, type, page)?.let { return it }

        domainResolver.invalidate(firstOrigin)
        val refreshedOrigin = ensureDomain()
        if (refreshedOrigin == firstOrigin) {
            throw ErrorLoadingException("Catalogue Flemmix/Wiflix inaccessible")
        }
        return fetchCatalogue(refreshedOrigin, type, page)
            ?: throw ErrorLoadingException("Catalogue Flemmix/Wiflix inaccessible")
    }

    private suspend fun fetchCatalogue(
        origin: String,
        type: String,
        page: Int,
    ): CataloguePage? {
        val route = if (type == "tv") "/serie-en-streaming/" else "/film-en-streaming/"
        val pageUrl = origin + route + if (page > 1) "page/$page/" else ""

        // HTTP is fast when the WebView has already obtained Bot Shield cookies.
        val cookie = FlemmixSearchWebViewV16.cookieHeader(origin)
        val headers = if (cookie.isNullOrBlank()) {
            browserHeaders
        } else {
            browserHeaders + ("Cookie" to cookie)
        }

        val response = runCatching {
            app.get(
                url = pageUrl,
                headers = headers,
                referer = "$origin/",
                cacheTime = 0,
                timeout = PAGE_TIMEOUT_SECONDS,
            )
        }.onFailure { error ->
            Log.w(SEARCH_TAG, "Catalogue HTTP inaccessible : $pageUrl", error)
        }.getOrNull()

        val httpHtml = response?.takeIf {
            it.okhttpResponse.code in 200..299 &&
                !it.text.contains(BOT_SHIELD_TEXT, ignoreCase = true)
        }?.text

        if (httpHtml != null) {
            parseCatalogueHtml(httpHtml, origin, type, page)?.let {
                Log.i(SEARCH_TAG, "Accueil HTTP: $type page=$page éléments=${it.items.size}")
                return it
            }
        }

        Log.w(
            SEARCH_TAG,
            "Accueil HTTP sans catalogue utilisable ($type p$page) ; " +
                "secours WebView, HTTP=${response?.okhttpResponse?.code ?: "erreur"}",
        )
        val browserHtml = FlemmixSearchWebViewV16.loadCatalogue(origin, pageUrl)
            ?: return null
        return parseCatalogueHtml(browserHtml, origin, type, page).also {
            Log.i(
                SEARCH_TAG,
                "Accueil WebView: $type page=$page éléments=${it?.items?.size ?: 0}",
            )
        }
    }

    private fun parseCatalogueHtml(
        html: String,
        origin: String,
        type: String,
        page: Int,
    ): CataloguePage? {
        val items = parseItems(html, origin, type).map { it.response }
        if (items.isEmpty()) return null

        val totalPages = PAGE_LINK_REGEX.findAll(html)
            .mapNotNull { it.groupValues[2].toIntOrNull() }
            .maxOrNull()

        return CataloguePage(
            items = items,
            hasNext = totalPages?.let { page < it } ?: (items.size >= 10),
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val firstOrigin = ensureDomain()
        Log.i(SEARCH_TAG, "Recherche POST '$query' sur $firstOrigin")
        searchAtOrigin(firstOrigin, query)?.let { return it }

        domainResolver.invalidate(firstOrigin)
        val refreshedOrigin = ensureDomain()
        // Retry with the refreshed domain even if it remains unchanged:
        // transient network or anti-bot failures must not become empty results.
        searchAtOrigin(refreshedOrigin, query)?.let { return it }
        throw ErrorLoadingException(
            "Recherche Flemmix/Wiflix inaccessible pour '$query' (POST / et secours WebView échoués)",
        )
    }

    private fun explicitlyNoSearchResults(html: String): Boolean {
        val text = normalizeForMatch(Jsoup.parse(html).text())
        return listOf(
            "aucun resultat", "aucun film trouve", "aucune serie trouvee",
            "no results found", "nothing found",
        ).any(text::contains)
    }

    private suspend fun searchAtOrigin(
        origin: String,
        query: String,
    ): List<SearchResponse>? {
        val queryTerms = normalizeForMatch(query)
            .split(' ')
            .filter(String::isNotBlank)
        if (queryTerms.isEmpty()) return emptyList()

        // The current Flemmix form submits application/x-www-form-urlencoded
        // POST / with do=search, subaction=search and story=<user query>.
        // The HTTP client encodes the form values; do not encode story twice.
        val cookie = FlemmixSearchWebViewV16.cookieHeader(origin)
        val headers = browserHeaders + mapOf(
            "Origin" to origin,
            "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
        ) + if (cookie.isNullOrBlank()) emptyMap() else mapOf("Cookie" to cookie)
        val result = runCatching {
            val session = Session(app.baseClient)
            session.post(
                url = "$origin/",
                data = mapOf(
                    "do" to "search",
                    "subaction" to "search",
                    "story" to query,
                ),
                headers = headers,
                referer = "$origin/",
                cacheTime = 0,
                timeout = PAGE_TIMEOUT_SECONDS,
            )
        }.onFailure { error ->
            Log.w(SEARCH_TAG, "POST / de recherche échoué sur $origin", error)
        }.getOrNull()

        if (result != null && result.okhttpResponse.code in 200..299 &&
            !result.text.contains(BOT_SHIELD_TEXT, ignoreCase = true)
        ) {
            val found = filterSearchItems(parseItems(result.text, origin, null), queryTerms)
            if (found.isNotEmpty()) {
                Log.i(SEARCH_TAG, "POST / '$query' : ${found.size} résultat(s)")
                return found
            }
            if (explicitlyNoSearchResults(result.text)) {
                Log.i(SEARCH_TAG, "POST / '$query' : aucun résultat confirmé par Flemmix")
                return emptyList()
            }
            Log.w(SEARCH_TAG, "POST / non interprétable pour '$query' ; taille=${result.text.length}")
        } else {
            Log.w(SEARCH_TAG, "POST / indisponible sur $origin : HTTP ${result?.okhttpResponse?.code ?: "réseau"}")
        }

        // A shield challenge or an unreadable POST is not a valid zero-results
        // page. Reproduce the SAME form submission with a disposable WebView.
        val browserHtml = FlemmixSearchWebViewV16.load(origin, query) ?: return null
        if (browserHtml.contains(BOT_SHIELD_TEXT, ignoreCase = true)) return null
        val fallbackResults = filterSearchItems(
            parseItems(browserHtml, origin, null), queryTerms,
        )
        if (fallbackResults.isNotEmpty()) {
            Log.i(SEARCH_TAG, "Secours WebView '$query' : ${fallbackResults.size} résultat(s)")
            return fallbackResults
        }
        if (explicitlyNoSearchResults(browserHtml)) return emptyList()
        Log.w(SEARCH_TAG, "Recherche WebView '$query' : HTML sans résultat exploitable ni message d'absence")
        return null
    }

    private fun filterSearchItems(
        items: List<ParsedItem>,
        queryTerms: List<String>,
    ): List<SearchResponse> =
        items
            .filter { item ->
                sequenceOf(item.response.name, item.originalTitle)
                    .filterNotNull()
                    .map(::normalizeForMatch)
                    .any { title ->
                        queryTerms.all { term -> title.contains(term) }
                    }
            }
            .map { it.response }
            .distinctBy { it.url }
            .take(MAX_SEARCH_RESULTS)

    private fun parseSearchSuggestions(html: String, origin: String): List<ParsedItem> {
        val results = LinkedHashMap<String, ParsedItem>()

        for (anchor in ANCHOR_REGEX.findAll(html)) {
            val openingTag = anchor.value.substringBefore('>')
            if (!FAST_SEARCH_CLASS_REGEX.containsMatchIn(openingTag)) continue

            val rawHref = decodeHtml(anchor.groupValues[1]).trim()
            val absolute = resolveUrl("$origin/", rawHref) ?: continue
            val uri = runCatching { URI(absolute) }.getOrNull() ?: continue
            val path = uri.path ?: continue
            val pathMatch = DETAIL_PATH_REGEX.matchEntire(path) ?: continue
            val type = typeFromPath(pathMatch.groupValues[1], path)
            val body = anchor.groupValues[2]
            val title = FAST_SEARCH_TITLE_REGEX.find(body)?.groupValues?.getOrNull(1)
                ?.let(::plainText)
                ?.takeIf(String::isNotBlank)
                ?: continue
            val imageTag = IMAGE_REGEX.find(body)?.value
            val posterUrl = imageTag
                ?.let { image ->
                    sequenceOf("src", "data-src", "data-lazy-src")
                        .mapNotNull { attribute(image, it) }
                        .firstOrNull(String::isNotBlank)
                }
                ?.let { resolveUrl("$origin/", decodeHtml(it)) }
            val itemUrl = "$origin$path"
            val result = if (type == "movie") {
                newMovieSearchResponse(title, itemUrl, TvType.Movie) {
                    this.posterUrl = posterUrl
                }
            } else {
                newTvSeriesSearchResponse(title, itemUrl, TvType.TvSeries) {
                    this.posterUrl = posterUrl
                }
            }
            results.putIfAbsent("$type:$path", ParsedItem(result, null))
        }

        return results.values.toList()
    }

    private fun parseItems(
        html: String,
        origin: String,
        forcedType: String?,
    ): List<ParsedItem> {
        val results = LinkedHashMap<String, ParsedItem>()

        // Current site: a card is .full-wrap > .mov, not an isolated anchor.
        // Its a.mov-t contains the title and .nbloc1-2 describes the season.
        // Extract the card as a unit so distinct seasons retain distinct names.
        val document = Jsoup.parse(html, "$origin/")
        for (card in document.select(".full-wrap > .mov")) {
            val anchor = card.selectFirst("a.mov-t[href]") ?: continue
            val absolute = resolveUrl("$origin/", anchor.attr("href")) ?: continue
            val uri = runCatching { URI(absolute) }.getOrNull() ?: continue
            val path = uri.path ?: continue
            val pathMatch = DETAIL_PATH_REGEX.matchEntire(path) ?: continue
            val seasonText = card.selectFirst(".nbloc1-2")?.text().orEmpty()
            val type = typeFromPath(pathMatch.groupValues[1], path, seasonText.isNotBlank())
            if (forcedType != null && forcedType != type) continue
            val title = anchor.text().trim().ifBlank { anchor.attr("title").trim() }
            if (title.isBlank()) continue
            val season = SEASON_IN_TITLE_REGEX.find(seasonText)?.groupValues?.getOrNull(1)
                ?: Regex("""\bS(?:aison)?\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
                    .find(seasonText)?.groupValues?.getOrNull(1)
            val displayTitle = if (type == "tv" && !season.isNullOrBlank() &&
                !SEASON_IN_TITLE_REGEX.containsMatchIn(title)
            ) "$title - Saison $season" else title
            val image = card.selectFirst("img")
            val poster = listOf("data-src", "data-lazy-src", "src")
                .map { image?.attr(it) }.firstOrNull { !it.isNullOrBlank() }
                ?.let { resolveUrl("$origin/", it) }
            val itemUrl = "$origin$path"
            val response = if (type == "movie") {
                newMovieSearchResponse(displayTitle, itemUrl, TvType.Movie) {
                    this.posterUrl = poster
                }
            } else {
                newTvSeriesSearchResponse(displayTitle, itemUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            }
            results.putIfAbsent("$type:$path", ParsedItem(response, null))
        }

        for (anchor in ANCHOR_REGEX.findAll(html)) {
            val openingTag = anchor.value.substringBefore('>')
            if (!MOV_TITLE_CLASS_REGEX.containsMatchIn(openingTag)) continue

            val rawHref = decodeHtml(anchor.groupValues[1]).trim()
            val absolute = resolveUrl("$origin/", rawHref) ?: continue
            val uri = runCatching { URI(absolute) }.getOrNull() ?: continue
            val path = uri.path ?: continue
            val pathMatch = DETAIL_PATH_REGEX.matchEntire(path) ?: continue
            val type = typeFromPath(pathMatch.groupValues[1], path)
            if (forcedType != null && forcedType != type) continue

            val body = anchor.groupValues[2]
            val contextStart = max(0, anchor.range.first - ITEM_CONTEXT_SIZE)
            val context = html.substring(contextStart, anchor.range.last + 1)
            val title = plainText(body).takeIf(String::isNotBlank)
                ?: continue
            val originalTitle = TITLE0_REGEX.find(body)?.groupValues?.getOrNull(1)
                ?.let(::plainText)
                ?.takeIf(String::isNotBlank)

            val imageTag = IMAGE_REGEX.findAll(body).lastOrNull()?.value
                ?: IMAGE_REGEX.findAll(context).lastOrNull()?.value
            val posterUrl = imageTag
                ?.let { image ->
                    sequenceOf("src", "data-src", "data-lazy-src")
                        .mapNotNull { attribute(image, it) }
                        .firstOrNull(String::isNotBlank)
                }
                ?.let { resolveUrl("$origin/", decodeHtml(it)) }

            // Pour les séries, le lien "mov-t" ne contient que le nom de la
            // série (ex. "Futurama") : le numéro de saison est affiché à
            // part, dans un <span class="block-sai"> situé juste après la
            // fermeture du <a>, pas dans son texte. On va le chercher dans
            // le HTML qui suit immédiatement le lien.
            val seasonSuffix = if (type == "tv") {
                val lookahead = html.substring(
                    anchor.range.last + 1,
                    minOf(html.length, anchor.range.last + 1 + SEASON_LOOKAHEAD_SIZE),
                )
                BLOCK_SAI_REGEX.find(lookahead)
                    ?.groupValues?.getOrNull(1)
                    ?.let(::plainText)
                    ?.let { SEASON_IN_TITLE_REGEX.find(it) }
                    ?.groupValues?.getOrNull(1)
                    ?.let { "Saison $it" }
            } else {
                null
            }
            val displayTitle = if (seasonSuffix != null &&
                !title.contains(seasonSuffix, ignoreCase = true)
            ) {
                "$title - $seasonSuffix"
            } else {
                title
            }

            val itemUrl = "$origin$path"
            val response = if (type == "movie") {
                newMovieSearchResponse(displayTitle, itemUrl, TvType.Movie) {
                    this.posterUrl = posterUrl
                }
            } else {
                newTvSeriesSearchResponse(displayTitle, itemUrl, TvType.TvSeries) {
                    this.posterUrl = posterUrl
                }
            }

            results.putIfAbsent(
                "$type:$path",
                ParsedItem(response, originalTitle),
            )
        }

        // The historical mov-t class is only an optimization. A redesign
        // must not make the catalogue and search invisible to CloudStream.
        run {
            val document = Jsoup.parse(html, "$origin/")
            for (anchor in document.select("a[href]")) {
                val absolute = resolveUrl("$origin/", anchor.attr("href")) ?: continue
                val uri = runCatching { URI(absolute) }.getOrNull() ?: continue
                val path = uri.path ?: continue
                val pathMatch = DETAIL_PATH_REGEX.matchEntire(path) ?: continue
                val type = typeFromPath(pathMatch.groupValues[1], path)
                if (forcedType != null && type != forcedType) continue

                val image = anchor.selectFirst("img") ?: anchor.parent()?.selectFirst("img")
                val imageAlt = image?.attr("alt")?.trim().orEmpty()
                val title = sequenceOf(
                    anchor.text().trim(),
                    anchor.attr("title").trim(),
                    imageAlt,
                ).firstOrNull { it.isNotBlank() } ?: continue
                val posterValue = sequenceOf(
                    image?.attr("data-src"),
                    image?.attr("data-lazy-src"),
                    image?.attr("src"),
                ).filterNotNull().firstOrNull(String::isNotBlank)
                val posterUrl = posterValue?.let { resolveUrl("$origin/", it) }

                val itemUrl = "$origin$path"
                val item = if (type == "movie") {
                    newMovieSearchResponse(title, itemUrl, TvType.Movie) {
                        this.posterUrl = posterUrl
                    }
                } else {
                    newTvSeriesSearchResponse(title, itemUrl, TvType.TvSeries) {
                        this.posterUrl = posterUrl
                    }
                }
                results.putIfAbsent("$type:$path", ParsedItem(item, null))
            }
            Log.i(SEARCH_TAG, "Extraction DOM générique: ${results.size} fiche(s)")
        }

        return results.values.toList()
    }

    override suspend fun load(url: String): LoadResponse {
        val requestedUri = runCatching { URI(url) }.getOrNull()
            ?: throw ErrorLoadingException("URL Flemmix/Wiflix invalide")
        val path = requestedUri.path
            ?.takeIf { DETAIL_PATH_REGEX.matches(it) }
            ?: throw ErrorLoadingException("Chemin Flemmix/Wiflix invalide")

        val page = fetchDetailWithRefresh(path)
            ?: throw ErrorLoadingException("Fiche Flemmix/Wiflix inaccessible")
        val details = parseDetails(page.html, page.origin, path)
            ?: throw ErrorLoadingException("Fiche Flemmix/Wiflix invalide")
        val tmdb = findTmdbMatch(details)

        return if (details.type == "movie") {
            buildMovieResponse(url, page.html, page.origin, details, tmdb)
        } else {
            buildSeriesResponse(url, page.html, page.origin, details, tmdb)
        }
    }

    private data class DetailPage(
        val html: String,
        val origin: String,
        val url: String,
    )

    private suspend fun fetchDetailWithRefresh(
        path: String,
        report: (String) -> Unit = {},
    ): DetailPage? {
        // Playback data can be supplied by another component. Accept only detail paths.
        if (!DETAIL_PATH_REGEX.matches(path)) {
            report("Chemin de fiche invalide.")
            return null
        }
        val origin = domainResolver.resolve()
        mainUrl = origin
        fetchDetail(origin, path, report)?.let { return it }

        domainResolver.invalidate(origin)
        val refreshed = domainResolver.resolve()
        mainUrl = refreshed
        if (refreshed == origin) return null
        return fetchDetail(refreshed, path, report)
    }

    private suspend fun fetchDetail(
        origin: String,
        path: String,
        report: (String) -> Unit,
    ): DetailPage? {
        // Consult the existing search cookie store only. Do not warm up or open a WebView.
        val site = origin.toHttpUrlOrNull() ?: return null
        val client = Requests(
            baseClient = app.baseClient.newBuilder().cache(null)
                .cookieJar(CookieJar.NO_COOKIES).build(),
            defaultHeaders = emptyMap(),
        )
        var target = site.resolve(path) ?: return null
        val visited = hashSetOf<String>()
        for (hop in 0..3) {
            if (!target.isHttps || target.host != site.host || target.port != site.port ||
                target.username.isNotEmpty() || target.password.isNotEmpty() ||
                !DETAIL_PATH_REGEX.matches(target.encodedPath) || !visited.add(target.toString())
            ) {
                report("Redirection hors fiche ou en boucle.")
                return null
            }
            // Re-evaluate the exact path on each redirect. The header is local to this GET.
            val cookie = FlemmixSearchWebViewV16.cookieHeader(target.toString())
            val headers = if (cookie == null) browserHeaders else browserHeaders + ("Cookie" to cookie)
            val next = try {
                val result = client.get(
                    url = target.toString(),
                    headers = headers,
                    referer = "$origin/",
                    allowRedirects = false,
                    cacheTime = 0,
                    timeout = PAGE_TIMEOUT_SECONDS,
                )
                result.okhttpResponse.use { response ->
                    val sent = !response.request.header("Cookie").isNullOrBlank()
                    val state = "Fiche HTTP ${response.code} · cookie ${if (sent) "présent" else "absent"}"
                    report(state)
                    saveFlemmixCookies(origin, target.toString(), response.headers.values("Set-Cookie"))
                    if (response.isRedirect) {
                        response.header("Location")?.let { target.resolve(it) } ?: return null
                    } else {
                        // A refusal is not evidence that the site moved. Don't retry it.
                        if (response.code == 401 || response.code == 403 || response.code == 429) {
                            throw ErrorLoadingException("Flemmix refuse la fiche (HTTP ${response.code}).")
                        }
                        if (!response.isSuccessful) return null
                        val html = result.text
                        if (html.contains(BOT_SHIELD_TEXT, ignoreCase = true)) {
                            report("$state\nPage de vérification reçue.")
                            throw ErrorLoadingException("Flemmix demande une vérification sur la fiche.")
                        }
                        if (extractDetailTitle(html) == null) {
                            report("$state\nFiche non reconnue.")
                            return null
                        }
                        return DetailPage(html, origin, target.toString())
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ErrorLoadingException) {
                throw error
            } catch (error: Exception) {
                report("Erreur de connexion ou de lecture de la fiche.")
                return null
            }
            target = next
        }
        report("Trop de redirections sur la fiche.")
        return null
    }

    /**
     * A film fiche can use a normal h1, schema.org itemprop or OpenGraph.
     * Do not require a particular HTML attribute order or visual layout.
     */
    private fun extractDetailTitle(html: String): String? {
        val document = Jsoup.parse(html)
        val candidates = sequenceOf(
            document.selectFirst("h1[itemprop=name]")?.text(),
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.selectFirst("meta[name=twitter:title]")?.attr("content"),
        )
        return candidates.mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .firstOrNull()
    }

    private fun parseDetails(
        html: String,
        origin: String,
        path: String,
    ): SourceDetails? {
        val match = DETAIL_PATH_REGEX.matchEntire(path) ?: return null
        val type = typeFromPath(match.groupValues[1], path)
        val title = extractDetailTitle(html) ?: return null
        val sourceText = plainText(html)
        val originalTitle = labeledValue(html, "titre original")
        val year = sequenceOf("date de sortie", "année")
            .mapNotNull { labeledValue(html, it) }
            .mapNotNull { YEAR_REGEX.find(it) }
            .mapNotNull { it.value.toIntOrNull() }
            .firstOrNull()
            ?: YEAR_REGEX.find(sourceText)?.value?.toIntOrNull()
        val rawPoster = POSTER_REGEX.find(html)?.groupValues?.getOrNull(1)
        val posterUrl = rawPoster?.let { resolveUrl("$origin/", decodeHtml(it)) }
        val plot = DESCRIPTION_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?.let(::plainText)
            ?.takeIf(String::isNotBlank)
        val tags = GENRE_REGEX.findAll(html)
            .map { plainText(it.groupValues[1]) }
            .filter(String::isNotBlank)
            .distinct()
            .toList()
        val duration = labeledValue(html, "durée")
            ?.let { DURATION_REGEX.find(it)?.groupValues?.getOrNull(1) }
            ?.toIntOrNull()
        val season = SEASON_IN_TITLE_REGEX.find(title)?.groupValues?.getOrNull(1)
            ?.toIntOrNull()

        return SourceDetails(
            type = type,
            path = path,
            title = title,
            originalTitle = originalTitle,
            year = year,
            posterUrl = posterUrl,
            plot = plot,
            tags = tags,
            durationMinutes = duration,
            season = season,
        )
    }

    private suspend fun buildMovieResponse(
        requestedUrl: String,
        html: String,
        origin: String,
        source: SourceDetails,
        tmdb: JSONObject?,
    ): LoadResponse {
        val servers = parseMovieServers(html, origin)
        if (servers.isEmpty()) {
            Log.w(
                SEARCH_TAG,
                "Fiche film valide mais aucun lecteur trouvé : ${source.path}",
            )
        }

        val title = tmdb?.stringOrNull("title") ?: source.title
        val releaseYear = year(tmdb?.stringOrNull("release_date")) ?: source.year
        val poster = tmdbPoster(tmdb?.stringOrNull("poster_path")) ?: source.posterUrl
        val playback = FlemmixPlaybackRequest(type = "movie", path = source.path)

        return newMovieLoadResponse(title, requestedUrl, TvType.Movie, playback.encode()) {
            posterUrl = poster
            backgroundPosterUrl = tmdbPoster(tmdb?.stringOrNull("backdrop_path"), "w1280")
            year = releaseYear
            val originalPlot = tmdb?.stringOrNull("overview")
                ?.takeIf(String::isNotBlank) ?: source.plot
            plot = when {
                servers.isEmpty() -> listOfNotNull("Aucun lecteur disponible.", originalPlot).joinToString("\n\n")
                servers.all { it.url == null } -> listOfNotNull(INTERACTIVE_ONLY, originalPlot).joinToString("\n\n")
                else -> originalPlot
            }
            tags = tmdbGenres(tmdb).ifEmpty { source.tags }
            duration = tmdb?.optInt("runtime", 0)?.takeIf { it > 0 } ?: source.durationMinutes
            score = tmdbScore(tmdb)
        }
    }

    private suspend fun buildSeriesResponse(
        requestedUrl: String,
        html: String,
        origin: String,
        source: SourceDetails,
        tmdb: JSONObject?,
    ): LoadResponse {
        val availableServers = parseSeriesServers(html, origin)
        // The site's episode buttons exist even when player links are inserted
        // later by JavaScript. Keep these episodes visible in CloudStream.
        val episodeControls = Jsoup.parse(html).select(".clicbtn[rel]")
            .mapNotNull { control ->
                Regex("""^ep0*([0-9]+)(?:vf|vs|vostfr)$""", RegexOption.IGNORE_CASE)
                    .matchEntire(control.attr("rel"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            }.filter { it in 1..500 }.toSet()
        if (availableServers.isEmpty() && episodeControls.isEmpty()) {
            throw ErrorLoadingException("Fiche chargée, mais aucun épisode reconnu sur Flemmix/Wiflix")
        }

        val seasonNumber = source.season ?: 1
        val tmdbId = tmdb?.optInt("id", 0)?.takeIf { it > 0 }
        val seasonDetails = tmdbId?.let {
            runCatching { tmdbGet("/tv/$it/season/$seasonNumber") }.getOrNull()
        }
        val metadataByEpisode = (seasonDetails?.optJSONArray("episodes") ?: JSONArray())
            .objects()
            .associateBy { it.optInt("episode_number", 0) }
        val tmdbCount = seasonDetails?.optJSONArray("episodes")?.length() ?: 0
        val sourceCount = max(availableServers.keys.maxOrNull() ?: 0, episodeControls.maxOrNull() ?: 0)
        val episodeCount = max(tmdbCount, sourceCount)
        val today = todayUtc()
        val sourcePoster = source.posterUrl

        val episodes = (1..episodeCount).map { episodeNumber ->
            val metadata = metadataByEpisode[episodeNumber]
            val airDate = metadata?.stringOrNull("air_date")
            val future = isFutureEpisode(airDate, today)
            val players = availableServers[episodeNumber].orEmpty()
            val available = players.any { it.url != null }
            val interactive = !available && (players.isNotEmpty() || episodeNumber in episodeControls)
            val episodeTitle = metadata?.stringOrNull("name")
                ?.takeIf(String::isNotBlank)
                ?: "Épisode $episodeNumber"
            val label = when {
                available -> episodeTitle
                interactive -> "Lecteur Flemmix à résoudre · $episodeTitle"
                future -> "⏳ À venir · $episodeTitle${airDate?.let { " · $it" }.orEmpty()}"
                else -> "⛔ Pas disponible · $episodeTitle"
            }
            val overview = metadata?.stringOrNull("overview")?.takeIf(String::isNotBlank)
            val description = when {
                available -> overview
                interactive -> listOfNotNull(INTERACTIVE_ONLY, overview).joinToString("\n\n")
                future -> listOfNotNull(airDate?.let { "Prévu le $it" }, overview)
                    .joinToString("\n\n").ifBlank { "Épisode à venir" }
                else -> listOfNotNull("Pas disponible sur Flemmix/Wiflix", overview)
                    .joinToString("\n\n")
            }

            newEpisode(
                url = FlemmixPlaybackRequest(
                    type = "tv",
                    path = source.path,
                    episode = episodeNumber,
                ).encode(),
                initializer = {
                    name = label
                    this.season = seasonNumber
                    episode = episodeNumber
                    posterUrl = tmdbPoster(metadata?.stringOrNull("still_path"), "w500")
                        ?: tmdbPoster(seasonDetails?.stringOrNull("poster_path"))
                        ?: sourcePoster
                    this.description = description
                },
                fix = false,
            )
        }

        val title = tmdb?.stringOrNull("name") ?: source.title
        return newTvSeriesLoadResponse(title, requestedUrl, TvType.TvSeries, episodes) {
            posterUrl = tmdbPoster(tmdb?.stringOrNull("poster_path")) ?: sourcePoster
            backgroundPosterUrl = tmdbPoster(tmdb?.stringOrNull("backdrop_path"), "w1280")
            year = year(tmdb?.stringOrNull("first_air_date")) ?: source.year
            plot = tmdb?.stringOrNull("overview")?.takeIf(String::isNotBlank) ?: source.plot
            tags = tmdbGenres(tmdb).ifEmpty { source.tags }
            score = tmdbScore(tmdb)
        }
    }

    private fun parseMovieServers(html: String, origin: String): List<FlemmixPlayer> =
        playerParser.movie(html, origin)

    private fun parseSeriesServers(
        html: String,
        origin: String,
    ): Map<Int, List<FlemmixPlayer>> = playerParser.series(html, origin)

    /**
     * Extract media links from resolved hosts. A temporary WebView may observe
     * a media request only if the native extractors and HTML parsing fail.
     * Actual playback still uses CloudStream's native player.
     * Report aggregate statuses but never include full URLs or file IDs.
     */
    // No exception messages or request URLs: they may contain credentials.
    private fun diagnosticError(error: Throwable): String =
        error.javaClass.simpleName.ifBlank { "erreur inconnue" }

    /** The settings test and normal playback share this entire post-resolution path. */
    internal suspend fun extractServer(
        server: FlemmixServer,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        onDiagnostic: (String) -> Unit,
        allowWebViewFallback: Boolean = true,
    ): Boolean {
        val family = FlemmixHostFamilies.identify(server.label, server.url)
        val playerUrl = FlemmixHostFamilies.playerUrl(family, server.url)
        val uri = URI(playerUrl)
        if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.scheme !in setOf("https", "http")) {
            onDiagnostic("adresse du lecteur invalide")
            return false
        }
        val origin = "${uri.scheme}://${uri.rawAuthority}"
        if (playerUrl != server.url) onDiagnostic("chemin $family normalisé")
        if (family == "vidmoly") {
            onDiagnostic("référence du chemin · ${FlemmixHostFamilies.pathTag(uri)}")
        }
        var emitted = false
        val emit: (ExtractorLink) -> Unit = { link ->
            if (FlemmixNative.accepts(link.url, playerUrl) && FlemmixNative.accepts(link.url, server.url)) {
                callback(link)
                emitted = true
            } else {
                onDiagnostic("adresse de média rejetée")
            }
        }

        if (family == "vidara") {
            val id = FlemmixHostFamilies.fileCode(uri)
            if (id == null) {
                onDiagnostic("Vidara · identifiant absent ou format inconnu")
            } else if (uri.scheme == "https") {
                try {
                    // Exactly one API call, including on an HTTP error. The standard
                    // DTO requires title and thumbnail even for error responses.
                    val response = app.post(
                        "$origin/api/stream",
                        json = mapOf("filecode" to id, "device" to "web"),
                        referer = playerUrl,
                        timeout = 4L,
                    )
                    val status = response.okhttpResponse.code
                    val media = response.okhttpResponse.use {
                        FlemmixVidara.parse(status, if (status in 200..299) response.text else "", origin)
                    }
                    onDiagnostic(media.reason)
                    val url = media.url
                    if (url != null) {
                        emit(newExtractorLink(
                            source = name,
                            name = "$name · ${server.label}",
                            url = url,
                            type = when {
                                URI(url).path.endsWith(".mpd", true) -> ExtractorLinkType.DASH
                                URI(url).path.endsWith(".mp4", true) -> ExtractorLinkType.VIDEO
                                else -> ExtractorLinkType.M3U8
                            },
                        ) { this.referer = "$origin/" })
                        if (emitted) {
                            for ((language, track) in media.tracks) {
                                subtitleCallback(newSubtitleFile(language, track))
                            }
                            return true
                        }
                    }
                    if (status in setOf(401, 403, 429)) return false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    onDiagnostic("Vidara · ${diagnosticError(error)}")
                }
            }
        } else {
            try {
                val route = FlemmixNative.select(family, origin, extractorApis.toList())
                if (route != null) {
                    val api = route.extractor
                    val result = withTimeoutOrNull(5_000L) {
                        api.getUrl(
                            url = playerUrl,
                            referer = if (api.requiresReferer) referer else null,
                            subtitleCallback = subtitleCallback,
                            callback = emit,
                        )
                        true
                    }
                    val state = when {
                        emitted -> "flux reçu"
                        result == null -> "délai dépassé"
                        else -> "aucun flux"
                    }
                    onDiagnostic("${api.name} · ${route.via} · $state")
                } else {
                    onDiagnostic("${family ?: "autre"} · analyse HTML uniquement")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onDiagnostic("extracteur · ${diagnosticError(error)}")
            } catch (error: LinkageError) {
                onDiagnostic("incompatibilité · ${diagnosticError(error)}")
            }
        }
        if (emitted) return true
        // Pure HTTP fallback for embedded HTML and packed JWPlayer sources.
        // Never feed the embed URL itself to the player as though it were a video.
        var embedUrl = playerUrl
        val visited = hashSetOf<String>()
        var httpState = "non testé"
        var htmlState = ""
        var accessRestricted = false
        for (attempt in 0..2) {
            if (!visited.add(embedUrl)) break
            val response = try {
                app.get(
                    embedUrl,
                    headers = browserHeaders,
                    referer = if (attempt == 0) referer else playerUrl,
                    cacheTime = 0,
                    timeout = 4L,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                httpState = "réseau ${error.javaClass.simpleName.take(30)}"
                onDiagnostic("exception secours : ${diagnosticError(error)}")
                break
            }
            val http = response.okhttpResponse
            val status = http.code
            httpState = "HTTP $status"
            if (status !in 200..299 || status == 204 || status == 205) {
                if (status in setOf(401, 403, 429, 503)) accessRestricted = true
                http.close()
                break
            }
            embedUrl = http.request.url.toString()
            val embedOrigin = URI(embedUrl).let { "${it.scheme}://${it.rawAuthority}" }
            val contentType = http.header("Content-Type")
            val kind = FlemmixEmbedParser.kind(contentType)
            val html = if (kind == null) http.use { response.text } else {
                // A redirect can land directly on an MP4. Never turn its binary body into text.
                http.close()
                ""
            }
            val observedKind = kind ?: FlemmixEmbedParser.manifestKind(html)
            val media = if (observedKind != null) {
                listOf(FlemmixEmbedParser.Media(embedUrl, observedKind))
            } else {
                val unavailable = FlemmixEmbedParser.unavailable(html)
                if (unavailable != null) {
                    htmlState = unavailable
                    if (unavailable == "validation interactive") accessRestricted = true
                    break
                }
                htmlState = FlemmixEmbedParser.fingerprint(html)
                FlemmixEmbedParser.media(html, embedUrl) { JsUnpacker(it).unpack() }
            }
            for (candidate in media) {
                val link = newExtractorLink(
                    source = name,
                    name = "$name · ${server.label}",
                    url = candidate.url,
                    type = when (candidate.kind) {
                        "hls" -> ExtractorLinkType.M3U8
                        "dash" -> ExtractorLinkType.DASH
                        else -> ExtractorLinkType.VIDEO
                    },
                ) {
                    this.referer = if (observedKind == null) "$embedOrigin/" else referer.orEmpty()
                    headers = if (observedKind == null) browserHeaders + ("Origin" to embedOrigin) else browserHeaders
                }
                if (observedKind != null) {
                    // A successful media response can legitimately use the original URL.
                    callback(link)
                    emitted = true
                } else emit(link)
            }
            if (emitted) {
                onDiagnostic("HTTP $status · ${if (observedKind == null) "HTML" else "média direct"} · flux reçu")
                return true
            }
            val redirect = FlemmixEmbedParser.redirect(html, embedUrl) ?: break
            if (redirect == embedUrl) break
            embedUrl = redirect
        }
        onDiagnostic("$httpState${if (htmlState.isNotEmpty()) " ; $htmlState" else ""} ; 0 flux")

        // WebView is used solely as a temporary media-URL observer. The final
        // stream is always passed to CloudStream's native player. Never try to
        // solve interactive challenges or fake user clicks.
        if (allowWebViewFallback && family != null && family != "save" && !accessRestricted &&
            FlemmixHostFamilies.isKnownHost(playerUrl)) {
            val observed = try {
                FlemmixMediaWebView.sniff(playerUrl, referer)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FlemmixMediaWebView.Result(null, "erreur WebView")
            }
            onDiagnostic("WebView · ${observed.status}")
            val media = observed.media
            if (media != null && FlemmixNative.accepts(media.url, playerUrl)) {
                val kind = FlemmixMediaWebView.mediaType(media.url)
                val link = newExtractorLink(
                    source = name,
                    name = "$name · ${server.label} · WebView",
                    url = media.url,
                    type = when (kind) {
                        "hls" -> ExtractorLinkType.M3U8
                        "dash" -> ExtractorLinkType.DASH
                        else -> ExtractorLinkType.VIDEO
                    },
                ) {
                    this.referer = media.referer
                    headers = buildMap {
                        media.userAgent?.let { put("User-Agent", it) }
                        media.origin?.let { put("Origin", it) }
                    }
                }
                emit(link)
                if (emitted) return true
            }
        }
        return false
    }

    /** Outcome of one native player resolution. A rejection is not an empty source. */
    private sealed class PlayerResolveResult {
        data class Found(val url: String) : PlayerResolveResult()
        data class Rejected(val status: Int, val retryAfter: String?) : PlayerResolveResult()
        data class Unavailable(val reason: String, val status: Int? = null) : PlayerResolveResult()
    }

    /**
     * Keep cookies from this trusted Flemmix response in Android's existing
     * CookieManager, which enforces domain/path/secure cookie scoping. We must
     * never forward these cookies to an external video host.
     */
    private fun saveFlemmixCookies(origin: String, url: String, setCookies: List<String>) {
        if (setCookies.isEmpty()) return
        val site = origin.toHttpUrlOrNull() ?: return
        val target = url.toHttpUrlOrNull() ?: return
        if (!site.isHttps || !target.isHttps || site.host != target.host ||
            site.port != target.port || target.username.isNotEmpty() || target.password.isNotEmpty()) return
        runCatching {
            val manager = CookieManager.getInstance()
            setCookies.forEach { raw -> manager.setCookie(url, raw) }
            manager.flush()
        }.onFailure { Log.w(SEARCH_TAG, "Mise à jour des cookies Flemmix impossible", it) }
    }

    /**
     * The page XHR wrapper augments libs.js v/k/b with an s signature and a
     * t selection marker. Reconstruct the proof from the same detail page.
     * No WebView is opened during playback.
     */
    private suspend fun resolveOpaquePlayer(
        page: DetailPage,
        proof: FlemmixPlayerProof,
        token: String,
        firstSelection: Boolean,
    ): PlayerResolveResult {
        if (!token.startsWith("fx1_") || token.length > 8192)
            return PlayerResolveResult.Unavailable("Jeton du lecteur invalide")
        val origin = page.origin.toHttpUrlOrNull()
            ?: return PlayerResolveResult.Unavailable("Origine invalide")
        val detail = page.url.toHttpUrlOrNull()
            ?: return PlayerResolveResult.Unavailable("Adresse de la fiche invalide")
        if (!origin.isHttps || origin.host != detail.host || origin.port != detail.port)
            return PlayerResolveResult.Unavailable("Fiche hors domaine Flemmix")
        val endpoint = origin.resolve("/ajax_player.php")
            ?: return PlayerResolveResult.Unavailable("Point de résolution absent")
        // Request the cookies for the *endpoint*, not for the episode/film URL.
        // Path-scoped cookies for the fiche must not be sent to /ajax_player.php.
        val cookie = FlemmixSearchWebViewV16.cookieHeader(endpoint.toString())
        val formBuilder = FormBody.Builder()
            .add("v", token)
            .add("k", proof.key)
            .add("b", "1") // Matches the browser's non-headless flag from libs.js.
        if (proof.signed) {
            val signature = proof.signature(token)
                ?: return PlayerResolveResult.Unavailable("Signature de la fiche invalide")
            formBuilder.add("s", signature)
            // In the site's XHR wrapper, the first automatically selected token
            // has t=1. Subsequent prefetches without a trusted UI event get 0.
            formBuilder.add("t", if (firstSelection) "1" else "0")
        }
        val form = formBuilder.build()
        val builder = OkHttpRequest.Builder()
            .url(endpoint)
            .post(form)
            .header("Accept", "*/*")
            .header("User-Agent", browserHeaders["User-Agent"].orEmpty())
            .header("Origin", page.origin)
            .header("Referer", page.url)
        if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
        return withContext(Dispatchers.IO) {
            try {
                val client = app.baseClient.newBuilder()
                    .cache(null)
                    .cookieJar(CookieJar.NO_COOKIES)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .callTimeout(PAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .build()
                client.newCall(builder.build()).execute().use { response ->
                    Log.i(SEARCH_TAG, "Résolution du lecteur : HTTP ${response.code}")
                    saveFlemmixCookies(page.origin, endpoint.toString(), response.headers.values("Set-Cookie"))
                    when {
                        response.code == 400 || response.code == 401 || response.code == 403 ||
                            response.code == 404 || response.code == 405 ||
                            response.code == 429 || response.code == 503 ->
                            PlayerResolveResult.Rejected(
                                response.code,
                                response.header("Retry-After")?.take(80)?.takeIf { it.all { c -> c.isLetterOrDigit() || c in " ,:-" } },
                            )
                        !response.isSuccessful ->
                            PlayerResolveResult.Unavailable("HTTP ${response.code}", response.code)
                        else -> {
                            val body = response.body?.string().orEmpty()
                            val json = runCatching { JSONObject(body) }.getOrNull()
                            val rawUrl = json?.optString("u").orEmpty().trim()
                            val parsed = FlemmixPlayerParser.resolvePlayerUrl(page.origin, rawUrl)
                            if (parsed?.startsWith("https://", ignoreCase = true) == true) {
                                PlayerResolveResult.Found(parsed)
                            } else if (json == null) {
                                PlayerResolveResult.Unavailable("Réponse non JSON", response.code)
                            } else {
                                PlayerResolveResult.Unavailable("Aucune adresse dans la réponse", response.code)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(SEARCH_TAG, "Échec de résolution HTTP du lecteur", error)
                PlayerResolveResult.Unavailable("Erreur réseau (${error.javaClass.simpleName})")
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        playbackReport = "Demande de lecture invalide."
        val request = runCatching { FlemmixPlaybackRequest.decode(data) }.getOrNull() ?: return@coroutineScope false
        val item = request.episode?.let { "Épisode $it" } ?: "Film"
        var state = ""
        playbackReport = "$item · domaine en cours de résolution"
        val page = try {
            fetchDetailWithRefresh(request.path) {
                state = "$item · $it"
                playbackReport = state
            }
        } catch (error: ErrorLoadingException) {
            if (state.isEmpty()) playbackReport = "$item · domaine introuvable."
            throw error
        } ?: return@coroutineScope false
        var servers = if (request.type == "movie") {
            parseMovieServers(page.html, page.origin)
        } else {
            request.episode?.let { parseSeriesServers(page.html, page.origin)[it] }
                .orEmpty()
        }
        var direct = servers.count { it.url != null }
        var opaque = servers.count { it.url == null && it.opaqueToken != null }
        var interactive = servers.any { it.url == null } || request.type == "tv"
        val proof = FlemmixPlayerKeyParser.extractProof(page.html)
        val proofState = when {
            proof?.signed == true -> "Clé et signature extraites du HTML"
            proof != null -> "Clé simple extraite du HTML"
            opaque > 0 -> "Clé/signature non reconnue dans le HTML"
            else -> "Non nécessaire"
        }
        var summary = "v64 · $state\nAdresses directes · $direct" +
            if (interactive) "\nBoutons fx1_ · $opaque\nPreuve de lecture · $proofState" else ""
        playbackReport = summary
        // For a series, try the attached WebView even if HTTP did not
        // contain the player buttons. The episode controls can render them.
        if (servers.isEmpty() && request.type == "movie") {
            playbackReport = "$summary\nAucun lecteur détecté."
            return@coroutineScope false
        }

        val emitted = AtomicBoolean(false)
        var tested = 0
        var resolved = 0
        var attempted = 0
        var consecutiveEmpty = 0
        var failure: String? = null
        val seenEmbeds = hashSetOf<String>()
        val seenSources = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val resolvedTokens = hashMapOf<String, PlayerResolveResult>()
        val extractorReports = CopyOnWriteArrayList<String>()
        val callbackOnce: (ExtractorLink) -> Unit = { link ->
            if (seenSources.add("${link.source}\u001F${link.url}")) {
                callback(link)
                emitted.set(true)
            }
        }
        // The CloudStream settings dialog may be opened while extraction is running.
        // Publish progress *before and after* each slow step; a cancelled load must
        // never leave a misleading header-only report.
        val startedAtNs = System.nanoTime()
        fun elapsedMs(): Long = (System.nanoTime() - startedAtNs) / 1_000_000L
        fun updateReport(step: String) {
            playbackReport = summary +
                "\nLecteurs fx1_ : $resolved résolus / $attempted tentés / $opaque détectés" +
                "\nSources uniques : ${seenSources.size}" +
                "\nAvancement : $step (${elapsedMs() / 1000}s)" +
                (if (extractorReports.isNotEmpty())
                    "\nLecteurs testés :\n${extractorReports.takeLast(16).joinToString("\n")}" else "")
        }
        val referer = page.url
        // Native HTTP extraction and WebView capture are independent. Launch a
        // native-only extraction as soon as the fiche WebView reveals an iframe,
        // without waiting for its remaining buttons or stopping that WebView.
        // At most three simultaneous HTTP jobs; each has its own hard deadline.
        val nativeQueue = FlemmixParallelNative(this, maxConcurrent = 3, onError = { error ->
            extractorReports += "natif isolé : ${error.javaClass.simpleName}"
        })
        val tokenLanguages = ConcurrentHashMap<String, String>()
        val bilingualDetected = AtomicBoolean(FlemmixSourceNaming.hasBoth(servers))
        val originalPlayersByToken = servers.mapNotNull { player ->
            player.opaqueToken?.let { token -> token to player }
        }.toMap()
        val nativeSources = java.util.concurrent.atomic.AtomicInteger(0)

        fun queueNative(
            token: String?,
            url: String,
            languageHint: String? = null,
            readerName: String? = null,
            preferredLabel: FlemmixSourceNaming.SourceLabel? = null,
        ) {
            val uri = runCatching { URI(url) }.getOrNull() ?: return
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return
            val family = FlemmixHostFamilies.identify(readerName.orEmpty(), url)
            if (!FlemmixHostFamilies.isKnownHost(url) &&
                FlemmixMediaWebView.mediaType(url) == null) return
            val identity = FlemmixHostFamilies.playerUrl(family, url).substringBefore('#')
            // A repeated callback for the same token must not start a duplicate
            // job; different VF/VOSTFR tokens still get independently labelled.
            nativeQueue.enqueue("${token ?: readerName ?: "direct"}\u001F$identity") {
                    val original = token?.let(originalPlayersByToken::get)
                        ?: FlemmixPlayer(
                            readerName ?: listOfNotNull(
                                FlemmixSourceNaming.languageFromGroup(languageHint)?.title,
                                "Lecteur",
                            ).joinToString(" · "),
                            url,
                            token,
                        )
                    val groups = token?.let { id ->
                        (tokenLanguages[id] ?: languageHint)?.let { mapOf(id to it) }
                    }.orEmpty()
                    val label = preferredLabel ?: FlemmixSourceNaming.describe(
                        original,
                        bilingualDetected.get(),
                        groups,
                    )
                    val nativeLinks = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
                    val nativeSubtitles = java.util.Collections.synchronizedList(mutableListOf<SubtitleFile>())
                    val notes = CopyOnWriteArrayList<String>()
                    val result = try {
                        withTimeoutOrNull(8_000L) {
                            extractServer(
                                server = FlemmixServer(original.label, url),
                                referer = referer,
                                subtitleCallback = { track -> nativeSubtitles.add(track) },
                                callback = { link -> nativeLinks.add(link) },
                                onDiagnostic = { note -> notes.add(note) },
                                allowWebViewFallback = false,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        notes.add("erreur ${error.javaClass.simpleName}")
                        false
                    } catch (error: LinkageError) {
                        notes.add("incompatibilité ${error.javaClass.simpleName}")
                        false
                    }
                    // CloudStream callbacks and progress reports are delivered
                    // from the Android main dispatcher, not from an HTTP thread.
                    withContext(Dispatchers.Main.immediate) {
                        for (track in nativeSubtitles.toList()) subtitleCallback(track)
                        var received = 0
                        for (link in nativeLinks.toList()) {
                            if (!FlemmixNative.accepts(link.url, url)) continue
                            val before = seenSources.size
                            val renamed = newExtractorLink(
                                source = label.source,
                                name = "${label.name} · Natif",
                                url = link.url,
                                type = link.type,
                            ) {
                                this.referer = link.referer
                                quality = link.quality
                                headers = link.headers
                            }
                            callbackOnce(renamed)
                            if (seenSources.size > before) received++
                        }
                        nativeSources.addAndGet(received)
                        val host = uri.host ?: "lecteur"
                        extractorReports += "${original.label.take(35)} [$host] : natif " +
                            when {
                                received > 0 -> "$received flux"
                                result == null -> "délai dépassé"
                                else -> "0 flux"
                            } + (if (notes.any { it.contains("HTTP ") }) " ; HTTP analysé" else "")
                        updateReport("native ${nativeQueue.finished}/${nativeQueue.queued} · ${nativeSources.get()} flux")
                    }
            }
        }

        // Start native extraction immediately for any direct embeds already in
        // the HTTP document. This happens while fiche WebView is still loading.
        for (player in servers) {
            val url = player.url ?: continue
            queueNative(player.opaqueToken, url, readerName = player.label)
        }
        // One attached WebView for film or the specific episode selected in
        // CloudStream. Observe its media requests in-place like Frembed VIP.
        // Never use the site's default last episode for a different request.
        updateReport("WebView : ${request.episode?.let { "épisode $it" } ?: "film"} et lecteurs")
        val ficheClicks = try {
            withTimeoutOrNull(37_000L) {
                FlemmixFicheWebView.collect(
                    page.url,
                    request.episode,
                    36_000L,
                    onGroups = { byToken ->
                        tokenLanguages.putAll(byToken)
                        val groups = byToken.values.map { it.lowercase() }.toSet()
                        if ("vf" in groups && "vs" in groups) bilingualDetected.set(true)
                    },
                    onEmbed = { token, url, language ->
                        queueNative(token, url, languageHint = language)
                    },
                    onMedia = { token, media ->
                        // A media request seen by the fiche WebView is delivered
                        // immediately. Never wait for the remaining reader clicks.
                        val kind = FlemmixMediaWebView.mediaType(media.url)
                        if (kind != null) {
                            val player = originalPlayersByToken[token]
                                ?: FlemmixPlayer(
                                    listOfNotNull(
                                        FlemmixSourceNaming.languageFromGroup(tokenLanguages[token])?.title,
                                        "Lecteur",
                                    ).joinToString(" · "), null, token,
                                )
                            val label = FlemmixSourceNaming.describe(
                                player, bilingualDetected.get(),
                                tokenLanguages[token]?.let { mapOf(token to it) }.orEmpty(),
                            )
                            // onMedia is a regular WebView callback. The CloudStream
                            // link builder is suspend, so schedule it as a child of
                            // loadLinks on Main without blocking further discovery.
                            launch(Dispatchers.Main.immediate) {
                                callbackOnce(newExtractorLink(
                                    source = label.source,
                                    name = "${label.name} · WebView fiche",
                                    url = media.url,
                                    type = when (kind) {
                                        "hls" -> ExtractorLinkType.M3U8
                                        "dash" -> ExtractorLinkType.DASH
                                        else -> ExtractorLinkType.VIDEO
                                    },
                                ) {
                                    this.referer = media.referer
                                    headers = buildMap {
                                        media.userAgent?.let { put("User-Agent", it) }
                                        media.origin?.let { put("Origin", it) }
                                    }
                                })
                            }
                        }
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            null
        }
        extractorReports += "Fiche WebView : ${ficheClicks?.status ?: "indisponible"}"
        val clickedEmbeds = ficheClicks?.embedsByToken.orEmpty()
        val clickedMedia = ficheClicks?.mediaByToken.orEmpty()
        val languagesByToken = ficheClicks?.languagesByToken.orEmpty()
        if (servers.isEmpty() && request.type == "tv" && clickedEmbeds.isNotEmpty()) {
            // The chosen episode's WebView supplied the buttons and URLs.
            // Preserve their VF/VOSTFR groups instead of losing that metadata.
            val readerIndexByLanguage = mutableMapOf<String, Int>()
            servers = clickedEmbeds.keys.map { token ->
                val language = FlemmixSourceNaming.languageFromGroup(languagesByToken[token])
                val group = language?.title ?: ""
                val readerIndex = readerIndexByLanguage.getOrDefault(group, 0) + 1
                readerIndexByLanguage[group] = readerIndex
                FlemmixPlayer(listOf(group, "Lecteur $readerIndex")
                    .filter(String::isNotBlank).joinToString(" · "), null, token)
            }
            opaque = servers.size
            direct = 0
            interactive = true
            summary = "v64 · $state\nAdresses directes · 0\nLecteurs de l’épisode détectés dans WebView · $opaque"
        }
        if (servers.isEmpty()) {
            playbackReport = "$summary\nFiche WebView : ${ficheClicks?.status ?: "indisponible"}" +
                "\nAucun lecteur détecté pour l'épisode demandé."
            return@coroutineScope false
        }
        // CloudStream preference rules use link.source: VF and VOSTFR must be
        // different sources, not merely suffixes in one Flemmix/Wiflix source.
        val bilingual = FlemmixSourceNaming.hasBoth(servers, languagesByToken)
        // Sorting by audio language must never associate the original default
        // movie iframe with another reader after reordering the list.
        val defaultMoviePlayerToken = if (request.type == "movie") servers.firstOrNull()?.opaqueToken else null
        servers = FlemmixSourceNaming.order(servers, languagesByToken)
        updateReport(if (bilingual) "résolution VF prioritaire, puis VOSTFR" else
            "récupération automatique de tous les lecteurs")
        for ((index, player) in servers.withIndex()) {
            val sourceLabel = FlemmixSourceNaming.describe(player, bilingual, languagesByToken)
            // Host pages and their own APIs can hang. Do not retain CloudStream's
            // loading screen indefinitely for hosts that return no media.
            if (elapsedMs() >= 65_000L) {
                failure = "Limite de 65 s atteinte après $tested lecteur(s) testé(s)."
                break
            }
            val step = "${index + 1}/${servers.size} · ${player.label.take(35)}"
            updateReport("$step · résolution")
            // The first player can be already active in the actual page.
            // Match both its declared family and the iframe's family to avoid
            // treating a trailer, an ad, or the wrong player as the requested video.
            val token = player.opaqueToken
            val clickedUrl = token?.let(clickedEmbeds::get)
            val pageIframe = ficheClicks?.firstEmbedUrl?.takeIf { embed ->
                request.type == "movie" &&
                    token != null && token == defaultMoviePlayerToken &&
                    clickedUrl == null && FlemmixHostFamilies.isKnownHost(embed) &&
                    FlemmixHostFamilies.identify(player.label, "") != null &&
                    FlemmixHostFamilies.identify(player.label, "") ==
                        FlemmixHostFamilies.identify("", embed)
            }
            val url = when {
                clickedUrl != null -> {
                    attempted++
                    resolved++
                    extractorReports += "${player.label.take(35)} : iframe obtenue après clic DOM"
                    clickedUrl
                }
                pageIframe != null -> {
                    if (token != null) {
                        attempted++
                        resolved++
                    }
                    extractorReports += "${player.label.take(35)} : iframe active initialement"
                    pageIframe
                }
                player.url != null -> player.url
                token != null -> {
                    attempted++
                    extractorReports += "${player.label.take(35)} : clic DOM sans nouvelle iframe"
                    updateReport("$step · clic sans résultat")
                    continue
                }
                else -> continue
            }
            // A URL discovered by HTML, an initial iframe, or a late WebView
            // capture is tested natively while the per-host media WebView runs.
            queueNative(token, url, readerName = player.label,
                preferredLabel = sourceLabel)
            val family = FlemmixHostFamilies.identify(player.label, url)
            val identity = FlemmixHostFamilies.playerUrl(family, url).substringBefore('#')
            if (!seenEmbeds.add(identity)) {
                updateReport("$step · adresse déjà traitée")
                continue
            }
            tested++
            val fromFiche = token?.let(clickedMedia::get)
            if (fromFiche != null && FlemmixNative.accepts(fromFiche.url, url)) {
                val kind = FlemmixMediaWebView.mediaType(fromFiche.url)
                if (kind != null) {
                    callbackOnce(newExtractorLink(
                        source = sourceLabel.source,
                        name = "${sourceLabel.name} · WebView fiche",
                        url = fromFiche.url,
                        type = when (kind) {
                            "hls" -> ExtractorLinkType.M3U8
                            "dash" -> ExtractorLinkType.DASH
                            else -> ExtractorLinkType.VIDEO
                        },
                    ) {
                        this.referer = fromFiche.referer
                        headers = buildMap {
                            fromFiche.userAgent?.let { put("User-Agent", it) }
                            fromFiche.origin?.let { put("Origin", it) }
                        }
                    })
                    extractorReports += "${player.label.take(35)} : média récupéré sur la fiche"
                    updateReport("$step · source ajoutée depuis la fiche")
                    continue
                }
            }
            val server = FlemmixServer(player.label, url)
            val host = runCatching { URI(server.url).host }.getOrNull().orEmpty()
            val path = URI(server.url).path.orEmpty()
            if (FlemmixPlayerParser.MEDIA_PATH.containsMatchIn(path)) {
                callbackOnce(
                    newExtractorLink(
                        source = sourceLabel.source,
                        name = sourceLabel.name,
                        url = server.url,
                        type = when {
                            path.endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
                            path.endsWith(".mpd", true) -> ExtractorLinkType.DASH
                            else -> ExtractorLinkType.VIDEO
                        },
                    ) {
                        this.referer = referer
                        quality = getQualityFromName(server.label)
                        headers = browserHeaders
                    },
                )
                extractorReports += "${server.label.take(35)} [$host] : adresse vidéo directe"
                updateReport("$step · flux transmis")
                continue
            }

            // Do not call the failing native extractors or the HTML HTTP
            // fallback again. Every discovered embed is observed automatically
            // in a short-lived WebView. No player button is clicked.
            if (!FlemmixHostFamilies.isKnownHost(server.url)) {
                extractorReports += "${server.label.take(35)} [$host] : domaine hors liste WebView"
                updateReport("$step · hébergeur ignoré")
                continue
            }
            updateReport("$step [$host] · observation WebView en cours")
            val hostStarted = android.os.SystemClock.elapsedRealtime()
            val remaining = (65_000L - elapsedMs()).coerceIn(1L, 3_500L)
            val observed = try {
                withTimeoutOrNull(remaining + 250L) {
                    FlemmixMediaWebView.sniff(
                        server.url,
                        referer,
                        timeoutMs = remaining,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                extractorReports += "${server.label.take(35)} [$host] : WebView indisponible (${error.javaClass.simpleName})"
                null
            }
            val sourcesBefore = seenSources.size
            val media = observed?.media
            if (media != null && FlemmixNative.accepts(media.url, server.url)) {
                val kind = FlemmixMediaWebView.mediaType(media.url)
                if (kind != null) {
                    callbackOnce(
                        newExtractorLink(
                            source = sourceLabel.source,
                            name = "${sourceLabel.name} · WebView",
                            url = media.url,
                            type = when (kind) {
                                "hls" -> ExtractorLinkType.M3U8
                                "dash" -> ExtractorLinkType.DASH
                                else -> ExtractorLinkType.VIDEO
                            },
                        ) {
                            this.referer = media.referer
                            headers = buildMap {
                                media.userAgent?.let { put("User-Agent", it) }
                                media.origin?.let { put("Origin", it) }
                            }
                        },
                    )
                }
            }
            val received = seenSources.size > sourcesBefore
            extractorReports += "${server.label.take(35)} [$host] : WebView ${observed?.status ?: "expiration"}" +
                " ; ${if (received) "média transmis" else "aucun média exploitable"}" +
                " ; ${android.os.SystemClock.elapsedRealtime() - hostStarted} ms"
            updateReport("$step · ${if (received) "source ajoutée" else "aucune source"}")
        }

        // Collection and WebView sniffing are complete. Give already running
        // native HTTP jobs a final bounded chance, then cancel stragglers.
        val completedNative = nativeQueue.await(12_000L)
        if (!completedNative) nativeQueue.cancel()
        playbackReport = summary + "\nLecteurs fx1_ : $resolved résolus / $attempted tentés / $opaque détectés" +
            "\nSources uniques : ${seenSources.size}" +
            "\nNatif HTTP : ${nativeQueue.finished}/${nativeQueue.queued} testé(s), " +
            "${nativeSources.get()} source(s) ajoutée(s) ; WebView en parallèle" +
            (if (extractorReports.isNotEmpty()) "\nLecteurs testés :\n${extractorReports.take(200).joinToString("\n")}" else "") +
            when {
                emitted.get() -> "\n${seenSources.size} flux transmis à CloudStream." + failure?.let { "\n$it" }.orEmpty()
                !failure.isNullOrBlank() -> "\n$failure"
                direct > 0 || resolved > 0 -> "\nAucun média récupéré automatiquement par WebView."
                proof == null && opaque > 0 -> "\nClé/signature Flemmix non reconnue."
                else -> "\nAucune adresse exploitable renvoyée par Flemmix."
            }
        if (!emitted.get() && direct == 0 && interactive) throw ErrorLoadingException(
            failure ?: "Aucun flux vidéo sur $tested lecteur(s). Détails dans les paramètres Flemmix.",
        )
        return@coroutineScope emitted.get()
    }

    private suspend fun findTmdbMatch(source: SourceDetails): JSONObject? {
        val endpoint = if (source.type == "movie") "/search/movie" else "/search/tv"
        val candidates = sequenceOf(source.originalTitle, stripSeason(source.title), source.title)
            .filterNotNull()
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinctBy(::normalizeForMatch)

        for (query in candidates) {
            val root = runCatching {
                tmdbGet(endpoint, mapOf("query" to query, "page" to "1"))
            }.getOrNull() ?: continue
            val result = (root.optJSONArray("results") ?: JSONArray())
                .objects()
                .maxByOrNull { tmdbMatchScore(it, source) }
                ?.takeIf { tmdbMatchScore(it, source) >= MINIMUM_TMDB_SCORE }
                ?: continue
            val id = result.optInt("id", 0).takeIf { it > 0 } ?: continue
            val detailPath = if (source.type == "movie") "/movie/$id" else "/tv/$id"
            return runCatching { tmdbGet(detailPath) }
                .getOrNull()
        }
        return null
    }

    private fun tmdbMatchScore(candidate: JSONObject, source: SourceDetails): Int {
        val candidateTitles = if (source.type == "movie") {
            listOf(candidate.stringOrNull("title"), candidate.stringOrNull("original_title"))
        } else {
            listOf(candidate.stringOrNull("name"), candidate.stringOrNull("original_name"))
        }.filterNotNull().map(::normalizeForMatch)
        val expected = listOfNotNull(source.originalTitle, stripSeason(source.title), source.title)
            .map(::normalizeForMatch)
        var score = candidateTitles.maxOfOrNull { title ->
            expected.maxOfOrNull { wanted ->
                when {
                    title == wanted -> 100
                    title.contains(wanted) || wanted.contains(title) -> 70
                    else -> 0
                }
            } ?: 0
        } ?: 0
        val candidateYear = year(
            if (source.type == "movie") candidate.stringOrNull("release_date")
            else candidate.stringOrNull("first_air_date"),
        )
        if (source.year != null && candidateYear != null) {
            score += when (kotlin.math.abs(source.year - candidateYear)) {
                0 -> 20
                1 -> 5
                else -> -20
            }
        }
        return score
    }

    private suspend fun tmdbGet(
        path: String,
        params: Map<String, String> = emptyMap(),
    ): JSONObject {
        val query = linkedMapOf(
            "api_key" to tmdbApiKey,
            "language" to "fr-FR",
        ).apply { putAll(params) }
        val url = "$tmdbApi$path?" + query.entries.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
        val response = app.get(url, cacheTime = TMDB_CACHE_SECONDS)
        if (response.okhttpResponse.code !in 200..299) {
            throw ErrorLoadingException("TMDB HTTP ${response.okhttpResponse.code}")
        }
        return JSONObject(response.text)
    }

    private fun tmdbPoster(path: String?, size: String = "w500"): String? =
        path?.takeIf(String::isNotBlank)?.let { "$tmdbImages/$size$it" }

    private fun tmdbGenres(root: JSONObject?): List<String> =
        (root?.optJSONArray("genres") ?: JSONArray())
            .objects()
            .mapNotNull { it.stringOrNull("name") }
            .toList()

    private fun tmdbScore(root: JSONObject?): Score? =
        root?.takeIf { it.has("vote_average") }
            ?.optDouble("vote_average")
            ?.takeIf { it > 0.0 }
            ?.let { Score.from10(it) }

    private fun labeledValue(html: String, label: String): String? {
        val pattern = Regex(
            """<div\b[^>]*class=[\"'][^\"']*mov-label[^\"']*[\"'][^>]*>\s*${Regex.escape(label)}\s*:?\s*</div>\s*<div\b[^>]*class=[\"'][^\"']*mov-desc[^\"']*[\"'][^>]*>(.*?)</div>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        return pattern.find(html)?.groupValues?.getOrNull(1)
            ?.let(::plainText)
            ?.takeIf(String::isNotBlank)
    }

    private fun resolveUrl(base: String, value: String): String? {
        if (value.isBlank() || value.startsWith("data:", true)) return null
        val uri = runCatching { URI(base).resolve(value.trim()) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        return uri.toString()
    }

    private fun attribute(tag: String, name: String): String? = Regex(
        """(?i)\b${Regex.escape(name)}\s*=\s*[\"']([^\"']*)[\"']""",
    ).find(tag)?.groupValues?.getOrNull(1)

    private fun plainText(value: String): String = decodeHtml(TAG_REGEX.replace(value, " "))
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun decodeHtml(value: String): String {
        var decoded = value
            .replace("&amp;", "&", true)
            .replace("&quot;", "\"", true)
            .replace("&#39;", "'", true)
            .replace("&apos;", "'", true)
            .replace("&lt;", "<", true)
            .replace("&gt;", ">", true)
        decoded = HEX_ENTITY_REGEX.replace(decoded) { match ->
            match.groupValues[1].toIntOrNull(16)
                ?.let { Character.toChars(it).concatToString() } ?: match.value
        }
        return DECIMAL_ENTITY_REGEX.replace(decoded) { match ->
            match.groupValues[1].toIntOrNull()
                ?.let { Character.toChars(it).concatToString() } ?: match.value
        }
    }

    private fun normalizeForMatch(value: String): String {
        val decomposed = Normalizer.normalize(decodeHtml(value), Normalizer.Form.NFKD)
        return decomposed
            .filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
            .lowercase(Locale.FRENCH)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    private fun stripSeason(value: String): String =
        SEASON_IN_TITLE_REGEX.replace(value, "").trim(' ', '-', ':')

    private fun typeFromPath(route: String, path: String = "", hasSeason: Boolean = false): String =
        when {
            route.startsWith("film", ignoreCase = true) -> "movie"
            route.isNotBlank() -> "tv"
            hasSeason || Regex("""(?:serie|series|saison|season)[-_ ]?\d+""", RegexOption.IGNORE_CASE)
                .containsMatchIn(path) -> "tv"
            else -> "movie"
        }

    private fun year(date: String?): Int? = date?.take(4)?.toIntOrNull()

    private fun todayUtc(): Date {
        val formatter = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return formatter.parse(formatter.format(Date())) ?: Date()
    }

    private fun isFutureEpisode(date: String?, today: Date): Boolean {
        if (date.isNullOrBlank()) return false
        val formatter = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        return runCatching { formatter.parse(date)?.after(today) == true }.getOrDefault(false)
    }

    private fun JSONObject.stringOrNull(key: String): String? =
        optString(key, "").takeIf(String::isNotBlank)

    private fun JSONArray.objects(): Sequence<JSONObject> = sequence {
        for (index in 0 until length()) optJSONObject(index)?.let { yield(it) }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val INTERACTIVE_ONLY = "Cette fiche utilise des lecteurs fx1_. " +
            "CloudStream ouvrira temporairement la fiche pour récupérer le lecteur de l'épisode choisi."
        const val SEARCH_TAG = "FlemmixSearch"
        const val PAGE_TIMEOUT_SECONDS = 15L
        const val CATALOGUE_CACHE_SECONDS = 300
        const val DETAIL_CACHE_SECONDS = 120
        const val TMDB_CACHE_SECONDS = 3600
        const val ITEM_CONTEXT_SIZE = 2500
        const val SEASON_LOOKAHEAD_SIZE = 400
        const val MAX_SEARCH_RESULTS = 40
        const val MINIMUM_TMDB_SCORE = 70
        const val BOT_SHIELD_TEXT = "Bot shield active."

        val DETAIL_PATH_REGEX = Regex(
            """/(?=(?:vf/|vostfr/|film-en-streaming/|serie-en-streaming/|film-ancien/|saison-complete/))(?:vf/|vostfr/)?(?:(film-en-streaming|serie-en-streaming|film-ancien|saison-complete)/)?[0-9]+-[^/?#]+\.html""",
            RegexOption.IGNORE_CASE,
        )
        val ANCHOR_REGEX = Regex(
            """<a\b[^>]*\bhref\s*=\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val IMAGE_REGEX = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
        val MOV_TITLE_CLASS_REGEX = Regex(
            """\bclass\s*=\s*[\"'][^\"']*\bmov-t\b[^\"']*[\"']""",
            RegexOption.IGNORE_CASE,
        )
        val TITLE0_REGEX = Regex(
            """<span\b[^>]*class=[\"'][^\"']*title0[^\"']*[\"'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val BLOCK_SAI_REGEX = Regex(
            """<span\b[^>]*class=[\"'][^\"']*\bblock-sai\b[^\"']*[\"'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val PAGE_LINK_REGEX = Regex(
            """href=[\"']([^\"']*/page/([0-9]+)/?)[\"']""",
            RegexOption.IGNORE_CASE,
        )
        val FAST_SEARCH_CLASS_REGEX = Regex(
            """\bclass\s*=\s*[\"'][^\"']*\bfsr-wrap\b[^\"']*[\"']""",
            RegexOption.IGNORE_CASE,
        )
        val FAST_SEARCH_TITLE_REGEX = Regex(
            """<span\b[^>]*class=[\"'][^\"']*\bfsr-title\b[^\"']*[\"'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val DLE_LOGIN_HASH_REGEX = Regex(
            """\bdle_login_hash\s*=\s*[\"']([^\"']+)[\"']""",
            RegexOption.IGNORE_CASE,
        )
        val DLE_SKIN_REGEX = Regex(
            """\bdle_skin\s*=\s*[\"']([^\"']+)[\"']""",
            RegexOption.IGNORE_CASE,
        )
        val POSTER_REGEX = Regex(
            """<img\b[^>]*\bid=[\"']posterimg[\"'][^>]*\bsrc=[\"']([^\"']+)[\"'][^>]*>""",
            RegexOption.IGNORE_CASE,
        )
        val DESCRIPTION_REGEX = Regex(
            """<span\b[^>]*itemprop=[\"']description[\"'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val GENRE_REGEX = Regex(
            """<span\b[^>]*itemprop=[\"']genre[\"'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val SEASON_IN_TITLE_REGEX = Regex(
            """\s*[-:]?\s*saison\s+([0-9]+)\b""",
            RegexOption.IGNORE_CASE,
        )
        val YEAR_REGEX = Regex("""\b(?:19|20)[0-9]{2}\b""")
        val DURATION_REGEX = Regex("""([0-9]{1,3})\s*(?:min|mn)""", RegexOption.IGNORE_CASE)
        val TAG_REGEX = Regex("""<[^>]+>""")
        val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-f]+);""", RegexOption.IGNORE_CASE)
        val DECIMAL_ENTITY_REGEX = Regex("""&#([0-9]+);""")
    }
}

object FlemmixSearchWebViewV16 {
    private const val TIMEOUT_MS = 25_000L
    private const val WARM_UP_TIMEOUT_MS = 15_000L
    private const val POLL_INTERVAL_MS = 500L
    private const val WARM_UP_POLL_INTERVAL_MS = 100L
    // Functional link pattern, not a CSS or visual-layout fingerprint.
    private val SEARCH_DETAIL_LINK_REGEX = Regex(
        """/(?:(?:vf|vostfr)/(?:film-en-streaming/|serie-en-streaming/|film-ancien/|saison-complete/)?|(?:film-en-streaming|serie-en-streaming|film-ancien|saison-complete)/)[0-9]+-[^\s"'<>]+\.html""",
        RegexOption.IGNORE_CASE,
    )
    private val initializedOrigins = ConcurrentHashMap.newKeySet<String>()
    private val warmingOrigins = ConcurrentHashMap.newKeySet<String>()

    // Permet au chemin HTTP classique de réutiliser le cookie Bot Shield
    // déjà obtenu par le WebView (warm-up ou recherche précédente), pour
    // éviter de rouvrir un WebView à chaque recherche.
    fun cookieHeader(url: String): String? = runCatching {
        CookieManager.getInstance().getCookie(url)?.takeIf(String::isNotBlank)
    }.getOrNull()

    @SuppressLint("SetJavaScriptEnabled")
    fun warmUp(origin: String) {
        if (initializedOrigins.contains(origin) || !warmingOrigins.add(origin)) return

        val handler = Handler(Looper.getMainLooper())
        handler.post {
            val cookieManager = CookieManager.getInstance()
            if (!cookieManager.getCookie(origin).isNullOrBlank()) {
                initializedOrigins.add(origin)
                warmingOrigins.remove(origin)
                Log.i("FlemmixSearchWebView", "Session WebView existante réutilisée sur $origin")
                return@post
            }
            val activity = FlemmixRuntimeV16.currentActivity()
            if (activity == null || activity.isFinishing) {
                warmingOrigins.remove(origin)
                return@post
            }

            val finished = AtomicBoolean(false)
            var webView: WebView? = null
            var pollingStarted = false
            val startedAt = System.nanoTime()
            lateinit var timeout: Runnable
            lateinit var poll: Runnable

            fun finish(success: Boolean) {
                if (!finished.compareAndSet(false, true)) return
                handler.removeCallbacks(timeout)
                handler.removeCallbacks(poll)
                if (success) {
                    initializedOrigins.add(origin)
                    cookieManager.flush()
                    Log.i(
                        "FlemmixSearchWebView",
                        "Session préchargée sur $origin en ${(System.nanoTime() - startedAt) / 1_000_000} ms",
                    )
                }
                warmingOrigins.remove(origin)
                val view = webView
                (view?.parent as? ViewGroup)?.removeView(view)
                view?.stopLoading()
                view?.destroy()
                webView = null
            }

            // Pas de challenge ni de minuteur côté site : le cookie est posé
            // dès les tout premiers instants du chargement. Pas besoin
            // d'attendre onPageFinished (toute la page, pubs et trackers
            // compris) : on sonde le cookie dès onPageStarted et on coupe
            // le WebView dès qu'il apparaît.
            poll = Runnable {
                if (finished.get()) return@Runnable
                if (!cookieManager.getCookie(origin).isNullOrBlank()) {
                    finish(true)
                } else {
                    handler.postDelayed(poll, WARM_UP_POLL_INTERVAL_MS)
                }
            }

            timeout = Runnable { finish(false) }
            try {
                cookieManager.setAcceptCookie(true)
                val view = WebView(activity).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    alpha = 0.01f
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(
                            view: WebView,
                            url: String,
                            favicon: android.graphics.Bitmap?,
                        ) {
                            if (finished.get() || url == "about:blank" || pollingStarted) return
                            pollingStarted = true
                            handler.post(poll)
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            if (finished.get() || url == "about:blank") return
                            // Filet de sécurité si, sur ce déploiement, le
                            // cookie n'apparaît qu'après un chargement complet.
                            handler.postDelayed({
                                if (!finished.get()) {
                                    finish(!cookieManager.getCookie(origin).isNullOrBlank())
                                }
                            }, 500L)
                        }
                    }
                }
                webView = view
                cookieManager.setAcceptThirdPartyCookies(view, true)
                activity.addContentView(view, ViewGroup.LayoutParams(1, 1))
                view.loadUrl("$origin/")
                handler.postDelayed(timeout, WARM_UP_TIMEOUT_MS)
            } catch (_: Throwable) {
                finish(false)
            }
        }
    }

    /**
     * Loads a catalogue in the same Android WebView session as search.
     * Called only when the fast HTTP catalogue response lacks usable cards.
     * No CSS class or visible layout is required for readiness.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun loadCatalogue(origin: String, pageUrl: String): String? =
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            var webView: WebView? = null
            var lastHtml: String? = null
            var attempts = 0
            var polling = false
            lateinit var timeout: Runnable
            var poll: Runnable? = null

            fun finish(html: String?) {
                if (!finished.compareAndSet(false, true)) return
                handler.removeCallbacks(timeout)
                poll?.let { handler.removeCallbacks(it) }
                handler.post {
                    runCatching {
                        webView?.let { view ->
                            (view.parent as? ViewGroup)?.removeView(view)
                            view.stopLoading()
                            view.destroy()
                        }
                    }
                    webView = null
                }
                if (continuation.isActive) continuation.resume(html)
            }

            timeout = Runnable {
                Log.w(
                    "FlemmixSearchWebView",
                    "Expiration catalogue WebView : $pageUrl, " +
                        "taille=${lastHtml?.length ?: 0}",
                )
                finish(lastHtml)
            }
            continuation.invokeOnCancellation { finish(null) }

            handler.post {
                val activity = FlemmixRuntimeV16.currentActivity()
                if (activity == null || activity.isFinishing) {
                    finish(null)
                    return@post
                }

                try {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    val view = WebView(activity).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        alpha = 0.01f
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String) {
                                if (finished.get() || url == "about:blank" || polling) return
                                polling = true
                                // Wait for real catalogue links, rather than
                                // accepting a short Bot Shield/skeleton page.
                                // No implicit page reload is performed.
                                val task = object : Runnable {
                                    override fun run() {
                                        if (finished.get()) return
                                        view.evaluateJavascript(
                                        "(function(){return document.documentElement.outerHTML;})()",
                                    ) { encoded ->
                                        if (finished.get()) return@evaluateJavascript
                                        val html = runCatching {
                                            JSONTokener(encoded).nextValue() as? String
                                        }.getOrNull()
                                        if (!html.isNullOrBlank()) lastHtml = html
                                        attempts++
                                        val hasCatalogue = html != null &&
                                            !html.contains("Bot shield active.", ignoreCase = true) &&
                                            SEARCH_DETAIL_LINK_REGEX.containsMatchIn(html)
                                        if (hasCatalogue) {
                                            finish(html)
                                        } else if (attempts >= 20) {
                                            finish(html)
                                        } else {
                                            handler.postDelayed(this, 500L)
                                        }
                                        }
                                    }
                                }
                                poll = task
                                handler.post(task)
                            }
                        }
                    }
                    webView = view
                    cookieManager.setAcceptThirdPartyCookies(view, true)
                    activity.addContentView(view, ViewGroup.LayoutParams(1, 1))
                    view.loadUrl(pageUrl)
                    handler.postDelayed(timeout, 12_000L)
                } catch (error: Throwable) {
                    Log.w("FlemmixSearchWebView", "WebView catalogue impossible", error)
                    finish(null)
                }
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun load(origin: String, query: String): String? =
        suspendCancellableCoroutine { continuation ->
            val handler = Handler(Looper.getMainLooper())
            val finished = AtomicBoolean(false)
            var webView: WebView? = null
            var searchStarted = false
            var pollingStarted = false
            var directAttempt = false
            var homeRetryDone = false
            var lastHtml: String? = null
            var lastUrl: String? = null
            var contentPolls = 0

            val quotedQuery = JSONObject.quote(query)
            val quotedAction = JSONObject.quote(
                "$origin/",
            )

            lateinit var timeout: Runnable
            fun finish(html: String?) {
                if (!finished.compareAndSet(false, true)) return
                handler.removeCallbacks(timeout)
                handler.post {
                    runCatching {
                        val view = webView
                        (view?.parent as? ViewGroup)?.removeView(view)
                        view?.stopLoading()
                        view?.destroy()
                    }
                    webView = null
                }
                if (continuation.isActive) continuation.resume(html)
            }

            timeout = Runnable {
                Log.w(
                    "FlemmixSearchWebView",
                    "Expiration WebView ; URL=${lastUrl.orEmpty()}, taille=${lastHtml?.length ?: 0}, " +
                        "aperçu='${lastHtml?.let { Regex("<[^>]+>").replace(it, " ") }?.take(100).orEmpty()}'",
                )
                finish(lastHtml)
            }
            continuation.invokeOnCancellation { finish(null) }
            handler.post {
                val activity = FlemmixRuntimeV16.currentActivity()
                if (activity == null || activity.isFinishing) {
                    finish(null)
                    return@post
                }

                try {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    val view = WebView(activity).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        alpha = 0.01f
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String) {
                                if (finished.get() || url == "about:blank") return
                                lastUrl = url
                                Log.i("FlemmixSearchWebView", "Page terminée : $url")

                                if (!searchStarted) {
                                    initializedOrigins.add(origin)
                                    searchStarted = true
                                    handler.postDelayed({
                                        if (!finished.get()) {
                                            view.evaluateJavascript(
                                                """
                                                (function() {
                                                    var story = document.querySelector('#quicksearch [name="story"], form [name="story"]');
                                                    if (!story) return 'missing-story';
                                                    var form = story.form || story.closest('form');
                                                    if (!form) return 'missing-form';
                                                    story.value = $quotedQuery;
                                                    var doField = form.querySelector('[name="do"]');
                                                    var subaction = form.querySelector('[name="subaction"]');
                                                    if (!doField) {
                                                        doField = document.createElement('input');
                                                        doField.type = 'hidden'; doField.name = 'do'; form.appendChild(doField);
                                                    }
                                                    if (!subaction) {
                                                        subaction = document.createElement('input');
                                                        subaction.type = 'hidden'; subaction.name = 'subaction'; form.appendChild(subaction);
                                                    }
                                                    doField.value = 'search';
                                                    subaction.value = 'search';
                                                    form.method = 'post';
                                                    form.action = $quotedAction;
                                                    if (typeof form.requestSubmit === 'function') {
                                                        form.requestSubmit();
                                                    } else {
                                                        form.submit();
                                                    }
                                                    return 'submitted';
                                                })();
                                                """.trimIndent(),
                                            ) { result ->
                                                Log.i(
                                                    "FlemmixSearchWebView",
                                                    "Soumission du formulaire : $result",
                                                )
                                                if (result.contains("missing-")) {
                                                    // Search widgets can change markup.
                                                    // Fall back to a normal search URL.
                                                    Log.w(
                                                        "FlemmixSearchWebView",
                                                        "Formulaire introuvable ($result), navigation de secours",
                                                    )
                                                    directAttempt = true
                                                    view.postUrl(
                                                        "$origin/",
                                                        "do=search&subaction=search&story=${URLEncoder.encode(query, "UTF-8")}".toByteArray(),
                                                    )
                                                }
                                            }
                                        }
                                    }, 500L)
                                    return
                                }

                                if (pollingStarted) return
                                pollingStarted = true
                                lateinit var poll: Runnable
                                poll = Runnable {
                                    if (finished.get()) return@Runnable
                                    view.evaluateJavascript(
                                        "(function(){return document.documentElement.outerHTML;})()",
                                    ) { encoded ->
                                        if (finished.get()) return@evaluateJavascript
                                        val html = runCatching {
                                            JSONTokener(encoded).nextValue() as? String
                                        }.getOrNull()
                                        if (!html.isNullOrBlank()) lastHtml = html
                                        val blocked = html?.contains(
                                            "Bot shield active.",
                                            ignoreCase = true,
                                        ) == true
                                        if (blocked && directAttempt && !homeRetryDone) {
                                            // Le cookie mémorisé a expiré : repasser une seule fois
                                            // par l'accueil afin de renouveler la preuve anti-bot.
                                            homeRetryDone = true
                                            directAttempt = false
                                            searchStarted = false
                                            pollingStarted = false
                                            initializedOrigins.remove(origin)
                                            view.loadUrl("$origin/")
                                        } else if (!html.isNullOrBlank() && !blocked) {
                                            contentPolls++
                                            // A nonempty HTML skeleton is not proof of
                                            // search completion. Prefer a populated
                                            // result document; let empty searches settle.
                                            val hasDetailLinks =
                                                SEARCH_DETAIL_LINK_REGEX.containsMatchIn(html)
                                            if (hasDetailLinks || contentPolls >= 6) {
                                                Log.i(
                                                    "FlemmixSearchWebView",
                                                    "Résultat HTML stabilisé: liens=$hasDetailLinks, " +
                                                        "taille=${html.length}, polls=$contentPolls",
                                                )
                                                finish(html)
                                            } else {
                                                handler.postDelayed(poll, POLL_INTERVAL_MS)
                                            }
                                        } else {
                                            contentPolls = 0
                                            handler.postDelayed(poll, POLL_INTERVAL_MS)
                                        }
                                    }
                                }
                                handler.post(poll)
                            }
                        }
                    }
                    webView = view
                    cookieManager.setAcceptThirdPartyCookies(view, true)
                    activity.addContentView(view, ViewGroup.LayoutParams(1, 1))
                    // Les cookies WebView survivent au redémarrage de
                    // l'extension. Les tenter directement ; le mécanisme de
                    // secours recharge l'accueil s'ils sont devenus invalides.
                    val hasReusableSession = initializedOrigins.contains(origin) ||
                        !cookieManager.getCookie(origin).isNullOrBlank()
                    if (hasReusableSession) {
                        directAttempt = true
                        searchStarted = true
                        val body = "do=search&subaction=search&story=${URLEncoder.encode(query, "UTF-8")}".toByteArray()
                        view.postUrl("$origin/", body)
                    } else {
                        view.loadUrl("$origin/")
                    }
                    handler.postDelayed(timeout, TIMEOUT_MS)
                } catch (_: Throwable) {
                    finish(null)
                }
            }
        }
}
