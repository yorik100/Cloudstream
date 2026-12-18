package com.flemmix.cloudstream

import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.LuluStream
import com.lagradost.cloudstream3.extractors.MixDrop
import com.lagradost.cloudstream3.extractors.Uqload
import com.lagradost.cloudstream3.extractors.Vidmoly
import com.lagradost.cloudstream3.extractors.Voe
import com.lagradost.cloudstream3.utils.ExtractorApi
import java.net.URI

/** Select one HTTP implementation per player. Never change a shared registry instance. */
internal object FlemmixNative {
    data class Route(val extractor: ExtractorApi, val via: String)

    private fun matches(api: ExtractorApi, family: String?) = when (family) {
        "voe" -> api is Voe
        "mixdrop" -> api is MixDrop
        "vidmoly" -> api is Vidmoly
        "lulu" -> api is LuluStream
        "dood" -> api is DoodLaExtractor
        "uqload" -> api is Uqload
        // Some Stable releases make Firestream final. Do not subclass it.
        "fire" -> api.javaClass.name in setOf(
            "com.lagradost.cloudstream3.extractors.Firestream",
            "com.lagradost.cloudstream3.extractors.FirestreamSite",
        )
        else -> false
    }

    fun select(family: String?, origin: String, registry: List<ExtractorApi>): Route? {
        // Vidara is parsed separately. StreamWish may launch a WebView.
        if (family !in setOf("voe", "mixdrop", "vidmoly", "lulu", "dood", "uqload", "fire")) {
            return null
        }
        val candidates = registry.asReversed().filter {
            it.javaClass.name.startsWith("com.lagradost.cloudstream3.extractors.") &&
                matches(it, family)
        }
        val exact = candidates.firstOrNull {
            it.mainUrl.trimEnd('/').equals(origin, ignoreCase = true)
        }
        if (exact != null) return Route(exact, "registre")
        // MixDrop consumes the supplied URL directly. Other families use mainUrl
        // for requests or playback headers and require a private, origin-bound instance.
        if (family == "mixdrop") {
            val api = candidates.firstOrNull { it.javaClass == MixDrop::class.java }
            if (api != null) return Route(api, "registre par famille")
        }
        val local = when (family) {
            "voe" -> object : Voe() { override val mainUrl = origin }
            "vidmoly" -> object : Vidmoly() { override val mainUrl = origin }
            "lulu" -> object : LuluStream() { override val mainUrl = origin }
            "dood" -> DoodLaExtractor().apply { mainUrl = origin }
            "uqload" -> Uqload().apply { mainUrl = origin }
            "mixdrop" -> MixDrop().apply { mainUrl = origin }
            else -> return null
        }
        return Route(local, "famille sur le domaine du lecteur")
    }

    fun accepts(url: String, embed: String): Boolean = runCatching {
        val uri = URI(url)
        val path = uri.path.orEmpty().lowercase()
        val target = url.substringBefore('#')
        uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && target != embed.substringBefore('#') &&
            path.isNotBlank() && path != "/" &&
            !path.endsWith(".html") && !path.endsWith(".htm") &&
            !path.endsWith("/error_nofile") && !path.endsWith("/error_nofile.mp4")
    }.getOrDefault(false)
}
