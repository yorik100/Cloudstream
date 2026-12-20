package com.frembed.cloudstream

import android.util.Log
import com.frembed.cloudstream.FrembedAvailability.flag
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.Score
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
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

class FrembedProvider : MainAPI() {
    private companion object {
        const val CATALOGUE_CACHE_SECONDS = 60
        const val CATALOGUE_TIMEOUT_SECONDS = 10L
        // TMDB returns up to 20 results per page. Check each title's presence
        // only once, concurrently, rather than six at a time with multiple
        // free/VIP/player calls per title.
        const val SEARCH_TITLE_CONCURRENCY = 20
        const val SEARCH_TITLE_TIMEOUT_SECONDS = 8L
        const val SEARCH_TITLE_CACHE_SECONDS = 120

        val ANCHOR_REGEX = Regex(
            """<a\b[^>]*\bhref\s*=\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        val IMAGE_REGEX = Regex(
            """<img\b[^>]*>""",
            RegexOption.IGNORE_CASE,
        )
        val TAG_REGEX = Regex("""<[^>]+>""")
        val CATALOGUE_ITEM_PATH = Regex(
            """^/(movies|tv-show)/([^/?#]+)/([0-9]+)/*$""",
            RegexOption.IGNORE_CASE,
        )
        val YEAR_REGEX = Regex("""\b(?:19|20)\d{2}\b""")
        val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
        val DECIMAL_ENTITY_REGEX = Regex("""&#(\d+);""")
        const val SERIES_PAGE_CACHE_SECONDS = 60
        const val SERIES_PAGE_TIMEOUT_SECONDS = 25L
        const val LOG_TAG = "FrembedDebug"
    }

    override var mainUrl = FrembedDomainResolver.KEEP_LINK_ORIGIN
    override var name = "Frembed"
    override var lang = "fr"

    override val hasMainPage = true
    override val usesWebView = false
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbImages = "https://image.tmdb.org/t/p"

    // Same public TMDB frontend key already used by the working AfterDark module.
    private val tmdbApiKey = "f3d757824f08ea2cff45eb8f47ca3a1e"

    private val browserHeaders = mapOf(
        "User-Agent" to (
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/149.0 Mobile Safari/537.36"
            ),
        "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language" to "fr-FR,fr;q=0.9,en;q=0.7",
    )

    // Exact request shape observed when Frembed successfully opens /api/stream
    // inside its player iframe. Do not add browser cookies here: they are
    // session-specific and must never be hard-coded in the extension.
    private val streamNavigationHeaders = mapOf(
        "User-Agent" to (
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/151.0.0.0 Safari/537.36"
            ),
        "Accept" to (
            "text/html,application/xhtml+xml,application/xml;q=0.9," +
                "image/avif,image/webp,image/apng,*/*;q=0.8," +
                "application/signed-exchange;v=b3;q=0.7"
            ),
        "Accept-Language" to "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7,ja;q=0.6",
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-User" to "?1",
        "Upgrade-Insecure-Requests" to "1",
    )

    private val domainResolver = FrembedDomainResolver(
        requestHeaders = browserHeaders,
    )

    private suspend fun ensureFrembedDomain(): String {
        val resolved = domainResolver.resolve()
        mainUrl = resolved
        return resolved
    }

    internal suspend fun prepareDomain(): String = ensureFrembedDomain()

    override val mainPage = mainPageOf(
        "movie" to "Derniers films Frembed",
        "tv" to "Dernières séries Frembed",
    )

    private data class FrembedCataloguePage(
        val items: List<SearchResponse>,
        val totalPages: Int,
    )

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun tmdbUrl(
        path: String,
        params: Map<String, String?> = emptyMap(),
    ): String {
        val query = linkedMapOf(
            "api_key" to tmdbApiKey,
            "language" to "fr-FR",
            "include_adult" to "false",
        )

        params.forEach { (key, value) ->
            if (value != null) query[key] = value
        }

        return "$tmdbApi$path?" + query.entries.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
    }

    private fun poster(path: String?, size: String = "w500"): String? =
        path?.takeIf { it.isNotBlank() }?.let { "$tmdbImages/$size$it" }

    private fun year(date: String?): Int? =
        date?.take(4)?.toIntOrNull()

    private fun catalogUrl(type: String, id: Int): String =
        "$mainUrl/cloudstream/$type/$id"

    private fun JSONObject.stringOrNull(key: String): String? =
        optString(key, "").trim().takeIf { it.isNotEmpty() }

    private fun JSONArray.objects(): Sequence<JSONObject> = sequence {
        for (index in 0 until length()) {
            optJSONObject(index)?.let { yield(it) }
        }
    }

    private fun todayUtc(): String =
        SimpleDateFormat(
            "yyyy-MM-dd",
            Locale.US,
        ).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    private fun isFutureEpisode(
        airDate: String?,
        today: String,
    ): Boolean =
        airDate != null && airDate > today

    private suspend fun tmdbGet(
        path: String,
        params: Map<String, String?> = emptyMap(),
    ): JSONObject {
        val response = app.get(tmdbUrl(path, params), cacheTime = 0)
        return runCatching { JSONObject(response.text) }
            .getOrElse { throw ErrorLoadingException("Réponse TMDB invalide") }
    }

    private fun JSONObject.toSearchResponse(
        forcedType: String? = null,
    ): SearchResponse? {
        val mediaType = forcedType ?: stringOrNull("media_type") ?: return null
        if (mediaType != "movie" && mediaType != "tv") return null

        val id = optInt("id", 0).takeIf { it > 0 } ?: return null
        val itemName = if (mediaType == "movie") {
            stringOrNull("title")
        } else {
            stringOrNull("name")
        } ?: return null

        val itemYear = year(
            if (mediaType == "movie") stringOrNull("release_date")
            else stringOrNull("first_air_date")
        )

        val itemPoster = poster(stringOrNull("poster_path"))
        val itemScore = Score.from10(
            if (has("vote_average")) optDouble("vote_average") else null
        )

        return if (mediaType == "movie") {
            newMovieSearchResponse(
                name = itemName,
                url = catalogUrl(mediaType, id),
                type = TvType.Movie,
            ) {
                posterUrl = itemPoster
                year = itemYear
                score = itemScore
            }
        } else {
            newTvSeriesSearchResponse(
                name = itemName,
                url = catalogUrl(mediaType, id),
                type = TvType.TvSeries,
            ) {
                posterUrl = itemPoster
                year = itemYear
                score = itemScore
            }
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val type = if (request.data == "tv") "tv" else "movie"
        val catalogue = loadFrembedCatalogue(type, page)
        return newHomePageResponse(
            request,
            catalogue.items,
            page < catalogue.totalPages,
        )
    }

    /**
     * Frembed publishes its real catalogue in these two paginated pages. Using
     * them avoids both false positives from TMDB and one availability request
     * per title.
     */
    private suspend fun loadFrembedCatalogue(
        type: String,
        page: Int,
    ): FrembedCataloguePage {
        val firstOrigin = ensureFrembedDomain()
        fetchFrembedCatalogue(firstOrigin, type, page)?.let { return it }

        // A domain can become obsolete during the current application session.
        // Discard the RAM-only value, resolve again and retry once.
        domainResolver.invalidate(firstOrigin)
        val refreshedOrigin = ensureFrembedDomain()
        return fetchFrembedCatalogue(refreshedOrigin, type, page)
            ?: throw ErrorLoadingException("Catalogue Frembed inaccessible")
    }

    private suspend fun fetchFrembedCatalogue(
        origin: String,
        type: String,
        page: Int,
    ): FrembedCataloguePage? {
        // Use the documented JSON catalogue first. It exposes pagination
        // structurally and remains valid when the website layout changes.
        fetchFrembedCatalogueApi(origin, type, page)?.let { return it }

        val route = if (type == "tv") "/tv-show" else "/movies"
        val pageUrl = "$origin$route" +
            if (page > 1) "?page=$page" else ""

        val response = runCatching {
            app.get(
                url = pageUrl,
                headers = browserHeaders,
                referer = "$origin/",
                cacheTime = CATALOGUE_CACHE_SECONDS,
                timeout = SERIES_PAGE_TIMEOUT_SECONDS,
            )
        }.getOrNull() ?: return null

        if (response.okhttpResponse.code !in 200..299) return null

        val parsed = parseFrembedCatalogue(
            html = response.text,
            origin = origin,
            expectedType = type,
            page = page,
        ) ?: return null

        // Only the legacy HTML parser requires extractable items. The JSON
        // API above is allowed to return a genuinely empty catalogue page.
        if (parsed.items.isEmpty()) return null
        return parsed
    }

    private suspend fun fetchFrembedCatalogueApi(
        origin: String,
        type: String,
        page: Int,
    ): FrembedCataloguePage? {
        val endpoint = if (type == "tv") "tv" else "movies"
        val response = runCatching {
            app.get(
                url = "$origin/api/public/v1/$endpoint?limit=20&page=$page",
                headers = browserHeaders + ("Accept" to "application/json"),
                referer = "$origin/api-docs",
                cacheTime = CATALOGUE_CACHE_SECONDS,
                timeout = CATALOGUE_TIMEOUT_SECONDS,
            )
        }.getOrNull() ?: return null

        if (response.okhttpResponse.code !in 200..299) return null
        val payload = runCatching { JSONObject(response.text) }.getOrNull()
            ?: return null
        if (payload.has("status") && payload.optInt("status", 200) !in 200..299) {
            return null
        }
        val result = payload.optJSONObject("result") ?: return null
        val items = result.optJSONArray("items") ?: return null
        val totalPages = result.optInt("totalPages", page).coerceAtLeast(page)
        val results = LinkedHashMap<String, SearchResponse>()

        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val tmdbId = item.optString("tmdb").toIntOrNull()
                ?.takeIf { it > 0 } ?: continue
            val title = item.optString("title").takeIf(String::isNotBlank)
                ?: continue
            val year = item.optString("year").toIntOrNull()
            val posterUrl = item.optString("poster")
                .takeIf { it.startsWith("https://") }

            val search = if (type == "tv") {
                newTvSeriesSearchResponse(
                    name = title,
                    url = catalogUrl("tv", tmdbId),
                    type = TvType.TvSeries,
                ) {
                    this.posterUrl = posterUrl
                    this.year = year
                }
            } else {
                newMovieSearchResponse(
                    name = title,
                    url = catalogUrl("movie", tmdbId),
                    type = TvType.Movie,
                ) {
                    this.posterUrl = posterUrl
                    this.year = year
                }
            }
            // /tv lists one item per episode; CloudStream's catalogue needs
            // one entry per series.
            results.putIfAbsent(search.url, search)
        }

        // A non-empty API page whose entries are all unparseable is a schema
        // incompatibility, not an empty catalogue. Try legacy HTML instead.
        if (items.length() > 0 && results.isEmpty()) return null
        return FrembedCataloguePage(results.values.toList(), totalPages)
    }

    private fun parseFrembedCatalogue(
        html: String,
        origin: String,
        expectedType: String,
        page: Int,
    ): FrembedCataloguePage? {
        // Legacy HTML fallback only: never invalidate a page because its
        // visible pagination label or announcement text has changed.
        val expectedRoute = if (expectedType == "tv") "tv-show" else "movies"
        val results = LinkedHashMap<String, SearchResponse>()

        for (anchor in ANCHOR_REGEX.findAll(html)) {
            val href = decodeHtml(anchor.groupValues[1]).trim()
            val uri = runCatching { URI(origin).resolve(href) }.getOrNull() ?: continue
            val pathMatch = CATALOGUE_ITEM_PATH.matchEntire(uri.path ?: "") ?: continue
            if (!pathMatch.groupValues[1].equals(expectedRoute, ignoreCase = true)) continue

            val tmdbId = pathMatch.groupValues[3].toIntOrNull()
                ?.takeIf { it > 0 }
                ?: continue
            val body = anchor.groupValues[2]
            val imageTag = IMAGE_REGEX.find(body)?.value.orEmpty()
            val slug = pathMatch.groupValues[2]

            val title = attribute(imageTag, "alt")
                ?.let(::decodeHtml)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: slugToTitle(slug)

            val rawPoster = sequenceOf("src", "data-src", "data-lazy-src")
                .mapNotNull { attribute(imageTag, it) }
                .firstOrNull { it.isNotBlank() }
            val posterUrl = rawPoster?.let { resolveUrl("$origin/", decodeHtml(it)) }

            val itemText = decodeHtml(TAG_REGEX.replace(body, " "))
            val itemYear = YEAR_REGEX.find(itemText)?.value?.toIntOrNull()
            val item = if (expectedType == "movie") {
                newMovieSearchResponse(
                    name = title,
                    url = catalogUrl("movie", tmdbId),
                    type = TvType.Movie,
                ) {
                    this.posterUrl = posterUrl
                    year = itemYear
                }
            } else {
                newTvSeriesSearchResponse(
                    name = title,
                    url = catalogUrl("tv", tmdbId),
                    type = TvType.TvSeries,
                ) {
                    this.posterUrl = posterUrl
                    year = itemYear
                }
            }

            results.putIfAbsent(item.url, item)
        }

        // Do not require a literal "Page X / Y" string. Infer the next page
        // from navigation hrefs, independently of their visible text/classes.
        val hasNextHref = ANCHOR_REGEX.findAll(html).any { anchor ->
            val href = decodeHtml(anchor.groupValues[1]).trim()
            val url = runCatching { URI(origin).resolve(href) }.getOrNull()
            val query = url?.rawQuery.orEmpty()
            query.split('&').any { part ->
                val pair = part.split('=', limit = 2)
                pair.size == 2 && pair[0].equals("page", ignoreCase = true) &&
                    pair[1].toIntOrNull() == page + 1
            }
        }
        return FrembedCataloguePage(
            results.values.toList(),
            if (hasNextHref) page + 1 else page,
        )
    }

    private fun attribute(tag: String, name: String): String? =
        Regex(
            """(?i)\b${Regex.escape(name)}\s*=\s*[\"']([^\"']*)[\"']""",
        ).find(tag)?.groupValues?.getOrNull(1)

    private fun titleToSlug(title: String): String =
        java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFD)
            .replace(Regex("[\u0300-\u036f]"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "cloudstream" }

    private fun slugToTitle(slug: String): String =
        runCatching { URLDecoder.decode(slug, "UTF-8") }
            .getOrDefault(slug)
            .replace('-', ' ')
            .trim()
            .split(Regex("\\s+"))
            .joinToString(" ") { word ->
                word.replaceFirstChar { first ->
                    if (first.isLowerCase()) first.titlecase(Locale.FRENCH)
                    else first.toString()
                }
            }

    private fun decodeHtml(value: String): String {
        var decoded = value
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)

        decoded = HEX_ENTITY_REGEX.replace(decoded) { match ->
            match.groupValues[1].toIntOrNull(16)
                ?.let { Character.toChars(it).concatToString() }
                ?: match.value
        }
        return DECIMAL_ENTITY_REGEX.replace(decoded) { match ->
            match.groupValues[1].toIntOrNull()
                ?.let { Character.toChars(it).concatToString() }
                ?: match.value
        }
    }

    /**
     * Search is about title *presence*, not the available playback servers.
     * The public catalogue reports whether a title exists on Frembed; we do
     * NOT query free servers or the VIP /check endpoint while typing a search.
     * Detailed free/VIP and episode availability stays in load()/loadLinks().
     */
    private suspend fun isTitleInFreeCatalogue(origin: String, item: JSONObject): Boolean? {
        val type = item.stringOrNull("media_type") ?: return false
        if (type != "movie" && type != "tv") return false
        val id = item.optInt("id", 0).takeIf { it > 0 } ?: return false
        val route = if (type == "movie") "movies" else "tv"
        val response = try {
            app.get(
                url = "$origin/api/public/v1/$route/$id",
                headers = browserHeaders + ("Accept" to "application/json"),
                referer = "$origin/api-docs",
                cacheTime = SEARCH_TITLE_CACHE_SECONDS,
                timeout = SEARCH_TITLE_TIMEOUT_SECONDS,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(LOG_TAG, "Catalogue $type/$id temporairement inaccessible", error)
            return null
        }
        if (response.okhttpResponse.code !in 200..299) return null
        val payload = runCatching { JSONObject(response.text) }.getOrNull() ?: return null
        if (payload.has("status") && payload.optInt("status", 200) !in 200..299) return null
        val result = payload.optJSONObject("result") ?: return null

        // The public API documents total for films, totalItems for TV.
        // Both count catalogue entries, not the available free/VIP players.
        val countKeys = if (type == "movie") {
            listOf("total", "totalItems")
        } else {
            listOf("totalItems", "total")
        }
        for (key in countKeys) {
            if (result.has(key) && !result.isNull(key)) {
                val count = result.optString(key).toIntOrNull()
                if (count != null) return count > 0
            }
        }
        // A non-empty public catalogue entry is also authoritative when
        // the response shape omits totals. Unknown schema != no title.
        val items = result.optJSONArray("items")
        if (items != null) return items.length() > 0
        return null
    }

    /**
     * Include VIP-only titles without making a separate VIP check per search
     * result. One published VIP catalogue query covers the entire search.
     * This is a title-membership query, never a request for playable links.
     */
    private suspend fun vipCatalogueIdsForSearch(origin: String, query: String): Set<Int>? {
        val response = try {
            app.get(
                url = "$origin/api/public/vip-catalog?type=all&q=${encode(query.take(80))}&page=1&perPage=100",
                headers = browserHeaders + ("Accept" to "application/json"),
                referer = "$origin/premium-webmaster/catalogue",
                cacheTime = SEARCH_TITLE_CACHE_SECONDS,
                timeout = SEARCH_TITLE_TIMEOUT_SECONDS,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(LOG_TAG, "Catalogue des titres VIP temporairement inaccessible", error)
            return null
        }
        if (response.okhttpResponse.code !in 200..299) return null
        val payload = runCatching { JSONObject(response.text) }.getOrNull() ?: return null
        if (payload.has("status") && payload.optInt("status", 200) !in 200..299) return null
        val result = payload.optJSONObject("result")
        val data = payload.optJSONObject("data")
        val arrays = listOfNotNull(
            result?.optJSONArray("items"), result?.optJSONArray("results"),
            result?.optJSONArray("data"), data?.optJSONArray("items"),
            data?.optJSONArray("results"), payload.optJSONArray("items"),
            payload.optJSONArray("results"), payload.optJSONArray("data"),
        )
        val entries = arrays.firstOrNull() ?: return null
        val ids = HashSet<Int>()
        for (entry in entries.objects()) {
            val id = sequenceOf("tmdb", "tmdbId", "tmdb_id")
                .map { entry.optString(it).toIntOrNull() }
                .firstOrNull { it != null && it > 0 }
            if (id != null) ids += id
        }
        Log.i(LOG_TAG, "Recherche: ${ids.size} titre(s) dans le catalogue VIP")
        return ids
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        if (query.isBlank()) return@coroutineScope emptyList()
        // TMDB search does not depend on Frembed's current domain; resolve
        // them concurrently rather than waiting for two networks in series.
        val originTask = async { ensureFrembedDomain() }
        val root = tmdbGet(
            "/search/multi",
            mapOf("query" to query, "page" to "1"),
        )
        val results = (root.optJSONArray("results") ?: JSONArray())
            .objects()
            .filter { it.stringOrNull("media_type") == "movie" ||
                it.stringOrNull("media_type") == "tv" }
            .distinctBy { "${it.stringOrNull("media_type")}:${it.optInt("id", 0)}" }
            .toList()
        if (results.isEmpty()) {
            originTask.cancel()
            return@coroutineScope emptyList()
        }
        val origin = originTask.await()

        // One VIP catalogue request for the entire query. Title-presence
        // checks (free catalogue) run in parallel, NOT in successive batches.
        val vipCatalogue = async { vipCatalogueIdsForSearch(origin, query) }
        val slots = Semaphore(SEARCH_TITLE_CONCURRENCY)
        val membership = results.map { item ->
            async {
                slots.withPermit { isTitleInFreeCatalogue(origin, item) }
            }
        }.awaitAll()
        // If every title is already confirmed in the public catalogue,
        // there is no need to delay results for an optional VIP-only lookup.
        val vipIds = if (membership.all { it == true }) {
            vipCatalogue.cancel()
            emptySet<Int>()
        } else vipCatalogue.await()
        if (membership.all { it == null } && vipIds == null) {
            throw ErrorLoadingException("Catalogues Frembed temporairement inaccessibles")
        }
        val output = ArrayList<SearchResponse>(results.size)
        results.forEachIndexed { index, item ->
            val id = item.optInt("id", 0)
            val free = membership[index]
            val vip = vipIds?.contains(id) == true
            if (free == true || vip) item.toSearchResponse()?.let(output::add)
        }
        Log.i(LOG_TAG, "Recherche '$query' : ${output.size}/${results.size} titres Frembed " +
            "(catalogue VIP=${if (vipIds == null) "indisponible" else "disponible"})")
        output.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        ensureFrembedDomain()

        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val publicItem = CATALOGUE_ITEM_PATH.matchEntire(path)
        val legacy = Regex("""/cloudstream/(movie|tv)/(\d+)/?""").matchEntire(path)
        val type = when {
            publicItem != null -> if (publicItem.groupValues[1].equals("movies", true)) "movie" else "tv"
            legacy != null -> legacy.groupValues[1]
            else -> throw ErrorLoadingException("URL Frembed invalide")
        }
        val tmdbId = (publicItem?.groupValues?.get(3) ?: legacy?.groupValues?.get(2))
            ?.toIntOrNull()?.takeIf { it > 0 } ?: throw ErrorLoadingException("TMDB ID invalide")

        val details = tmdbGet("/$type/$tmdbId")

        val title = if (type == "movie") {
            details.stringOrNull("title")
        } else {
            details.stringOrNull("name")
        } ?: throw ErrorLoadingException("Titre introuvable")

        val releaseYear = year(
            if (type == "movie") details.stringOrNull("release_date")
            else details.stringOrNull("first_air_date")
        )

        val commonPoster = poster(details.stringOrNull("poster_path"))
        val backdrop = poster(details.stringOrNull("backdrop_path"), "w1280")
        val plotText = details.stringOrNull("overview")
        val scoreValue = Score.from10(
            if (details.has("vote_average")) details.optDouble("vote_average") else null
        )
        val tags = (details.optJSONArray("genres") ?: JSONArray())
            .objects()
            .mapNotNull { it.stringOrNull("name") }
            .toList()

        return if (type == "movie") {
            val playback = FrembedPlaybackRequest(
                tmdbId = tmdbId,
                type = "movie",
                players = fetchMoviePlayers(tmdbId),
                slug = publicItem?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
                    ?: titleToSlug(title),
            )

            newMovieLoadResponse(
                name = title,
                url = url,
                type = TvType.Movie,
                dataUrl = playback.encode(),
            ) {
                posterUrl = commonPoster
                backgroundPosterUrl = backdrop
                year = releaseYear
                plot = plotText
                this.tags = tags
                duration = details.optInt("runtime", 0).takeIf { it > 0 }
                score = scoreValue
            }
        } else {
            val seasons = (details.optJSONArray("seasons") ?: JSONArray())
                .objects()
                .filter { it.optInt("episode_count", 0) > 0 }
                .sortedBy { it.optInt("season_number", 0) }
                .toList()

            val today = todayUtc()
            val episodes = ArrayList<com.lagradost.cloudstream3.Episode>()
            var hasAvailableEpisode = false
            val siteAvailability = fetchSeriesAvailability(tmdbId)

            for (season in seasons) {
                val seasonNumber = season.optInt("season_number", 0)
                val episodeCount = season.optInt("episode_count", 0)
                val seasonPoster = poster(season.stringOrNull("poster_path"))
                val seasonAvailability = siteAvailability?.get(seasonNumber)
                    ?: fetchSeasonAvailability(tmdbId, seasonNumber)
                    ?: if (siteAvailability != null) emptyMap() else null

                val seasonDetails = runCatching {
                    tmdbGet("/tv/$tmdbId/season/$seasonNumber")
                }.getOrNull()

                val metadataByEpisode =
                    (seasonDetails?.optJSONArray("episodes") ?: JSONArray())
                        .objects()
                        .associateBy { it.optInt("episode_number", 0) }

                for (episodeNumber in 1..episodeCount) {
                    val metadata = metadataByEpisode[episodeNumber]
                    val airDate = metadata?.stringOrNull("air_date")
                    val future = isFutureEpisode(airDate, today)

                    val request = FrembedPlaybackRequest(tmdbId, "tv", seasonNumber, episodeNumber)
                    val players = if (seasonAvailability != null) {
                        seasonAvailability[episodeNumber] ?: FrembedPlayers(free = false, vip = false)
                    } else {
                        FrembedPlayers(free = fetchSeriesServers(request).isNotEmpty())
                    }
                    val playback = request.copy(
                        players = players,
                        slug = publicItem?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
                            ?: titleToSlug(title),
                    )
                    val availableOnFrembed = players.available

                    if (availableOnFrembed) {
                        hasAvailableEpisode = true
                    } else if (!future) {
                        // An already-aired episode with no Frembed server does
                        // not belong in the Frembed provider.
                        continue
                    }

                    val episodeTitle = metadata
                        ?.stringOrNull("name")
                        ?.takeIf { it.isNotBlank() }
                        ?: "Épisode $episodeNumber"

                    val episodePoster = poster(
                        metadata?.stringOrNull("still_path"),
                        "w500",
                    ) ?: seasonPoster

                    val episodeOverview = metadata
                        ?.stringOrNull("overview")
                        ?.takeIf { it.isNotBlank() }

                    episodes += newEpisode(
                        url = playback.encode(),
                        initializer = {
                            name = when {
                                availableOnFrembed -> episodeTitle
                                else -> {
                                    val dateLabel = airDate?.let { " · $it" }.orEmpty()
                                    "⏳ À venir · $episodeTitle$dateLabel"
                                }
                            }
                            this.season = seasonNumber
                            episode = episodeNumber
                            posterUrl = episodePoster
                            description = if (availableOnFrembed) {
                                episodeOverview
                            } else {
                                listOfNotNull(
                                    airDate?.let { "Prévu le $it" },
                                    episodeOverview,
                                ).joinToString("\n\n").ifBlank {
                                    "Épisode à venir"
                                }
                            }
                        },
                        fix = false,
                    )
                }
            }

            // A direct/catalog URL must not expose a TMDB-only series as a
            // Frembed title. Future placeholders are shown only once Frembed
            // already has at least one real episode for the series.
            if (!hasAvailableEpisode) {
                throw ErrorLoadingException("Série indisponible sur Frembed")
            }

            newTvSeriesLoadResponse(
                name = title,
                url = url,
                type = TvType.TvSeries,
                episodes = episodes,
            ) {
                posterUrl = commonPoster
                backgroundPosterUrl = backdrop
                year = releaseYear
                plot = plotText
                this.tags = tags
                score = scoreValue
            }
        }
    }

    private fun moviePageUrl(tmdbId: Int): String =
        "$mainUrl/films?id=$tmdbId"

    private fun movieInfoUrl(tmdbId: Int): String =
        "$mainUrl/api/films?id=$tmdbId&idType=tmdb"

    private fun seriesApiUrl(request: FrembedPlaybackRequest): String? {
        val season = request.season ?: return null
        val episode = request.episode ?: return null

        return "$mainUrl/api/public/v1/tv/${request.tmdbId}" +
            "?sa=$season&epi=$episode"
    }

    private fun seriesInfoUrl(request: FrembedPlaybackRequest): String? {
        val season = request.season ?: return null
        val episode = request.episode ?: return null

        return "$mainUrl/api/series?id=${request.tmdbId}" +
            "&sa=$season&epi=$episode&idType=tmdb"
    }

    private fun seriesPageUrl(request: FrembedPlaybackRequest): String? {
        val season = request.season ?: return null
        val episode = request.episode ?: return null

        return "$mainUrl/series?id=${request.tmdbId}&sa=$season&epi=$episode"
    }

    private suspend fun publicMetadata(path: String): String? {
        val response = runCatching {
            app.get(
                url = mainUrl + path,
                cacheTime = SERIES_PAGE_CACHE_SECONDS,
                timeout = CATALOGUE_TIMEOUT_SECONDS,
            )
        }.getOrNull() ?: return null
        return if (response.okhttpResponse.isSuccessful) response.text else null
    }

    private suspend fun fetchVipAvailability(tmdbId: Int, type: String): Boolean? =
        publicMetadata("/api/vip/check?tmdb=$tmdbId&type=$type")?.let { body ->
            runCatching { JSONObject(body).flag("available") }.getOrNull()
        }

    private suspend fun fetchMoviePlayers(tmdbId: Int): FrembedPlayers = coroutineScope {
        val free = async {
            publicMetadata("/api/public/v1/movies/$tmdbId")?.let { body ->
                runCatching { FrembedAvailability.inMovieCatalogue(JSONObject(body), tmdbId) }.getOrNull()
            }
        }
        val vip = async { fetchVipAvailability(tmdbId, "movie") }
        FrembedPlayers(free = free.await(), vip = vip.await())
    }

    private suspend fun fetchSeriesAvailability(tmdbId: Int): Map<Int, Map<Int, FrembedPlayers>>? =
        publicMetadata("/tv-show/cloudstream/$tmdbId")?.let(FrembedAvailability::fromTitle)

    private suspend fun fetchSeasonAvailability(tmdbId: Int, season: Int): Map<Int, FrembedPlayers>? =
        publicMetadata("/api/public/tv-show/$tmdbId/season/$season")?.let { body ->
            runCatching { FrembedAvailability.episodes(JSONArray(body)) }.getOrNull()
        }

    private fun seriesEmbedUrl(request: FrembedPlaybackRequest): String? {
        val season = request.season ?: return null
        val episode = request.episode ?: return null

        return "$mainUrl/embed/serie/${request.tmdbId}?sa=$season&epi=$episode"
    }

    private fun streamUrl(rawUrl: String): String? =
        resolveUrl("$mainUrl/", rawUrl)

    private data class FrembedServer(
        val label: String,
        val slug: String,
        val lang: String,
        val url: String,
        val hostName: String? = null,
    ) {
        fun isUqload(): Boolean = FrembedUqloadMediaPolicy.isUqload(url, slug, label, hostName)
    }

    private fun namedServers(root: JSONObject): LinkedHashMap<String, FrembedServer> {
        val result = LinkedHashMap<String, FrembedServer>()
        val links = root.optJSONArray("links") ?: return result
        for (index in 0 until links.length()) {
            val item = links.optJSONObject(index) ?: continue
            val url = item.stringOrNull("url")?.let(::streamUrl) ?: continue
            val host = item.optJSONObject("host")
            val hostName = host?.stringOrNull("name")
            val hostSlug = host?.stringOrNull("slug")
            val label = item.stringOrNull("label") ?: hostName ?: hostSlug ?: "Serveur ${index + 1}"
            result[url] = FrembedServer(
                label = label,
                slug = hostSlug ?: hostName ?: label.lowercase(),
                lang = item.stringOrNull("lang")?.uppercase() ?: "VF",
                url = url,
                hostName = hostName,
            )
        }
        return result
    }

    private suspend fun fetchMovieServers(tmdbId: Int): List<FrembedServer> {
        val response = runCatching {
            app.get(
                url = movieInfoUrl(tmdbId),
                headers = browserHeaders,
                referer = moviePageUrl(tmdbId),
                cacheTime = 0,
            )
        }.getOrNull() ?: return emptyList()

        if (!response.okhttpResponse.isSuccessful) {
            Log.w(LOG_TAG, "Liste des serveurs inaccessible (HTTP ${response.code})")
            response.body.close()
            return emptyList()
        }

        val root = runCatching { JSONObject(response.text) }.getOrNull()
            ?: return emptyList()

        return parseServers(root)
    }

    private suspend fun fetchSeriesServers(
        request: FrembedPlaybackRequest,
    ): List<FrembedServer> {
        // Season flags may be stale. Always check actual server listings before
        // falling back to the visible VIP browser (notably Dr. Stone season 4).
        val referer = seriesCataloguePageUrls(request).firstOrNull()
            ?: seriesPageUrl(request)
            ?: "$mainUrl/"
        val endpoints = listOfNotNull(
            seriesApiUrl(request), // Current public endpoint, previously never used.
            seriesInfoUrl(request), // Compatibility with older Frembed deployments.
        ).distinct()

        for (infoUrl in endpoints) {
            val response = runCatching {
                app.get(
                    url = infoUrl,
                    headers = browserHeaders,
                    referer = referer,
                    cacheTime = 0,
                )
            }.onFailure { error ->
                Log.w(LOG_TAG, "Serveurs gratuits série: requête échouée", error)
            }.getOrNull() ?: continue

            if (!response.okhttpResponse.isSuccessful) {
                Log.i(LOG_TAG, "Serveurs gratuits série HTTP ${response.code} route=${URI(infoUrl).path}")
                response.body.close()
                continue
            }

            val root = runCatching { JSONObject(response.text) }.getOrNull()
                ?: continue
            val servers = parseServers(root).ifEmpty {
                listOfNotNull(root.optJSONObject("result"), root.optJSONObject("data"))
                    .flatMap(::parseServers)
                    .distinctBy(FrembedServer::url)
            }
            if (servers.isNotEmpty()) {
                Log.i(LOG_TAG, "Serveurs gratuits série: ${servers.size} route=${URI(infoUrl).path}")
                return servers
            }
        }

        // Some editions put the actual /api/stream?server=id:... addresses in
        // the page's Next.js data rather than in a JSON server list. Only use
        // links explicitly matching the requested TMDB / season / episode.
        val embedded = runCatching { fetchSeriesStreamUrls(request) }
            .onFailure { error -> Log.w(LOG_TAG, "Inspection HTML des lecteurs gratuits échouée", error) }
            .getOrDefault(emptyList())
        if (embedded.isNotEmpty()) {
            Log.i(LOG_TAG, "Serveurs gratuits série: ${embedded.size} liens embarqués")
        }
        return embedded.mapIndexed { index, url ->
            FrembedServer(
                label = "Serveur ${index + 1}",
                slug = "",
                lang = "VF",
                url = url,
            )
        }
    }

    private fun parseServers(root: JSONObject): List<FrembedServer> {
        val result = namedServers(root)

        // Compatibility fallback for older API responses.
        if (result.isEmpty()) {
            val suffixes = listOf(
                "" to "VF",
                "vostfr" to "VOSTFR",
                "vo" to "VO",
            )

            for ((suffix, lang) in suffixes) {
                for (serverIndex in 1..7) {
                    val key = "link$serverIndex$suffix"
                    val rawUrl = root.stringOrNull(key) ?: continue
                    val absoluteUrl = streamUrl(rawUrl) ?: continue

                    result[absoluteUrl] = FrembedServer(
                        label = "Serveur $serverIndex",
                        slug = "",
                        lang = lang,
                        url = absoluteUrl,
                    )
                }
            }

            root.stringOrNull("link")?.let { rawUrl ->
                streamUrl(rawUrl)?.let { absoluteUrl ->
                    result.putIfAbsent(
                        absoluteUrl,
                        FrembedServer(
                            label = "Serveur",
                            slug = "",
                            lang = root.stringOrNull("version") ?: "VF",
                            url = absoluteUrl,
                        ),
                    )
                }
            }
        }

        return result.values.toList()
    }

    private fun normalizeEscapes(value: String): String =
        value
            .replace("\\/", "/")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003d", "=", ignoreCase = true)
            .replace("\\u002f", "/", ignoreCase = true)
            .replace("\\x26", "&", ignoreCase = true)
            .replace("\\x3d", "=", ignoreCase = true)
            .replace("&amp;", "&")
            .replace("&#38;", "&")
            .replace("&#x26;", "&", ignoreCase = true)
            .trim()

    private fun resolveUrl(baseUrl: String, rawValue: String): String? {
        val value = normalizeEscapes(rawValue)
            .trim('"', '\'', ' ', '\t', '\r', '\n')
        if (value.isBlank()) return null

        val lower = value.lowercase()
        if (
            lower.startsWith("javascript:") ||
            lower.startsWith("data:") ||
            lower.startsWith("mailto:") ||
            lower.startsWith("#")
        ) return null

        return runCatching {
            val absolute = when {
                value.startsWith("//") -> "https:$value"
                value.startsWith("http://") || value.startsWith("https://") -> value
                else -> URI(baseUrl).resolve(value).toString()
            }

            val uri = URI(absolute)
            if (uri.scheme != "http" && uri.scheme != "https") null else absolute
        }.getOrNull()
    }

    private fun isIgnoredAsset(url: String): Boolean {
        val path = runCatching { URI(url).path ?: "" }.getOrDefault("")
            .substringBefore("?")
            .lowercase()

        return listOf(
            ".css", ".js", ".mjs", ".png", ".jpg", ".jpeg", ".webp",
            ".gif", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".map",
        ).any { path.endsWith(it) }
    }

    private fun directType(url: String): ExtractorLinkType? {
        val clean = url.substringBefore("?").substringBefore("#").lowercase()
        return when {
            clean.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            clean.endsWith(".mpd") -> ExtractorLinkType.DASH
            clean.endsWith(".mp4") ||
                clean.endsWith(".mkv") ||
                clean.endsWith(".webm") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun isSubtitle(url: String): Boolean {
        val clean = url.substringBefore("?").substringBefore("#").lowercase()
        return clean.endsWith(".vtt") ||
            clean.endsWith(".srt") ||
            clean.endsWith(".ass") ||
            clean.endsWith(".ssa")
    }

    private fun isFrembedTestVideoUrl(url: String): Boolean {
        val value = url.lowercase()
        return "frembed test-video" in value ||
            "frembed-test-video" in value ||
            "test-video" in value ||
            "test_video" in value
    }

    private fun hostName(url: String): String =
        runCatching {
            URI(url).host
                ?.removePrefix("www.")
                ?.substringBefore(".")
                ?.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase() else it.toString()
                }
        }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "Frembed"

    private fun isInterestingCandidate(url: String): Boolean {
        if (directType(url) != null || isSubtitle(url)) return true

        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        val frembedHost = runCatching { URI(mainUrl).host }.getOrNull()

        // Third-party hosts are useful because they are normally video servers.
        if (frembedHost != null && !host.equals(frembedHost, ignoreCase = true)) {
            return true
        }

        // On Frembed itself, only follow player/API-style routes. Never crawl
        // movie pages, navigation links, images, account pages, etc.
        val path = (uri.path ?: "").lowercase()
        return path.contains("/embed/") ||
            path.contains("/api/") ||
            path.contains("/player") ||
            path.contains("/stream") ||
            path.contains("/video")
    }

    private fun extractCandidateUrls(
        baseUrl: String,
        body: String,
    ): List<String> {
        val normalizedBody = normalizeEscapes(body)
        val rawValues = LinkedHashSet<String>()

        val patterns = listOf(
            Regex(
                """(?is)(?:src|data-src|data-url|data-link|data-player|data-embed)\s*=\s*["']([^"'<>]+)["']"""
            ),
            Regex(
                """(?is)["'](?:file|url|src|link|embed|player|stream|playlist)["']\s*:\s*["']([^"'<>]+)["']"""
            ),
            Regex(
                """(?is)(?:file|url|src|link|embed|player|stream|playlist)\s*[:=]\s*["']([^"'<>]+)["']"""
            ),
            Regex(
                """(?is)(?:fetch|axios\.get)\(\s*["']([^"'<>]+)["']"""
            ),
        )

        patterns.forEach { regex ->
            regex.findAll(normalizedBody).forEach { match ->
                match.groupValues.getOrNull(1)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { rawValues += it }
            }
        }

        Regex("""https?://[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
            .findAll(normalizedBody)
            .forEach { rawValues += it.value }

        return rawValues
            .mapNotNull { resolveUrl(baseUrl, it) }
            .filterNot(::isIgnoredAsset)
            .filterNot(::isFrembedTestVideoUrl)
            .filter(::isInterestingCandidate)
            .distinct()
            .take(40)
    }

    private fun extractSeriesStreamUrls(
        baseUrl: String,
        body: String,
        request: FrembedPlaybackRequest,
    ): List<String> {
        val normalized = normalizeEscapes(body)
        val expectedTmdb = request.tmdbId.toString()
        val expectedSeason = request.season?.toString() ?: return emptyList()
        val expectedEpisode = request.episode?.toString() ?: return emptyList()

        val result = LinkedHashSet<String>()

        // Current Frembed series player route observed in the browser:
        // /api/stream?type=serie&tmdb=1396&sa=1&epi=1&server=id:898
        Regex(
            """(?i)(?:https?://[^"'<>\\\s]+)?/api/stream\?[^"'<>\\\s]+"""
        ).findAll(normalized).forEach { match ->
            val absolute = resolveUrl(baseUrl, match.value) ?: return@forEach
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return@forEach
            val query = uri.rawQuery ?: return@forEach

            val params = query.split("&")
                .mapNotNull { part ->
                    val pieces = part.split("=", limit = 2)
                    if (pieces.size != 2) null
                    else pieces[0].lowercase() to pieces[1]
                }
                .toMap()

            if (
                params["type"]?.equals("serie", ignoreCase = true) == true &&
                params["tmdb"] == expectedTmdb &&
                params["sa"] == expectedSeason &&
                params["epi"] == expectedEpisode &&
                params["server"]?.startsWith("id:") == true
            ) {
                result += absolute
            }
        }

        return result.toList()
    }

    private fun seriesCataloguePageUrls(request: FrembedPlaybackRequest): List<String> {
        val slug = request.slug?.takeIf { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) }
            ?: "cloudstream"
        return listOf(
            "$mainUrl/animes/tv/$slug/${request.tmdbId}",
            "$mainUrl/tv-show/$slug/${request.tmdbId}",
            "$mainUrl/tv-show/cloudstream/${request.tmdbId}",
        ).distinct()
    }

    private suspend fun fetchSeriesStreamUrls(
        request: FrembedPlaybackRequest,
    ): List<String> {
        val result = LinkedHashSet<String>()
        val pages = seriesCataloguePageUrls(request) + listOfNotNull(seriesEmbedUrl(request))

        // Dr. Stone exposes every episode on the same catalogue page. The old
        // /series?id=... navigation is not a valid series page on this site.
        for (pageUrl in pages.distinct()) {
            val response = runCatching {
                app.get(
                    url = pageUrl,
                    headers = browserHeaders,
                    referer = "$mainUrl/",
                    cacheTime = 0,
                )
            }.getOrNull() ?: continue
            if (!response.okhttpResponse.isSuccessful) {
                response.body.close()
                continue
            }
            result += extractSeriesStreamUrls(pageUrl, response.text, request)
            if (result.isNotEmpty()) break
        }
        return result.toList()
    }

    private suspend fun resolveSeriesServerRedirect(
        serverUrl: String,
        request: FrembedPlaybackRequest,
    ): String? {
        val pageUrl = seriesPageUrl(request) ?: return null

        // Exact successful browser context supplied from DevTools:
        // Referer: /series?id=<tmdb>&sa=<season>&epi=<episode>
        // Sec-Fetch-Dest: iframe
        // Sec-Fetch-Mode: navigate
        // Sec-Fetch-Site: same-origin
        val response = runCatching {
            app.get(
                url = serverUrl,
                headers = streamNavigationHeaders,
                referer = pageUrl,
                allowRedirects = false,
                cacheTime = 0,
            )
        }.getOrNull() ?: return null

        if (response.okhttpResponse.code !in 300..399) return null

        return resolveLocation(
            requestUrl = serverUrl,
            location = response.headers["Location"],
        )
    }

    private suspend fun emitSeriesServer(
        server: FrembedServer,
        request: FrembedPlaybackRequest,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val target = FrembedUqloadMediaPolicy.directTarget(server.url, mainUrl, server.isUqload())
            ?: resolveSeriesServerRedirect(server.url, request)
            ?: return false

        if (isFrembedTestVideoUrl(target)) return false
        if (server.isUqload() || FrembedUqloadMediaPolicy.isUqloadUrl(target)) {
            return emitNativeUqload(target, server.lang, callback)
        }

        if (isSubtitle(target)) {
            subtitleCallback(newSubtitleFile("Frembed", target))
            return true
        }

        if (emitDirect(target, "", callback)) return true

        // The series API already tells us the authoritative host.slug.
        if (
            tryNamedHostExtractors(
                server = server,
                url = target,
                subtitleCallback = subtitleCallback,
                callback = callback,
            )
        ) {
            return true
        }

        if (tryKnownHostExtractorByUrl(target, subtitleCallback, callback)) {
            return true
        }

        if (tryCloudStreamExtractor(target, null, subtitleCallback, callback)) {
            return true
        }

        // Unknown hosts (the captured example also showed fanstream.buzz)
        // can still expose an iframe/direct media URL, so probe only that
        // resolved third-party target as a last fallback.
        return probeUrl(
            url = target,
            referer = "$mainUrl/",
            depth = 0,
            visited = LinkedHashSet(),
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    private fun resolveLocation(
        requestUrl: String,
        location: String?,
    ): String? =
        location?.let { resolveUrl(requestUrl, it) }

    private suspend fun resolveMovieServerRedirect(
        serverUrl: String,
        tmdbId: Int,
    ): String? {
        val filmPage = moviePageUrl(tmdbId)

        // Prime the Frembed session first. In a browser this page is loaded
        // before the iframe navigation and may establish harmless session
        // cookies used by Next/Frembed. The shared CloudStream HTTP client can
        // retain any cookies set by the site; none are hard-coded.
        runCatching {
            app.get(
                url = filmPage,
                headers = browserHeaders,
                referer = "$mainUrl/",
                cacheTime = 0,
            )
        }

        val response = runCatching {
            app.get(
                url = serverUrl,
                headers = streamNavigationHeaders,
                referer = filmPage,
                allowRedirects = false,
                cacheTime = 0,
            )
        }.getOrNull() ?: return null

        if (response.okhttpResponse.code !in 300..399) return null

        return resolveLocation(
            requestUrl = serverUrl,
            location = response.headers["Location"],
        )
    }

    private suspend fun emitMovieServer(
        server: FrembedServer,
        tmdbId: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // Current Frembed movie flow:
        // film page -> iframe /api/stream?... -> HTTP 302 -> host embed.
        val target = FrembedUqloadMediaPolicy.directTarget(server.url, mainUrl, server.isUqload())
            ?: resolveMovieServerRedirect(server.url, tmdbId)
            ?: return false
        if (server.isUqload() || FrembedUqloadMediaPolicy.isUqloadUrl(target)) {
            return emitNativeUqload(target, server.lang, callback)
        }

        if (isSubtitle(target)) {
            subtitleCallback(newSubtitleFile("${server.lang} · ${server.label}", target))
            return true
        }

        // Frembed answers /api/stream with Referrer-Policy: same-origin.
        // The 302 target is cross-origin (Voe/Dood/etc.), so the browser
        // does NOT forward the Frembed film page as Referer to that host.
        if (emitDirect(target, "", callback)) return true

        // Frembed gives us the host slug in links[] (voe/dood/...).
        // Dispatch by that host name first, bypassing CloudStream's domain-based
        // selector which can miss current mirror domains.
        if (
            tryNamedHostExtractors(
                server = server,
                url = target,
                subtitleCallback = subtitleCallback,
                callback = callback,
            )
        ) return true

        // Unknown/new hosts still get CloudStream's normal domain-based fallback.
        return tryCloudStreamExtractor(
            url = target,
            referer = null,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    private suspend fun emitNativeUqload(
        url: String,
        lang: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (isFrembedTestVideoUrl(url)) return false
        Log.i(LOG_TAG, "Résolution native Uqload host=${hostName(url)}")
        val media = FrembedUqloadResolver.resolve(url, browserHeaders) ?: return false
        // CloudStream favourites are keyed by ExtractorLink.source, NOT its
        // display name. Different full video files for VF and VO cannot be
        // passed as alternate *audio-only* tracks. Keep an unambiguous default:
        // favourite "Uqload" always means explicitly tagged VF, regardless
        // of which concurrent resolver finishes first.
        val language = lang.trim().uppercase()
        val source = when (language) {
            "VF", "VFF", "VFQ" -> "Uqload"
            "VO" -> "Uqload VO"
            "VOSTFR" -> "Uqload VOSTFR"
            else -> "Uqload langue inconnue"
        }
        callback(newExtractorLink(
            source = source,
            name = "Uqload · ${language.ifBlank { "Langue inconnue" }}",
            url = media.url,
            type = media.type,
        ) {
            referer = media.referer
            headers = media.headers
            quality = getQualityFromName(qualityName(media.url))
        })
        return true
    }

    private fun qualityName(url: String): String? =
        Regex("""(?i)(2160|1440|1080|720|480|360)p?""")
            .find(url)
            ?.groupValues
            ?.getOrNull(1)

    private suspend fun emitDirect(
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (isFrembedTestVideoUrl(url)) return false
        val type = directType(url) ?: return false

        callback(
            newExtractorLink(
                source = "Frembed",
                name = "Frembed · ${hostName(url)}",
                url = url,
                type = type,
            ) {
                this.referer = referer
                quality = getQualityFromName(qualityName(url))
                headers = browserHeaders
            },
        )
        return true
    }

    private fun rejectNativeLink(link: ExtractorLink): Boolean {
        // Never filter by host name, extractor label or hard-coded quality.
        // NativeAudioSelection inspects the actual media and chooses one candidate
        // for each player, rejecting only demonstrably silent renditions.

        // Reject unvalidated Uqload links returned by generic extractors.
        // The dedicated resolver emits validated media directly.
        if (FrembedUqloadMediaPolicy.isUqloadName(link.source) || FrembedUqloadMediaPolicy.isUqloadName(link.name) ||
            FrembedUqloadMediaPolicy.isUqloadUrl(link.url) || FrembedUqloadMediaPolicy.isUqloadUrl(link.referer)) return true
        val value = "${link.source} ${link.name} ${link.url}".lowercase()
        return "frembed test-video" in value ||
            "frembed test video" in value ||
            "test-video" in value
    }

    private fun normalizeExtractorName(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }

    private fun knownHostSlug(url: String): String? {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull()
            ?: return null

        return when {
            host == "voe.sx" || host.startsWith("voe.") || ".voe." in host -> "voe"
            "dood" in host -> "dood"
            "streamtape" in host -> "streamtape"
            "vidmoly" in host -> "vidmoly"
            "filemoon" in host -> "filemoon"
            else -> null
        }
    }

    private suspend fun tryKnownHostExtractorByUrl(
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (FrembedUqloadMediaPolicy.isUqloadHost(url)) {
            return emitNativeUqload(url, "", callback)
        }
        val slug = knownHostSlug(url) ?: return false

        return tryNamedHostExtractors(
            server = FrembedServer(
                label = slug,
                slug = slug,
                lang = "",
                url = url,
            ),
            url = url,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    private suspend fun tryNamedHostExtractors(
        server: FrembedServer,
        url: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (server.isUqload() || FrembedUqloadMediaPolicy.isUqloadUrl(url)) {
            return emitNativeUqload(url, server.lang, callback)
        }
        val hostKey = normalizeExtractorName(server.slug)
            .ifBlank { normalizeExtractorName(server.label) }

        if (hostKey.isBlank()) return false

        // CloudStream's normal loadExtractor() first matches by extractor.mainUrl.
        // Frembed already tells us the actual host (voe/dood/...), so call
        // matching extractors directly and bypass stale/missing domain aliases.
        for (index in extractorApis.lastIndex downTo 0) {
            val extractor = extractorApis[index]
            val extractorKey = normalizeExtractorName(extractor.name)

            val matchesHost =
                extractorKey == hostKey ||
                    extractorKey.contains(hostKey) ||
                    hostKey.contains(extractorKey)

            if (!matchesHost) continue

            val candidates = mutableListOf<ExtractorLink>()
            try {
                extractor.getUrl(
                    url = url,
                    referer = null,
                    subtitleCallback = subtitleCallback,
                    callback = { link ->
                        if (!rejectNativeLink(link)) candidates.add(link)
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Try another registered extractor if this one failed.
            } catch (_: LinkageError) {
                // An incompatible optional extractor must not crash all sources.
            }

            val selected = NativeAudioSelection.best(candidates)
            if (selected != null) {
                callback(selected)
                return true
            }
        }

        return false
    }

    private suspend fun tryCloudStreamExtractor(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (FrembedUqloadMediaPolicy.isUqloadUrl(url)) return false
        val candidates = mutableListOf<ExtractorLink>()
        try {
            loadExtractor(
                url = url,
                referer = referer,
                subtitleCallback = subtitleCallback,
                callback = { link ->
                    // Keep the existing safety checks for invalid test assets.
                    if (!rejectNativeLink(link)) candidates.add(link)
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Fail independently of the VIP WebView and other free hosts.
        } catch (_: LinkageError) {
            // Some CloudStream variants expose incompatible extractor classes.
        }

        val selected = NativeAudioSelection.best(candidates) ?: return false
        callback(selected)
        return true
    }

    private suspend fun probeUrl(
        url: String,
        referer: String,
        depth: Int,
        visited: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (depth > 3 || !visited.add(url)) return false
        if (FrembedUqloadMediaPolicy.isUqloadHost(url)) return emitNativeUqload(url, "", callback)

        if (isSubtitle(url)) {
            subtitleCallback(newSubtitleFile("Frembed", url))
            return true
        }

        if (emitDirect(url, referer, callback)) return true

        val host = runCatching { URI(url).host }.getOrNull()
        val frembedHost = runCatching { URI(mainUrl).host }.getOrNull()

        if (
            host != null &&
            frembedHost != null &&
            !host.equals(frembedHost, ignoreCase = true)
        ) {
            if (tryKnownHostExtractorByUrl(url, subtitleCallback, callback)) {
                return true
            }

            if (tryCloudStreamExtractor(url, referer, subtitleCallback, callback)) {
                return true
            }
        }

        val response = runCatching {
            app.get(
                url = url,
                headers = browserHeaders,
                referer = referer,
                allowRedirects = false,
                cacheTime = 0,
            )
        }.getOrNull() ?: return false

        val code = response.okhttpResponse.code

        if (code in 300..399) {
            val redirected = resolveLocation(url, response.headers["Location"])
                ?: return false

            if (FrembedUqloadMediaPolicy.isUqloadHost(redirected)) return emitNativeUqload(redirected, "", callback)
            if (emitDirect(redirected, url, callback)) return true

            if (
                tryKnownHostExtractorByUrl(
                    redirected,
                    subtitleCallback,
                    callback,
                )
            ) return true

            if (
                tryCloudStreamExtractor(
                    redirected,
                    url,
                    subtitleCallback,
                    callback,
                )
            ) return true

            return probeUrl(
                url = redirected,
                referer = url,
                depth = depth + 1,
                visited = visited,
                subtitleCallback = subtitleCallback,
                callback = callback,
            )
        }

        if (code !in 200..299) return false

        val contentType = response.headers["Content-Type"]
            ?.substringBefore(";")
            ?.trim()
            ?.lowercase()

        val responseType = when (contentType) {
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl" -> ExtractorLinkType.M3U8

            "application/dash+xml" -> ExtractorLinkType.DASH

            "video/mp4",
            "video/webm",
            "video/x-matroska" -> ExtractorLinkType.VIDEO

            else -> null
        }

        if (responseType != null) {
            callback(
                newExtractorLink(
                    source = "Frembed",
                    name = "Frembed · ${hostName(url)}",
                    url = url,
                    type = responseType,
                ) {
                    this.referer = referer
                    quality = getQualityFromName(qualityName(url))
                    headers = browserHeaders
                },
            )
            return true
        }

        val body = runCatching { response.text }.getOrDefault("")
        if (body.isBlank()) return false

        val candidates = extractCandidateUrls(url, body)
        if (candidates.isEmpty()) return false

        var emitted = false

        for (candidate in candidates) {
            if (candidate == url) continue
            if (FrembedUqloadMediaPolicy.isUqloadHost(candidate)) {
                emitted = emitNativeUqload(candidate, "", callback) || emitted
                continue
            }

            if (isSubtitle(candidate)) {
                subtitleCallback(newSubtitleFile("Frembed", candidate))
                emitted = true
                continue
            }

            if (emitDirect(candidate, url, callback)) {
                emitted = true
                continue
            }

            if (
                tryKnownHostExtractorByUrl(
                    candidate,
                    subtitleCallback,
                    callback,
                )
            ) {
                emitted = true
                continue
            }

            if (
                tryCloudStreamExtractor(
                    candidate,
                    url,
                    subtitleCallback,
                    callback,
                )
            ) {
                emitted = true
                continue
            }

            if (depth < 3) {
                val nested = probeUrl(
                    url = candidate,
                    referer = url,
                    depth = depth + 1,
                    visited = visited,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
                emitted = nested || emitted
            }
        }

        return emitted
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = supervisorScope {
        val lookupStart = android.os.SystemClock.elapsedRealtime()
        val request = FrembedPlaybackRequest.decode(data)
            ?: throw ErrorLoadingException("Données Frembed invalides")
        // An intermittent KeepLink/config timeout should not masquerade as an
        // immediate "no playable links" result. Retry discovery once without
        // guessing or hardcoding an alternate Frembed domain.
        try {
            ensureFrembedDomain()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(LOG_TAG, "Résolution du domaine échouée, seconde tentative", error)
            delay(1_000L)
            ensureFrembedDomain()
        }

        // CloudStream consumes each callback while loadLinks is still running.
        // Never delay an already resolved VIP behind failing free extractors.
        val emittedAny = AtomicBoolean(false)
        val callbackLock = Any()
        val emittedUrls = HashSet<String>()
        val liveLinkCallback: (ExtractorLink) -> Unit = { link ->
            synchronized(callbackLock) {
                // The same server can be reached through several free routes.
                val key = "${link.url}|${link.name}|${link.type}"
                if (emittedUrls.add(key)) {
                    callback(link)
                    emittedAny.set(true)
                    Log.i(LOG_TAG, "Source transmise immédiatement : ${link.name} host=${hostName(link.url)}")
                }
            }
        }
        val liveSubtitleCallback: (SubtitleFile) -> Unit = { subtitle ->
            synchronized(callbackLock) { subtitleCallback(subtitle) }
        }

        // Trust an explicit VIP=false published by Frembed for this exact item.
        // An unknown flag is NOT equivalent to false: check the official site
        // endpoint once before deciding. If that check is unavailable, retain
        // the v61 resilience (attempt the player rather than inventing 'absent').
        // The free resolver remains independent and runs concurrently.
        val vipJob = async {
            try {
                val siteVip = when (request.players.vip) {
                    true -> true
                    false -> false
                    null -> if (request.type == "movie") {
                        fetchVipAvailability(request.tmdbId, "movie")
                    } else {
                        val season = request.season
                        val episode = request.episode
                        if (season != null && episode != null) {
                            fetchSeasonAvailability(request.tmdbId, season)?.get(episode)?.vip
                        } else null
                    }
                }
                if (siteVip == false) {
                    Log.i(LOG_TAG, "Aucun VIP annoncé par Frembed : WebView non lancée " +
                        "tmdb=${request.tmdbId} S${request.season}E${request.episode}")
                    false
                } else {
                    Log.i(LOG_TAG, "Recherche VIP autorisée (disponibilité=$siteVip) " +
                        "S${request.season}E${request.episode}")
                    Log.i(LOG_TAG, "Début WebView VIP à +${android.os.SystemClock.elapsedRealtime() - lookupStart} ms")
                    val vip = FrembedVipWebView.resolve(mainUrl, request)
                    if (vip != null) {
                        liveLinkCallback(newExtractorLink(
                            source = "Frembed VIP",
                            name = "Frembed · VIP",
                            url = vip.url,
                            type = vip.type,
                        ) {
                            referer = vip.referer
                            headers = vip.headers
                        })
                        Log.i(LOG_TAG, "Source VIP transmise à +${android.os.SystemClock.elapsedRealtime() - lookupStart} ms")
                        true
                    } else {
                        Log.i(LOG_TAG, "VIP non obtenu à l'issue de la résolution réelle " +
                            "S${request.season}E${request.episode}")
                        false
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // A VIP failure is not allowed to cancel the free job.
                Log.w(LOG_TAG, "Résolution VIP en arrière-plan échouée", error)
                false
            }
        }

        // Fetch free servers independently whether VIP was launched or skipped.
        // Each free server is independent, too: a dead host must not hold back
        // a working host that has completed its own resolution.
        val freeJob = async {
            // hasLinks=false comes from the specific film/episode availability.
            // Do not probe a non-existent free source and keep loadLinks open
            // after its only VIP link has already been published. This used to
            // skip free only for movies, leaving TV episodes needlessly loading.
            if (request.players.free == false) {
                Log.i(LOG_TAG, "Aucun lecteur gratuit annoncé pour " +
                    "tmdb=${request.tmdbId} S${request.season}E${request.episode}: recherche ignorée")
            } else {
                val servers = try {
                    if (request.type == "movie") fetchMovieServers(request.tmdbId)
                    else fetchSeriesServers(request)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(LOG_TAG, "Recherche des serveurs gratuits échouée", error)
                    emptyList()
                }
                Log.i(LOG_TAG, "Gratuit tmdb=${request.tmdbId} " +
                    "S${request.season}E${request.episode}: ${servers.size} serveur(s)")
                // Bound concurrency so dozens of invalid links do not exhaust
                // connections or interfere with the VIP browser.
                val slots = Semaphore(4)
                servers.map { server ->
                    async {
                        slots.withPermit {
                            try {
                                if (request.type == "movie") {
                                    emitMovieServer(server, request.tmdbId, liveSubtitleCallback, liveLinkCallback)
                                } else {
                                    emitSeriesServer(server, request, liveSubtitleCallback, liveLinkCallback)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Log.w(LOG_TAG, "Lecteur gratuit échoué : ${server.label}", error)
                                false
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        // Keep both jobs attached to the caller, not detached background work.
        // The source callbacks fire WHEN each result arrives, regardless of
        // which job finishes first; cancellation closes the WebView as before.
        // These waits keep both jobs attached to this loadLinks invocation.
        // Their callbacks were already emitted independently on success.
        vipJob.await()
        try {
            freeJob.await()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Even an unexpected exception from one free task must not turn a
            // successfully published VIP source into a global loadLinks error.
            Log.w(LOG_TAG, "Résolution gratuite échouée après le VIP", error)
        }
        Log.i(LOG_TAG, "Fin loadLinks à +${android.os.SystemClock.elapsedRealtime() - lookupStart} ms")
        emittedAny.get()
    }
}
