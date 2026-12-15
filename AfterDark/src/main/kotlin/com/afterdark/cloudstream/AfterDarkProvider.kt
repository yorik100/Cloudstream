package com.afterdark.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.addDate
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
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

class AfterDarkProvider : MainAPI() {
    override var mainUrl = AfterDarkDomainResolver.DEFAULT_ORIGIN
    // Preserve the provider identity and saved CloudStream entries.
    override var name = "AfterDark"
    override var lang = "fr"
    override val hasMainPage = true
    override val usesWebView = false
    override val hasDownloadSupport = false
    override val hasChromecastSupport = false
    override val loadLinksTimeoutMs: Long? = AfterDarkRequestPolicy.LOAD_LINKS_TIMEOUT_MS
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // Use the same TMDB portrait artwork lookup as Frembed. The GoStrm
    // catalogue's "poster" field may in fact contain a wide backdrop/preview.
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbApiKey = "f3d757824f08ea2cff45eb8f47ca3a1e"
    private val posterLookups = ConcurrentHashMap<TitleKey, String>()
    private val posterSlots = Semaphore(16)
    private val posterMisses = ConcurrentHashMap<TitleKey, Long>()
    private val posterBudgetMs = 2_000L
    private data class TitleKey(val type: String, val tmdb: Int)

    private val domainResolver = AfterDarkDomainResolver()
    private val apiHeaders = AfterDarkDomainResolver.SOURCE_HEADERS + mapOf(
        "Accept" to "application/json,application/x-ndjson;q=0.9,*/*;q=0.8",
    )

    private suspend fun ensureAfterDarkDomain(): String? = domainResolver.resolve()?.also {
        mainUrl = it
    }

    internal suspend fun prepareDomainInBackground() {
        ensureAfterDarkDomain()
    }

    private suspend fun requireAfterDarkDomainForPlayback() {
        if (ensureAfterDarkDomain() == null) {
            throw ErrorLoadingException(
                domainResolver.lastFailureMessage ?: "Le lien AfterDark / GoStrm n'a pas été trouvé",
            )
        }
    }

    override val mainPage = mainPageOf(
        "films" to "Films GoStrm",
        "series" to "Séries GoStrm",
    )

    private fun watchUrl(type: String, id: Int): String = "$mainUrl/watch/$type-$id"

    private fun JSONObject.stringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf(String::isNotEmpty)

    private fun JSONArray.objects(): Sequence<JSONObject> = sequence {
        for (index in 0 until length()) optJSONObject(index)?.let { yield(it) }
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull {
        if (isNull(it)) null else optString(it).takeIf(String::isNotBlank)
    }

    private fun JSONObject.titleKey(): TitleKey? {
        val match = Regex("""^(movie|tv)-(\d+)$""").matchEntire(stringOrNull("id") ?: return null)
            ?: return null
        val id = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return TitleKey(match.groupValues[1], id)
    }

    private fun JSONObject.inlinePoster(): String? = AfterDarkArtwork.imageUrl(
        stringOrNull("poster_path") ?: stringOrNull("posterPath"),
    )

    private suspend fun tmdbPoster(key: TitleKey): String? {
        posterLookups[key]?.let { return it }
        if ((posterMisses[key] ?: 0L) > System.currentTimeMillis()) return null
        return posterSlots.withPermit {
            posterLookups[key]?.let { return@withPermit it }
            if ((posterMisses[key] ?: 0L) > System.currentTimeMillis()) return@withPermit null
            // Portrait poster, never TMDB backdrop_path / GoStrm's wide banner.
            val response = try {
                app.get(
                    url = "$tmdbApi/${key.type}/${key.tmdb}?api_key=$tmdbApiKey&language=fr-FR",
                    headers = mapOf("Accept" to "application/json"),
                    cacheTime = 86_400,
                    timeout = 3L,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(PROVIDER_TAG, "Affiche TMDB non disponible: ${key.type}-${key.tmdb} (${error.javaClass.simpleName})")
                return@withPermit null
            }
            if (response.code !in 200..299) {
                if (response.code == 404) posterMisses[key] = System.currentTimeMillis() + 300_000L
                return@withPermit null
            }
            val node = runCatching { JSONObject(response.text) }.getOrNull() ?: return@withPermit null
            val image = AfterDarkArtwork.imageUrl(node.stringOrNull("poster_path"))
            if (image != null) posterLookups.putIfAbsent(key, image)
            else posterMisses[key] = System.currentTimeMillis() + 300_000L
            image
        }
    }

    // One TMDB query can supply many posters during search. Match by type + TMDB ID,
    // never by approximate title, and do not add any TMDB-only catalogue entries.
    private suspend fun seedSearchPosters(query: String, wanted: Set<TitleKey>) {
        if (wanted.isEmpty()) return
        val params = GostrmProtocol.query(mapOf(
            "api_key" to tmdbApiKey, "language" to "fr-FR", "query" to query, "page" to "1",
        ))
        try {
            val response = app.get(
                url = "$tmdbApi/search/multi?$params",
                headers = mapOf("Accept" to "application/json"),
                cacheTime = 3_600,
                timeout = 2L,
            )
            if (response.code !in 200..299) return
            val items = JSONObject(response.text).optJSONArray("results") ?: return
            for (item in items.objects()) {
                val key = TitleKey(item.optString("media_type"), item.optInt("id"))
                if (key in wanted) AfterDarkArtwork.imageUrl(item.stringOrNull("poster_path"))?.let {
                    posterLookups.putIfAbsent(key, it)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Log.w(PROVIDER_TAG, "Affiches TMDB groupées indisponibles")
        }
    }

    private suspend fun cataloguePosters(
        items: List<JSONObject>, query: String? = null,
    ): Map<TitleKey, String> {
        val started = System.nanoTime()
        for (item in items) {
            val key = item.titleKey() ?: continue
            item.inlinePoster()?.let { posterLookups.putIfAbsent(key, it) }
        }
        val keys = items.mapNotNull { it.titleKey() }.distinct()
        val missing = keys.filter { posterLookups[it] == null }
        if (missing.isNotEmpty()) {
            // Enrichment is optional and shares one short budget. Cached and inline
            // posters are always available, even when TMDB is slow or offline.
            withTimeoutOrNull(posterBudgetMs) {
                if (query != null) {
                    withTimeoutOrNull(900L) { seedSearchPosters(query, missing.toSet()) }
                }
                coroutineScope {
                    val now = System.currentTimeMillis()
                    missing.filter { posterLookups[it] == null && (posterMisses[it] ?: 0L) <= now }
                        .take(32).map { key -> async { tmdbPoster(key) } }.awaitAll()
                }
            }
        }
        val found = keys.mapNotNull { key -> posterLookups[key]?.let { key to it } }.toMap()
        Log.i(PROVIDER_TAG, "Affiches: ${found.size}/${keys.size} en ${(System.nanoTime() - started) / 1_000_000L} ms")
        return found
    }

    /** A browser clearance is bound to the browser's UA. Match both when present. */
    private fun requestHeaders(origin: String): Map<String, String> =
        apiHeaders + AfterDarkBrowserCatalogue.clearanceHeaders(origin)

    private fun isChallengeResponse(code: Int, mitigation: String?, html: String): Boolean =
        code in setOf(403, 503) &&
            AfterDarkDomainResolver.isChallengeResponse(mitigation, html)

    private suspend fun apiText(
        path: String,
        referer: String = "$mainUrl/",
        timeout: Long = 20L,
    ): String {
        // Once the first-party WebView is verified, use that existing session
        // for every API route. Do NOT repeat a native HTTP 403 and reopen the
        // verification browser for each title or season.
        // Preserve the native player's referer handling for stream/subtitle APIs.
        // Their existing fallback still reuses the already verified WebView.
        val catalogueOrMetadata = path.startsWith("/api/explore/") ||
            path.startsWith("/api/search?") || path.startsWith("/api/titles/") ||
            path.startsWith("/api/watch-title?")
        if (catalogueOrMetadata && AfterDarkBrowserCatalogue.hasVerifiedSession(mainUrl)) {
            return AfterDarkBrowserCatalogue.get(mainUrl, path)
                ?: throw ErrorLoadingException("GoStrm : requête navigateur indisponible")
        }
        val response = app.get(
            url = "$mainUrl$path",
            headers = requestHeaders(mainUrl),
            referer = referer,
            cacheTime = 0,
            timeout = timeout,
        )
        if (response.code in 200..299) return response.text

        val isChallenge = isChallengeResponse(
            response.code,
            response.okhttpResponse.header("cf-mitigated"),
            if (response.code == 403 || response.code == 503) response.text.take(12_000) else "",
        )
        if (isChallenge && path.startsWith("/api/")) {
            Log.w(PROVIDER_TAG, "GoStrm ${response.code} challenge: navigateur pour ${path.substringBefore('?')}")
            val content = AfterDarkBrowserCatalogue.get(mainUrl, path)
            if (content != null) return content
            throw ErrorLoadingException("GoStrm : vérification Cloudflare non terminée")
        }
        throw ErrorLoadingException("GoStrm : HTTP ${response.code}")
    }

    /** Parse native NDJSON directly from the response reader, not a second full body String. */
    private suspend fun apiStreams(path: String, referer: String): List<ParsedSource> {
        val origin = mainUrl
        val response = app.get(
            url = "$origin$path",
            headers = requestHeaders(origin) + mapOf("Cache-Control" to "no-cache, no-store"),
            referer = referer,
            cacheTime = 0,
            timeout = 60L,
        )
        if (response.code in 200..299) {
            return runInterruptible(Dispatchers.IO) {
                response.body?.charStream()?.buffered()?.use { reader ->
                    GostrmProtocol.parseStreams(reader.lineSequence(), origin)
                }.orEmpty()
            }
        }
        val challenge = isChallengeResponse(
            response.code, response.okhttpResponse.header("cf-mitigated"),
            if (response.code == 403 || response.code == 503) response.text.take(12_000) else "",
        )
        response.body?.close()
        if (challenge) {
            val body = AfterDarkBrowserCatalogue.get(origin, path)
                ?: throw ErrorLoadingException("GoStrm : vérification non terminée")
            return GostrmProtocol.parseStreams(body, origin)
        }
        throw ErrorLoadingException("GoStrm : HTTP ${response.code}")
    }

    private suspend fun apiObject(path: String, timeout: Long = 20L): JSONObject =
        runCatching { JSONObject(apiText(path, timeout = timeout)) }.getOrElse {
            if (it is CancellationException) throw it
            if (it is ErrorLoadingException) throw it
            throw ErrorLoadingException("Réponse GoStrm invalide")
        }

    private fun score(meta: List<String>): Score? = Score.from10(
        meta.firstOrNull { it.endsWith("/10") }?.substringBefore("/")
            ?.replace(',', '.')?.toDoubleOrNull(),
    )

    private fun JSONObject.toSearchResponse(tmdbPosters: Map<TitleKey, String>, origin: String): SearchResponse? {
        val id = stringOrNull("id") ?: return null
        val match = Regex("""^(movie|tv)-(\d+)$""").matchEntire(id) ?: return null
        val tmdb = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val type = match.groupValues[1]
        val title = stringOrNull("title") ?: return null
        val meta = optJSONArray("meta")?.strings().orEmpty()
        val year = stringOrNull("year")?.toIntOrNull()
            ?: meta.firstOrNull { Regex("""\d{4}""").matches(it) }?.toIntOrNull()
        // Never restore the old landscape banner when a portrait is not ready.
        val poster = inlinePoster() ?: tmdbPosters[TitleKey(type, tmdb)]
        val rating = optDouble("rating").takeIf { it.isFinite() && it in 0.0..10.0 }
            ?.let { Score.from10(it) } ?: score(meta)
        return if (type == "movie") {
            newMovieSearchResponse(title, "$origin/watch/$type-$tmdb", TvType.Movie) {
                posterUrl = poster
                this.year = year
                this.score = rating
            }
        } else {
            newTvSeriesSearchResponse(title, "$origin/watch/$type-$tmdb", TvType.TvSeries) {
                posterUrl = poster
                this.year = year
                this.score = rating
            }
        }
    }

    private class CatalogueFailure(message: String, val refreshOrigin: Boolean = false) : Exception(message)
    private data class CatalogueResult(val origin: String, val items: List<JSONObject>)

    private suspend fun readCatalogue(origin: String, path: String, home: Boolean): CatalogueResult {
        val started = System.nanoTime()
        // Reuse the already verified browser instead of opening a new
        // Cloudflare dialog for every home section or search.
        val browserContent = if (AfterDarkBrowserCatalogue.hasVerifiedSession(origin)) {
            AfterDarkBrowserCatalogue.get(origin, path)
                ?: throw CatalogueFailure("GoStrm : session navigateur indisponible ($path)")
        } else null
        val response = if (browserContent == null) app.get(
            url = "$origin$path", headers = requestHeaders(origin), referer = "$origin/",
            cacheTime = 0, timeout = 10L,
        ) else null
        val route = path.substringBefore('?')
        val mime = response?.okhttpResponse?.header("Content-Type")?.substringBefore(';').orEmpty()
        Log.i(PROVIDER_TAG, "Catalogue $route HTTP ${response?.code ?: 200} type=$mime " +
            "transport=${if (browserContent != null) "WebView conservée" else "natif"} " +
            "temps=${(System.nanoTime() - started) / 1_000_000L} ms")
        val raw = if (browserContent != null) {
            browserContent
        } else if (response != null && response.code in 200..299) {
            response.text
        } else if (response != null) {
            val challenge = isChallengeResponse(
                response.code,
                response.okhttpResponse.header("cf-mitigated"),
                if (response.code in setOf(403, 503)) response.text.take(12_000) else "",
            )
            if (!challenge) {
                throw CatalogueFailure("GoStrm : HTTP ${response.code} ($route)", response.code in setOf(404, 410))
            }
            Log.w(PROVIDER_TAG, "Catalogue $route : vérification Cloudflare dans le navigateur")
            AfterDarkBrowserCatalogue.get(origin, path)
                ?: throw CatalogueFailure("GoStrm : vérification Cloudflare non terminée ($route)")
        } else {
            throw CatalogueFailure("GoStrm : catalogue inaccessible ($route)")
        }
        val parsed = try {
            AfterDarkCatalogue.parse(raw, home)
        } catch (error: IllegalArgumentException) {
            throw CatalogueFailure("GoStrm : ${error.message} ($route)", refreshOrigin = true)
        }
        val items = parsed.filter { it.titleKey() != null && it.stringOrNull("title") != null }
        Log.i(PROVIDER_TAG, "Catalogue $route: ${items.size}/${parsed.size} titres reconnus")
        if (parsed.isNotEmpty() && items.isEmpty()) {
            throw CatalogueFailure("GoStrm : format des titres inconnu ($route)", refreshOrigin = true)
        }
        if (home && items.isEmpty()) {
            throw CatalogueFailure("GoStrm : catalogue vide ($route)", refreshOrigin = true)
        }
        return CatalogueResult(origin, items.distinctBy { it.titleKey() })
    }

    private suspend fun catalogue(path: String, home: Boolean): CatalogueResult {
        val origin = ensureAfterDarkDomain()
            ?: throw ErrorLoadingException(
                domainResolver.lastFailureMessage ?: "Le lien AfterDark / GoStrm n'a pas été trouvé",
            )
        try {
            return readCatalogue(origin, path, home)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CatalogueFailure) {
            Log.w(PROVIDER_TAG, error.message.orEmpty())
            if (error.refreshOrigin && domainResolver.invalidate(origin)) {
                // Refresh once, via the existing registry priority. Never retry
                // access-denied responses via other domains or headers.
                val refreshed = withTimeoutOrNull(8_000L) { ensureAfterDarkDomain() }
                if (refreshed != null) {
                    try {
                        return readCatalogue(refreshed, path, home)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (retry: CatalogueFailure) {
                        throw ErrorLoadingException(retry.message.orEmpty())
                    } catch (_: Exception) {
                        throw ErrorLoadingException("GoStrm : catalogue inaccessible après actualisation")
                    }
                }
            }
            throw ErrorLoadingException(error.message.orEmpty())
        } catch (error: Exception) {
            Log.w(PROVIDER_TAG, "Catalogue inaccessible: ${error.javaClass.simpleName}")
            throw ErrorLoadingException("GoStrm : catalogue temporairement inaccessible")
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request, emptyList<SearchResponse>(), false)
        val section = if (request.data == "series") "series" else "films"
        val result = catalogue("/api/explore/$section", home = true)
        val posters = cataloguePosters(result.items)
        val items = result.items.mapNotNull { it.toSearchResponse(posters, result.origin) }
        return newHomePageResponse(request, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val params = GostrmProtocol.query(mapOf("q" to query.trim(), "page" to "1"))
        val result = catalogue("/api/search?$params", home = false)
        val posters = cataloguePosters(result.items, query.trim())
        return result.items.mapNotNull { it.toSearchResponse(posters, result.origin) }
    }

    override suspend fun load(url: String): LoadResponse {
        requireAfterDarkDomainForPlayback()
        // Accept both new title links and previously saved watch links, including
        // those from an old domain. Always fetch metadata on the resolved origin.
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val match = Regex("""/(?:watch|title)/(movie|tv)-(\d+)/?$""").matchEntire(path)
            ?: throw ErrorLoadingException("URL AfterDark invalide")
        val type = match.groupValues[1]
        val id = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            ?: throw ErrorLoadingException("TMDB ID invalide")
        val root = apiObject("/api/titles/$type-$id")
        val details = root.optJSONObject("detail") ?: throw ErrorLoadingException("Titre introuvable")
        val title = details.stringOrNull("title") ?: throw ErrorLoadingException("Titre introuvable")
        val year = details.optInt("releaseYear", 0).takeIf { it > 0 }
        val poster = AfterDarkArtwork.imageUrl(details.stringOrNull("posterPath")
            ?: details.stringOrNull("poster_path")) ?: tmdbPoster(TitleKey(type, id))
        val backdrop = AfterDarkArtwork.imageUrl(details.stringOrNull("backdropPath"), "w1280")
            ?: details.stringOrNull("backdrop")
        val overview = details.stringOrNull("overview")
        val genres = details.optJSONArray("genres")?.strings().orEmpty()
        val meta = details.optJSONArray("meta")?.strings().orEmpty()
        val rating = score(meta)
        val currentUrl = watchUrl(type, id)

        if (type == "movie") {
            return newMovieLoadResponse(
                title, currentUrl, TvType.Movie,
                PlaybackRequest(id, type, title, year).encode(),
            ) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                this.year = year
                plot = overview
                tags = genres
                duration = meta.firstNotNullOfOrNull(GostrmProtocol::durationMinutes)
                score = rating
            }
        }

        val episodes = mutableListOf<Episode>()
        val seasons = (details.optJSONArray("seasons") ?: JSONArray()).objects()
            .filter { it.optInt("number", -1) >= 0 && it.optInt("episodeCount", 0) > 0 }
            .sortedBy { it.optInt("number") }.toList()
        for (season in seasons) {
            val number = season.optInt("number")
            val metadata = try {
                JSONArray(apiText("/api/titles/tv-$id/seasons/$number"))
                    .objects().associateBy { it.optInt("number", 0) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep all declared episode numbers if one metadata call fails.
                Log.w(PROVIDER_TAG, "Métadonnées indisponibles: tv-$id saison $number")
                emptyMap<Int, JSONObject>()
            }
            for (episode in 1..season.optInt("episodeCount")) {
                val item = metadata[episode]
                val episodeTitle = item?.stringOrNull("title") ?: "Épisode $episode"
                val aired = item?.optBoolean("aired", true) ?: true
                val description = item?.stringOrNull("description")
                val airDate = item?.stringOrNull("airDate") ?: item?.stringOrNull("air_date")
                val playback = PlaybackRequest(id, "tv", title, year, number, episode)
                episodes += newEpisode(playback.encode(), initializer = {
                    name = if (aired) episodeTitle else "⏳ À venir · $episodeTitle"
                    this.season = number
                    this.episode = episode
                    posterUrl = item?.stringOrNull("thumb") ?: poster
                    this.description = if (aired) description else listOfNotNull("Épisode à venir", description).joinToString("\n\n")
                    runTime = GostrmProtocol.durationMinutes(item?.stringOrNull("duration"))
                    addDate(airDate)
                }, fix = false)
            }
        }
        return newTvSeriesLoadResponse(title, currentUrl, TvType.TvSeries, episodes) {
            posterUrl = poster
            backgroundPosterUrl = backdrop
            this.year = year
            plot = overview
            tags = genres
            score = rating
        }
    }

    private fun directType(source: ParsedSource): ExtractorLinkType? {
        val declared = source.type?.lowercase()

        return when (declared) {
            "hls", "m3u8" -> ExtractorLinkType.M3U8
            "dash", "mpd" -> ExtractorLinkType.DASH
            "mp4", "video", "direct" -> ExtractorLinkType.VIDEO
            else -> {
                val path = source.url.substringBefore("?")
                when {
                    path.endsWith(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                    path.endsWith(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
                    Regex(""".*\.(mp4|mkv|webm)$""", RegexOption.IGNORE_CASE).matches(path) ->
                        ExtractorLinkType.VIDEO
                    else -> null
                }
            }
        }
    }

    private fun displayName(source: ParsedSource): String = AfterDarkSourcePolicy.displayName(source)

    private suspend fun validateResolvedMedia(
        resolved: ResolvedWebMedia,
    ): ResolvedWebMedia? = AfterDarkMediaProbe.validate(resolved)

    private fun extractorType(resolved: ResolvedWebMedia): ExtractorLinkType =
        when (resolved.type) {
            "m3u8" -> ExtractorLinkType.M3U8
            "mpd" -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }

    private fun mediaHint(type: ExtractorLinkType?): String? =
        when (type) {
            ExtractorLinkType.M3U8 -> "m3u8"
            ExtractorLinkType.DASH -> "mpd"
            ExtractorLinkType.VIDEO -> "video"
            else -> null
        }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        // One deadline for domain, metadata, sources and probes. Publish the
        // completed batch even on our own timeout; never cache signed links.
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val subtitles = java.util.Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val completed = withTimeoutOrNull(AfterDarkRequestPolicy.PLAYBACK_BUDGET_MS) {
            resolvePlayback(data, { subtitles.add(it) }, { links.add(it) })
        }
        if (completed == null) Log.w(PROVIDER_TAG, "Budget global de lecture atteint, publication des résultats disponibles")
        val subtitleBatch = synchronized(subtitles) { subtitles.toList() }
        val linkBatch = synchronized(links) { links.toList() }
        subtitleBatch.forEach(subtitleCallback)
        linkBatch.forEach(callback)
        return linkBatch.isNotEmpty()
    }

    private suspend fun resolvePlayback(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        requireAfterDarkDomainForPlayback()
        val request = PlaybackRequest.decode(data)
            ?: throw ErrorLoadingException("Données AfterDark invalides")
        val title = apiObject("/api/watch-title?${GostrmProtocol.targetQuery(request)}")
        val query = runCatching { GostrmProtocol.streamsQuery(request, title) }.getOrElse {
            throw ErrorLoadingException("GoStrm a renvoyé un autre titre ou épisode")
        }
        // Signed stream URLs are fetched fresh for every playback/preload.
        val sources = apiStreams("/api/streams?$query", request.watchUrl(mainUrl))
            .sortedBy { AfterDarkSourcePolicy.isEmbed(it) }
        if (sources.isEmpty()) return false

        Log.i(PROVIDER_TAG, "GoStrm ${request.sessionKey}: ${sources.size} sources")
        val seenSubtitles = HashSet<List<String>>()
        suspend fun emitSubtitle(subtitle: ParsedSubtitle) {
            if (!seenSubtitles.add(AfterDarkSourcePolicy.subtitleKey(subtitle))) return
            subtitleCallback(newSubtitleFile(subtitle.language, subtitle.url) {
                headers = subtitle.headers
            })
        }
        sources.forEach { source -> source.subtitles.forEach { emitSubtitle(it) } }
        // The watch page supplements streams without embedded subtitles through
        // this separate endpoint. A subtitle outage must not prevent playback.
        title.stringOrNull("imdb")?.let { imdb ->
            val params = linkedMapOf("type" to request.type, "imdb" to imdb)
            if (request.type == "tv") {
                params["season"] = (request.season ?: 1).toString()
                params["episode"] = (request.episode ?: 1).toString()
            }
            try {
                val subtitles = withTimeoutOrNull(10_000L) {
                    apiObject("/api/subtitles?${GostrmProtocol.query(params)}", 10L)
                }
                GostrmProtocol.parseSubtitles(subtitles?.optJSONArray("subtitles"), mainUrl)
                    .forEach { emitSubtitle(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Log.w(PROVIDER_TAG, "Sous-titres complémentaires indisponibles")
            }
        }

        var emitted = false
        val seen = HashSet<List<String>>()
        val emittedMedia = HashSet<List<String>>()

        suspend fun emitMedia(source: ParsedSource, media: ResolvedWebMedia) {
            if (!emittedMedia.add(AfterDarkSourcePolicy.mediaKey(source, media))) {
                Log.i(PROVIDER_TAG, "Média identique ignoré service=${source.service} langue=${source.language.orEmpty()}")
                return
            }
            callback(
                newExtractorLink(
                    source = source.service,
                    name = displayName(source),
                    url = media.url,
                    type = extractorType(media),
                ) {
                    referer = media.referer.orEmpty()
                    quality = getQualityFromName(source.quality)
                    headers = media.headers
                },
            )
            emitted = true
        }

        // Collect every track before resolving any media, even if a later
        // embed is slow. Parallelize only independent direct-media probes.
        val directSources = sources.filter {
            !AfterDarkSourcePolicy.isEmbed(it) && (directType(it) != null || it.proxied)
        }
        fun sourceHeaders(source: ParsedSource): Map<String, String> = LinkedHashMap(source.headers).apply {
            if (keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                put("User-Agent", apiHeaders.getValue("User-Agent"))
            }
        }
        for (batch in directSources.chunked(3)) {
            val checked = java.util.concurrent.ConcurrentHashMap<Int, ResolvedWebMedia>()
            try {
                coroutineScope {
                    batch.mapIndexed { index, source -> async {
                        val media = validateResolvedMedia(ResolvedWebMedia(
                            url = source.url,
                            referer = source.referer ?: "$mainUrl/",
                            headers = sourceHeaders(source),
                            type = mediaHint(directType(source)),
                        ))
                        if (media != null) checked[index] = media
                    } }.awaitAll()
                }
            } finally {
                // Preserve completed probes even if our common deadline
                // expires while another member of this batch is still running.
                for ((index, source) in batch.withIndex()) {
                    seen.add(AfterDarkSourcePolicy.sourceKey(source))
                    val media = checked[index]
                    if (media != null) emitMedia(source, media)
                }
            }
        }
        for (source in sources) {

            if (!seen.add(AfterDarkSourcePolicy.sourceKey(source))) continue

            Log.i(
                PROVIDER_TAG,
                "Source reçue service=${source.service} " +
                    "catégorie=${if (AfterDarkSourcePolicy.isEmbed(source)) "Embed" else "Direct"} " +
                    "label=${displayName(source)} " +
                    "host=${AfterDarkMediaProbe.safeHost(source.url)} " +
                    "type=${source.type.orEmpty()} proxied=${source.proxied}",
            )

            val sourceHost = runCatching {
                java.net.URI(source.url).host.orEmpty().lowercase()
            }.getOrDefault("")
            val isEmbed = AfterDarkSourcePolicy.isEmbed(source)
            val isKnownNativeEmbed = isEmbed && AfterDarkSourcePolicy.isKnownNative(source)
            val sourceReferer = source.referer ?: "$mainUrl/"
            val sourceHeaders = sourceHeaders(source)

            val nativePriorityEmbed = isKnownNativeEmbed

            if (isEmbed) {
                val nativeResolved = runCatching {
                    AfterDarkNativeEmbedResolver.resolve(
                        source = source,
                        referer = sourceReferer,
                        userAgent = apiHeaders.getValue("User-Agent"),
                    )
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(
                        PROVIDER_TAG,
                        "Résolution embed native impossible service=${source.service} host=$sourceHost",
                        it,
                    )
                }.getOrNull()

                if (nativeResolved != null) {
                    emitMedia(source, nativeResolved)
                    Log.i(
                        PROVIDER_TAG,
                        "Source native émise service=${source.service} " +
                            "host=${AfterDarkMediaProbe.safeHost(nativeResolved.url)} " +
                            "type=${nativeResolved.type.orEmpty()}",
                    )
                    continue
                }

                // Uqload's built-in CloudStream extractor can currently emit a
                // malformed pseudo-manifest. Vidzy also needs its current
                // decoder. For those two families, never fall back to the
                // generic built-in extractor after native validation failed.
                if (nativePriorityEmbed) {
                    Log.w(
                        PROVIDER_TAG,
                        "Embed ${source.service} rejeté après validation native host=$sourceHost",
                    )
                    continue
                }
            }

            val extractedLinks = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())

            runCatching {
                loadExtractor(
                    url = source.url,
                    referer = sourceReferer,
                    subtitleCallback = subtitleCallback,
                    callback = { extractedLinks.add(it) },
                )
            }.onFailure { if (it is CancellationException) throw it }

            var extractorEmitted = false
            for (link in synchronized(extractedLinks) { extractedLinks.toList() }) {
                if (link.url.isBlank()) {
                    // Only the dedicated playlist link type is allowed to have
                    // no single URL. Reject any other blank extractor result.
                    if (link is ExtractorLinkPlayList) {
                        callback(link)
                        emitted = true
                        extractorEmitted = true
                    } else {
                        Log.w(PROVIDER_TAG, "Lien extracteur vide rejeté service=${source.service}")
                    }
                    continue
                }

                val checked = validateResolvedMedia(
                    ResolvedWebMedia(
                        url = link.url,
                        referer = link.referer,
                        headers = link.headers,
                        type = mediaHint(link.type),
                    ),
                )

                if (checked == null) {
                    Log.w(
                        PROVIDER_TAG,
                        "Lien extracteur rejeté service=${source.service} " +
                            "host=${AfterDarkMediaProbe.safeHost(link.url)} type=${link.type}",
                    )
                    continue
                }

                link.type = extractorType(checked)
                link.referer = checked.referer.orEmpty()
                link.headers = checked.headers
                if (emittedMedia.add(AfterDarkSourcePolicy.mediaKey(source, checked))) {
                    callback(link)
                    emitted = true
                }
                extractorEmitted = true
            }

            if (extractorEmitted) {
                continue
            }

            // Keep playback in CloudStream. Unsupported embed pages must never
            // be emitted as if they were direct video files.
            if (isEmbed) {
                Log.w(
                    PROVIDER_TAG,
                    "Embed non résolu nativement, WebView lecteur interdite: " +
                        "service=${source.service} host=$sourceHost",
                )
                continue
            }

            // Unknown non-embed URLs only reach the player after the same
            // final content probe. Never expose an arbitrary HTTP page as VIDEO.
            if (!isEmbed) {
                val checked = validateResolvedMedia(
                    ResolvedWebMedia(
                        url = source.url,
                        referer = sourceReferer,
                        headers = sourceHeaders,
                        type = null,
                    ),
                )
                if (checked != null) {
                    emitMedia(source, checked)
                } else {
                    Log.w(
                        PROVIDER_TAG,
                        "URL non-embed rejetée par le probe service=${source.service} " +
                            "host=${AfterDarkMediaProbe.safeHost(source.url)}",
                    )
                }
            }
        }
        return emitted
    }

    private companion object {
        const val PROVIDER_TAG = "AfterDarkProvider"
    }
}
