package com.afterdark.cloudstream

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.utils.ExtractorLink

class AfterDarkProvider : MainAPI() {
    override var mainUrl = "https://gostrm.mom"
    override var name = "AfterDark"
    override var lang = "fr"
    override val hasMainPage = true
    override val usesWebView = false
    override val hasDownloadSupport = false
    override val hasChromecastSupport = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf("offline" to "AfterDark")

    private fun unavailable(): Nothing = throw ErrorLoadingException(
        "L’extension AfterDark n’est pas disponible actuellement. " +
            "Si vous êtes sur Android TV, vous pouvez utiliser l’application officielle : " +
            "https://gostrm.mom/application"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse = unavailable()
    override suspend fun search(query: String): List<SearchResponse> = unavailable()
    override suspend fun load(url: String): LoadResponse = unavailable()
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = unavailable()
}
