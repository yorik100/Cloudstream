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
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

class AfterDarkProvider internal constructor(private val browser: AfterDarkBrowser) : MainAPI() {
    override var mainUrl = AfterDarkDomainResolver.DEFAULT_ORIGIN
    // Preserve the provider identity and saved CloudStream entries.
    override var name = "AfterDark"
    override var lang = "fr"
    override val hasMainPage = true
    override val usesWebView = true
    override val getMainPageTimeoutMs: Long? = 120_000L
    override val searchTimeoutMs: Long? = 120_000L
    override val loadTimeoutMs: Long? = 210_000L
    override val hasDownloadSupport = false
    override val hasChromecastSupport = false
    override val loadLinksTimeoutMs: Long? = LOAD_LINKS_HOST_MS
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbApi = "https://api.themoviedb.org/3"
    private val tmdbApiKey = "f3d757824f08ea2cff45eb8f47ca3a1e"
    private val homeRequests = AfterDarkHomeRequests<String, JSONObject>()

    private val mediaUserAgent = AfterDarkNativeHttps.USER_AGENT

    override val mainPage = mainPageOf(
        "films" to "Films populaires",
        "series" to "Séries populaires",
    )

    private fun JSONObject.stringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).trim().takeIf(String::isNotEmpty)

    private fun JSONArray.objects(): Sequence<JSONObject> = sequence {
        for (index in 0 until length()) optJSONObject(index)?.let { yield(it) }
    }

    private suspend fun tmdbObject(path: String, parameters: Map<String, String> = emptyMap()): JSONObject {
        val query = GostrmProtocol.query(mapOf("api_key" to tmdbApiKey, "language" to "fr-FR") + parameters)
        val response = app.get(
            url = "$tmdbApi/$path?$query", headers = mapOf("Accept" to "application/json", "User-Agent" to mediaUserAgent),
            cacheTime = 120, timeout = 15L,
        )
        if (response.code !in 200..299) throw ErrorLoadingException("TMDB : HTTP ${response.code}")
        return try {
            JSONObject(response.text)
        } catch (_: org.json.JSONException) {
            throw ErrorLoadingException("TMDB : réponse JSON invalide")
        }
    }

    private fun JSONObject.tmdbYear(type: String): Int? =
        stringOrNull(if (type == "movie") "release_date" else "first_air_date")
            ?.take(4)?.toIntOrNull()

    private fun JSONObject.tmdbScore(): Score? = optDouble("vote_average")
        .takeIf { it.isFinite() && it in 0.0..10.0 }?.let { Score.from10(it) }

    private fun JSONObject.tmdbTitle(type: String): String? =
        if (type == "movie") stringOrNull("title") ?: stringOrNull("original_title")
        else stringOrNull("name") ?: stringOrNull("original_name")

    private fun JSONObject.toTmdbSearchResponse(origin: String, fixedType: String? = null): SearchResponse? {
        val type = fixedType ?: stringOrNull("media_type") ?: return null
        if (type != "movie" && type != "tv") return null
        val id = optInt("id").takeIf { it > 0 } ?: return null
        val title = tmdbTitle(type) ?: return null
        val image = AfterDarkArtwork.imageUrl(stringOrNull("poster_path"))
        val releaseYear = tmdbYear(type)
        val rating = tmdbScore()
        val url = "$origin/watch/$type-$id"
        return if (type == "movie") {
            newMovieSearchResponse(title, url, TvType.Movie) {
                posterUrl = image
                year = releaseYear
                score = rating
            }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                posterUrl = image
                year = releaseYear
                score = rating
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page !in 1..500) return newHomePageResponse(request, emptyList<SearchResponse>(), false)
        val origin = browser.requireSite()
        val type = if (request.data == "series") "tv" else "movie"
        val data = homeRequests.get("$type:$page") {
            tmdbObject("$type/popular", mapOf("page" to page.toString()))
        }
        val results = data.optJSONArray("results") ?: throw ErrorLoadingException("TMDB : catalogue invalide")
        val items = results.objects().mapNotNull { it.toTmdbSearchResponse(origin, type) }.toList()
        return newHomePageResponse(request, items, page < minOf(500, data.optInt("total_pages", page)))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val origin = browser.requireSite()
        val data = tmdbObject("search/multi", mapOf("query" to query.trim(), "page" to "1"))
        val results = data.optJSONArray("results") ?: throw ErrorLoadingException("TMDB : recherche invalide")
        // Exclude people (not playable media), not titles absent from GoStrm.
        return results.objects().mapNotNull { it.toTmdbSearchResponse(origin) }.toList()
    }

    override suspend fun load(url: String): LoadResponse {
        val origin = browser.requireSite()
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val match = Regex("""/(?:watch|title)/(movie|tv)-(\d+)/?$""").matchEntire(path)
            ?: throw ErrorLoadingException("URL AfterDark invalide")
        val type = match.groupValues[1]
        val id = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            ?: throw ErrorLoadingException("TMDB ID invalide")
        val details = tmdbObject("$type/$id")
        val title = details.tmdbTitle(type) ?: throw ErrorLoadingException("Titre introuvable sur TMDB")
        val year = details.tmdbYear(type)
        val poster = AfterDarkArtwork.imageUrl(details.stringOrNull("poster_path"))
        val backdrop = AfterDarkArtwork.imageUrl(details.stringOrNull("backdrop_path"), "w1280")
        val overview = details.stringOrNull("overview")
        val genres = details.optJSONArray("genres")?.objects()?.mapNotNull { it.stringOrNull("name") }?.toList().orEmpty()
        val rating = details.tmdbScore()
        val currentUrl = "$origin/watch/$type-$id"
        if (type == "movie") {
            return newMovieLoadResponse(title, currentUrl, TvType.Movie,
                PlaybackRequest(id, type, title, year, imdb = details.stringOrNull("imdb_id")).encode()) {
                posterUrl = poster
                backgroundPosterUrl = backdrop
                this.year = year
                plot = overview
                tags = genres
                duration = details.optInt("runtime").takeIf { it > 0 }
                score = rating
            }
        }
        val episodes = mutableListOf<Episode>()
        val seasons = (details.optJSONArray("seasons") ?: JSONArray()).objects()
            .filter { it.optInt("season_number", -1) >= 0 && it.optInt("episode_count") > 0 }
            .sortedBy { it.optInt("season_number") }.toList()
        for (season in seasons) {
            val number = season.optInt("season_number")
            val metadata = try {
                val data = tmdbObject("tv/$id/season/$number")
                (data.optJSONArray("episodes") ?: JSONArray()).objects()
                    .filter { it.optInt("episode_number") > 0 }.associateBy { it.optInt("episode_number") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Log.w(PROVIDER_TAG, "Métadonnées TMDB indisponibles: tv-$id saison $number")
                emptyMap<Int, JSONObject>()
            }
            val numbers = if (metadata.isEmpty()) (1..season.optInt("episode_count")).toList()
                else metadata.keys.sorted()
            for (episode in numbers) {
                val item = metadata[episode]
                val playback = PlaybackRequest(id, "tv", title, year, number, episode)
                episodes += newEpisode(playback.encode(), initializer = {
                    name = item?.stringOrNull("name") ?: "Épisode $episode"
                    this.season = number
                    this.episode = episode
                    posterUrl = AfterDarkArtwork.imageUrl(item?.stringOrNull("still_path")) ?: poster
                    description = item?.stringOrNull("overview")
                    runTime = item?.optInt("runtime")?.takeIf { it > 0 }
                    addDate(item?.stringOrNull("air_date"))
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
        val request = AfterDarkWebPolicy.playback(data)
            ?: throw ErrorLoadingException("Titre ou numéro d’épisode AfterDark invalide.")
        var published = false
        withTimeoutOrNull(LOAD_LINKS_WORK_MS) {
            browser.play(request) { batch, closeWindows ->
                resolveSources(batch, subtitleCallback) { link ->
                    // Keep the watch page available while candidates are being tested.
                    if (!published) closeWindows()
                    published = true
                    callback(link)
                }
            }
        }
        if (!published) throw ErrorLoadingException("GoStrm n’a fourni aucun flux lisible dans le délai imparti.")
        return true
    }

    private suspend fun resolveSources(
        sources: List<ParsedSource>,
        subtitleCallback: (SubtitleFile) -> Unit,
        publish: suspend (ExtractorLink) -> Unit,
    ) = coroutineScope {
        val origin = AfterDarkDomainResolver.DEFAULT_ORIGIN
        // Subtitle metadata and checks are independent of media probes.
        // Use a structured child: it cannot outlive this loadLinks request.
        launch {
            withTimeoutOrNull(30_000L) {
                val tracks = LinkedHashSet<ParsedSubtitle>()
                sources.forEach { tracks.addAll(it.subtitles) }
                val gate = Semaphore(4)
                val emitLock = Mutex()
                val emittedTracks = HashSet<ParsedSubtitle>()
                coroutineScope {
                    tracks.forEach { track ->
                        launch trackLaunch@ {
                            try {
                                val playable = gate.withPermit { AfterDarkSubtitles.playable(track, origin) } ?: return@trackLaunch
                                emitLock.withLock {
                                    if (emittedTracks.add(playable)) {
                                        subtitleCallback(newSubtitleFile(playable.language, playable.url) {
                                            headers = playable.headers
                                        })
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                Log.w(PROVIDER_TAG, "Piste ${track.language}: ${error.javaClass.simpleName}")
                            }
                        }
                    }
                }
            } ?: Log.w(PROVIDER_TAG, "Budget sous-titres atteint; les pistes validées restent disponibles")
        }

        val seen = HashSet<List<String>>()
        val emittedMedia = HashSet<List<String>>()

        suspend fun emitMedia(source: ParsedSource, media: ResolvedWebMedia) {
            if (!emittedMedia.add(AfterDarkSourcePolicy.mediaKey(source, media))) {
                Log.i(PROVIDER_TAG, "Média identique ignoré service=${source.service} langue=${source.language.orEmpty()}")
                return
            }
            publish(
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
        }

        fun isDirectCandidate(source: ParsedSource): Boolean =
            !AfterDarkSourcePolicy.isEmbed(source) && (directType(source) != null || source.proxied)
        fun sourceHeaders(source: ParsedSource): Map<String, String> = LinkedHashMap(source.headers).apply {
            if (keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                put("User-Agent", mediaUserAgent)
            }
        }
        val emissionLock = Mutex()
        val directSources = sources.filter(::isDirectCandidate)
        // Bound in-flight probes to three; emit each completed result immediately.
        for (batch in directSources.chunked(3)) {
            coroutineScope {
                batch.map { source -> async {
                    val checked = validateResolvedMedia(ResolvedWebMedia(
                        url = source.url,
                        referer = source.referer ?: "$mainUrl/",
                        headers = sourceHeaders(source),
                        type = mediaHint(directType(source)),
                    ))
                    if (checked != null) emissionLock.withLock { emitMedia(source, checked) }
                } }.awaitAll()
            }
        }
        // Extractors may share state; keep their callbacks serial.
        for (source in sources.filterNot(::isDirectCandidate)) {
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
            val nativePriorityEmbed = isEmbed && AfterDarkSourcePolicy.isKnownNative(source)
            val sourceReferer = source.referer ?: "$mainUrl/"
            val sourceHeaders = LinkedHashMap<String, String>(source.headers)
            if (sourceHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                sourceHeaders["User-Agent"] = mediaUserAgent
            }

            if (isEmbed) {
                val nativeResolved = runCatching {
                    AfterDarkNativeEmbedApi.resolve(source, sourceReferer)
                        ?: AfterDarkNativeEmbedResolver.resolve(
                            source = source,
                            referer = sourceReferer,
                            userAgent = mediaUserAgent,
                        )
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(
                        PROVIDER_TAG,
                        "Résolution embed native impossible service=${source.service} host=$sourceHost",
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
                        publish(link)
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
                    publish(link)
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
                    "Lecteur intégré sans flux vérifié, " +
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

    private companion object {
        const val PROVIDER_TAG = "AfterDarkProvider"
        const val LOAD_LINKS_HOST_MS = 330_000L
        const val LOAD_LINKS_WORK_MS = 320_000L
    }
}
