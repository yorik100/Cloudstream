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
    override val loadLinksTimeoutMs: Long? = 210_000L
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // Use the same TMDB portrait artwork lookup as Frembed. The GoStrm
    // catalogue's "poster" field may in fact contain a wide backdrop/preview.
    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbApiKey = "f3d757824f08ea2cff45eb8f47ca3a1e"
    private val posterLookups = ConcurrentHashMap<TitleKey, String>()
    private val posterSlots = Semaphore(8)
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
            throw ErrorLoadingException("Le lien AfterDark / GoStrm n'a pas été trouvé")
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
        return posterSlots.withPermit {
            posterLookups[key]?.let { return@withPermit it }
            // Portrait poster, never TMDB backdrop_path / GoStrm's wide banner.
            val response = try {
                app.get(
                    url = "$tmdbApi/${key.type}/${key.tmdb}?api_key=$tmdbApiKey&language=fr-FR",
                    headers = mapOf("Accept" to "application/json"),
                    cacheTime = 86_400,
                    timeout = 5L,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(PROVIDER_TAG, "Affiche TMDB non disponible: ${key.type}-${key.tmdb}", error)
                return@withPermit null
            }
            if (response.code !in 200..299) return@withPermit null
            val path = runCatching { JSONObject(response.text).stringOrNull("poster_path") }
                .getOrNull()
            AfterDarkArtwork.imageUrl(path)?.also { posterLookups.putIfAbsent(key, it) }
        }
    }

    private suspend fun cataloguePosters(items: List<JSONObject>): Map<TitleKey, String> = coroutineScope {
        // Request posters in parallel. Keep a single 8-second budget for a
        // catalogue page so image metadata cannot stall browsing indefinitely.
        val keys = items.filter { it.inlinePoster() == null }
            .mapNotNull { it.titleKey() }.distinct()
        if (keys.isEmpty()) return@coroutineScope emptyMap()
        val found = ConcurrentHashMap<TitleKey, String>()
        val tasks = keys.map { key ->
            async {
                tmdbPoster(key)?.let { found[key] = it }
            }
        }
        val complete = withTimeoutOrNull(8_000L) { tasks.awaitAll(); true } ?: false
        if (!complete) {
            tasks.forEach { it.cancel() }
            Log.w(PROVIDER_TAG, "Affiches TMDB: délai de catalogue atteint, retour aux images disponibles")
        }
        found.toMap()
    }

    private suspend fun apiText(
        path: String,
        referer: String = "$mainUrl/",
        timeout: Long = 20L,
    ): String {
        val response = app.get(
            url = "$mainUrl$path",
            headers = apiHeaders,
            referer = referer,
            cacheTime = 0,
            timeout = timeout,
        )
        if (response.code !in 200..299) {
            throw ErrorLoadingException("GoStrm : HTTP ${response.code}")
        }
        return response.text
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

    private fun JSONObject.toSearchResponse(tmdbPosters: Map<TitleKey, String>): SearchResponse? {
        val id = stringOrNull("id") ?: return null
        val match = Regex("""^(movie|tv)-(\d+)$""").matchEntire(id) ?: return null
        val tmdb = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val type = match.groupValues[1]
        val title = stringOrNull("title") ?: return null
        val meta = optJSONArray("meta")?.strings().orEmpty()
        val year = stringOrNull("year")?.toIntOrNull()
            ?: meta.firstOrNull { Regex("""\d{4}""").matches(it) }?.toIntOrNull()
        val poster = inlinePoster() ?: tmdbPosters[TitleKey(type, tmdb)]
            ?: stringOrNull("poster") ?: stringOrNull("image") ?: stringOrNull("backdrop")
        val rating = if (isNull("rating")) score(meta) else Score.from10(optDouble("rating"))
        return if (type == "movie") {
            newMovieSearchResponse(title, watchUrl(type, tmdb), TvType.Movie) {
                posterUrl = poster
                this.year = year
                this.score = rating
            }
        } else {
            newTvSeriesSearchResponse(title, watchUrl(type, tmdb), TvType.TvSeries) {
                posterUrl = poster
                this.year = year
                this.score = rating
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // /explore returns complete editorial rows; it has no page parameter.
        if (page > 1 || ensureAfterDarkDomain() == null) {
            return newHomePageResponse(request, emptyList<SearchResponse>(), false)
        }
        val section = if (request.data == "series") "series" else "films"
        val root = apiObject("/api/explore/$section")
        val rows = (root.optJSONArray("rows") ?: JSONArray()).objects()
        val cards = rows.flatMap { (it.optJSONArray("items") ?: JSONArray()).objects() }
        val hero = (root.optJSONArray("hero") ?: JSONArray()).objects()
        val rawItems = (cards + hero).toList()
        val posters = cataloguePosters(rawItems)
        val items = rawItems.mapNotNull { it.toSearchResponse(posters) }.distinctBy { it.url }
        return newHomePageResponse(request, items, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank() || ensureAfterDarkDomain() == null) return emptyList()
        val params = GostrmProtocol.query(mapOf("q" to query.trim(), "page" to "1"))
        val rawItems = (apiObject("/api/search?$params").optJSONArray("items") ?: JSONArray())
            .objects().toList()
        val posters = cataloguePosters(rawItems)
        return rawItems.mapNotNull { it.toSearchResponse(posters) }.distinctBy { it.url }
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
        val startedAt = System.nanoTime()
        requireAfterDarkDomainForPlayback()
        val request = PlaybackRequest.decode(data)
            ?: throw ErrorLoadingException("Données AfterDark invalides")
        val title = apiObject("/api/watch-title?${GostrmProtocol.targetQuery(request)}")
        val query = runCatching { GostrmProtocol.streamsQuery(request, title) }.getOrElse {
            throw ErrorLoadingException("GoStrm a renvoyé un autre titre ou épisode")
        }
        val response = apiText("/api/streams?$query", request.watchUrl(mainUrl), 60L)
        // Signed stream URLs are fetched fresh for every playback/preload.
        val sources = GostrmProtocol.parseStreams(response, mainUrl)
            .sortedBy { AfterDarkSourcePolicy.isEmbed(it) }
        if (sources.isEmpty()) return false

        Log.i(PROVIDER_TAG, "GoStrm ${request.sessionKey}: ${sources.size} sources")
        val seenSubtitles = HashSet<Pair<String, String>>()
        suspend fun emitSubtitle(subtitle: ParsedSubtitle) {
            if (!seenSubtitles.add(subtitle.url to subtitle.language)) return
            subtitleCallback(newSubtitleFile(subtitle.language, subtitle.url) {
                headers = subtitle.headers
            })
        }
        // The watch page supplements streams without embedded subtitles through
        // this separate endpoint. A subtitle outage must not prevent playback.
        title.stringOrNull("imdb")?.let { imdb ->
            val params = linkedMapOf("type" to request.type, "imdb" to imdb)
            if (request.type == "tv") {
                params["season"] = (request.season ?: 1).toString()
                params["episode"] = (request.episode ?: 1).toString()
            }
            try {
                val subtitles = apiObject("/api/subtitles?${GostrmProtocol.query(params)}", 10L)
                GostrmProtocol.parseSubtitles(subtitles.optJSONArray("subtitles"), mainUrl)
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

        // Keep already validated links if a slow embed consumes the remaining
        // resolution budget. CloudStream must receive the completed result
        // before its outer loadLinks timeout cancels the entire operation.
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
        withTimeoutOrNull((200_000L - elapsedMs).coerceIn(1L, 100_000L)) {
            for (source in sources) {
                source.subtitles.forEach { emitSubtitle(it) }

                if (!seen.add(AfterDarkSourcePolicy.sourceKey(source))) continue

                Log.i(
                    PROVIDER_TAG,
                    "Source reçue service=${source.service} " +
                        "catégorie=${if (AfterDarkSourcePolicy.isEmbed(source)) "Embed" else "Direct"} " +
                        "label=${displayName(source)} " +
                        "host=${AfterDarkMediaProbe.safeHost(source.url)} " +
                        "type=${source.type.orEmpty()} proxied=${source.proxied}",
                )

                val type = directType(source)
                val sourceHost = runCatching {
                    java.net.URI(source.url).host.orEmpty().lowercase()
                }.getOrDefault("")
                val isEmbed = AfterDarkSourcePolicy.isEmbed(source)
                val isKnownNativeEmbed = isEmbed && AfterDarkSourcePolicy.isKnownNative(source)
                val sourceReferer = source.referer ?: "$mainUrl/"
                val sourceHeaders = LinkedHashMap<String, String>(source.headers)
                if (sourceHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                    sourceHeaders["User-Agent"] = apiHeaders.getValue("User-Agent")
                }

                if (!isEmbed && (type != null || source.proxied)) {
                    val checked = validateResolvedMedia(
                        ResolvedWebMedia(
                            url = source.url,
                            referer = sourceReferer,
                            headers = sourceHeaders,
                            type = mediaHint(type),
                        ),
                    )

                    if (checked != null) {
                        emitMedia(source, checked)
                        Log.i(
                            PROVIDER_TAG,
                            "Source émise service=${source.service} " +
                                "host=${AfterDarkMediaProbe.safeHost(checked.url)} " +
                                "type=${checked.type.orEmpty()}",
                        )
                    } else {
                        Log.w(
                            PROVIDER_TAG,
                            "Source directe rejetée par le probe service=${source.service} " +
                                "host=${AfterDarkMediaProbe.safeHost(source.url)}",
                        )
                    }
                    continue
                }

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

                val extractedLinks = ArrayList<ExtractorLink>()

                runCatching {
                    loadExtractor(
                        url = source.url,
                        referer = sourceReferer,
                        subtitleCallback = subtitleCallback,
                        callback = { extractedLinks.add(it) },
                    )
                }.onFailure { if (it is CancellationException) throw it }

                var extractorEmitted = false
                for (link in extractedLinks) {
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

        }
        return emitted
    }

    private companion object {
        const val PROVIDER_TAG = "AfterDarkProvider"
    }
}
