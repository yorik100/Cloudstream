package com.purstream.cloudstream

import com.lagradost.cloudstream3.ErrorLoadingException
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
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.purstream.cloudstream.PurstreamProtocol as Site
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

class PurstreamProvider : MainAPI() {
    override var name = "Purstream"
    override var mainUrl = PurstreamDomainResolver.DEFAULT
    override var lang = "fr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val usesWebView = false
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf(
        "movie" to "Derniers films Purstream",
        "tv" to "Dernières séries Purstream",
    )

    private val resolver = PurstreamDomainResolver(read = { url ->
        try {
            val response = app.get(url, cacheTime = 0, timeout = 5L)
            if (response.code in 200..299) response.text else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    })

    private data class Result(val origin: String, val items: Any)

    private suspend fun request(path: String, refererPath: String = "/"): Result {
        var failed: String? = null
        repeat(2) {
            val origin = resolver.resolve(failed)
                ?: throw ErrorLoadingException("Purstream est momentanément inaccessible.")
            mainUrl = origin
            val response = try {
                app.get(
                    url = Site.apiBase(origin) + path,
                    referer = origin + refererPath,
                    headers = mapOf("Accept" to "application/json", "Origin" to origin),
                    cacheTime = 0,
                    timeout = 15L,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (response != null) {
                if (response.code !in 200..299) {
                    throw ErrorLoadingException("Purstream a renvoyé une erreur HTTP ${response.code}.")
                }
                val body = response.text
                val items = Site.items(body)
                if (items != null) return Result(origin, items)
                if (!body.trimStart().startsWith("<")) {
                    throw ErrorLoadingException("Purstream n’a renvoyé aucune donnée exploitable.")
                }
            }
            // A stale domain can return the wiki's HTML instead of the API envelope.
            failed = origin
        }
        throw ErrorLoadingException("Réponse Purstream indisponible.")
    }

    private fun Result.obj() = items as? JSONObject
        ?: throw ErrorLoadingException("Format de réponse Purstream inattendu.")

    private fun resultCards(origin: String, cards: List<Site.Card>): List<SearchResponse> = cards.map { card ->
        val url = origin + card.ref.detailPath(card.title)
        if (card.ref.tv) {
            newTvSeriesSearchResponse(card.title, url, TvType.TvSeries) {
                year = card.year
                posterUrl = card.poster
            }
        } else {
            newMovieSearchResponse(card.title, url, TvType.Movie) {
                year = card.year
                posterUrl = card.poster
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page < 1 || request.data !in setOf("movie", "tv")) {
            return newHomePageResponse(request, emptyList<SearchResponse>(), false)
        }
        val answer = this.request(Site.catalogPath(request.data, page), "/catalog?types=${request.data}")
        val catalog = Site.catalog(answer.obj(), page)
        return newHomePageResponse(request, resultCards(answer.origin, catalog.cards), catalog.hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val path = Site.searchPath(query) ?: return emptyList()
        val answer = request(path)
        return resultCards(answer.origin, Site.search(answer.obj()))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private fun LoadResponse.applySheet(sheet: Site.Sheet) {
        posterUrl = sheet.card.poster
        backgroundPosterUrl = sheet.wallpaper
        year = sheet.card.year
        tags = sheet.genres
        plot = sheet.plot
        score = Score.from100(sheet.rating)
    }

    override suspend fun load(url: String): LoadResponse {
        val ref = Site.ref(url) ?: throw ErrorLoadingException("Adresse Purstream invalide.")
        val answer = request("/media/${ref.id}/sheet")
        val sheet = Site.sheet(answer.obj(), ref)
            ?: throw ErrorLoadingException("Cette fiche Purstream n’est pas disponible.")
        val title = sheet.card.title
        val path = ref.detailPath(title)
        if (!ref.tv) {
            val watch = Site.Watch(ref)
            return newMovieLoadResponse(title, answer.origin + path, TvType.Movie, answer.origin + watch.path()) {
                applySheet(sheet)
                duration = sheet.minutes
            }
        }

        // The season list includes episode metadata. Do not invent episodes from totals.
        val seasons = request("/media/${ref.id}/seasons", path)
        val rows = seasons.items as? JSONArray
            ?: throw ErrorLoadingException("Saisons Purstream indisponibles.")
        val episodes = Site.episodes(rows).map { info ->
            val watch = Site.Watch(ref, info.season, info.number)
            newEpisode(url = seasons.origin + watch.path(), fix = false, initializer = {
                name = info.name
                season = info.season
                episode = info.number
                posterUrl = info.poster
                description = info.overview
            })
        }
        if (episodes.isEmpty()) throw ErrorLoadingException("Aucun épisode disponible sur Purstream.")
        return newTvSeriesLoadResponse(title, seasons.origin + path, TvType.TvSeries, episodes) {
            applySheet(sheet)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val watch = Site.watch(data) ?: return false
        val path = watch.path()
        val answer = request(watch.streamPath(), path)
        val sources = Site.sources(answer.obj(), watch)
        for (stream in sources) {
            val linkType = when (stream.format) {
                Site.Format.HLS -> ExtractorLinkType.M3U8
                Site.Format.DASH -> ExtractorLinkType.DASH
                Site.Format.VIDEO -> ExtractorLinkType.VIDEO
            }
            callback(newExtractorLink(
                source = name,
                name = "Purstream · ${stream.name}",
                url = stream.url,
                type = linkType,
            ) {
                referer = answer.origin + path
                quality = stream.height ?: getQualityFromName(stream.name)
                headers = mapOf("Origin" to answer.origin)
            })
        }
        return sources.isNotEmpty()
    }
}
