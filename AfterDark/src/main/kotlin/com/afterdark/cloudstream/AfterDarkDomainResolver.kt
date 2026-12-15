package com.afterdark.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URI

internal class AfterDarkDomainResolver {
    private val resolutionMutex = Mutex()

    @Volatile
    private var cachedOrigin: String? = null

    private var lastCatalogueInvalidation = 0L

    @Volatile
    var lastFailureMessage: String? = null
        private set
    private var lastDeniedAt = 0L

    @Volatile
    var cloudflareVerificationRequired = false
        private set
    // The directory can be healthy even while the target site denies HTTP access.
    private var registryHealthy = false
    private var registryPublishedOrigin: String? = null
    // Browser fallback is allowed only for a host advertised by the directory
    // or the valid GitHub KeepLink. Native transport failures are not proof
    // that the advertised host is wrong on a real Android phone.
    private var publishedBrowserCandidate: String? = null

    /** Avoid a permanent stale origin and simultaneous refresh storms. */
    suspend fun invalidate(expectedOrigin: String): Boolean = resolutionMutex.withLock {
        if (cachedOrigin != expectedOrigin) return@withLock false
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastCatalogueInvalidation != 0L && now - lastCatalogueInvalidation < 60_000L) {
            return@withLock false
        }
        lastCatalogueInvalidation = now
        cachedOrigin = null
        Log.i(TAG, "Domaine invalidé après erreur catalogue")
        true
    }

    /**
     * Resolves the currently published AfterDark origin from the registry,
     * KeepLink, or the built-in fallback. The GoStrm origin itself is never
     * validated with CloudStream's native HTTP client. Access is verified only
     * by the existing invisible browser session.
     */
    suspend fun resolve(): String? {
        cachedOrigin?.let { return it }

        return resolutionMutex.withLock {
            cachedOrigin?.let { return@withLock it }

            val now = android.os.SystemClock.elapsedRealtime()
            if (lastDeniedAt != 0L && now - lastDeniedAt < DENIAL_COOLDOWN_MS) {
                // The startup probe and home-page requests can arrive together.
                // Do not immediately repeat a request the server has just refused.
                return@withLock null
            }
            lastFailureMessage = null
            cloudflareVerificationRequired = false
            registryHealthy = false
            registryPublishedOrigin = null
            publishedBrowserCandidate = null
            Log.i(TAG, "Diagnostic v136 : début résolution du domaine")
            resolveFromRegistry()?.let { origin ->
                cachedOrigin = origin
                lastFailureMessage = null
                lastDeniedAt = 0L
                Log.i(TAG, "Domaine AfterDark obtenu depuis topsitestreaming.club : $origin")
                return@withLock origin
            }

            Log.w(TAG, if (registryHealthy) {
                "Registre fonctionnel, mais accès GoStrm non confirmé : essai de KeepLinkAfterDark.txt"
            } else {
                "Registre inaccessible ou publication absente : essai de KeepLinkAfterDark.txt"
            })
            resolveFromKeepLink()?.let { origin ->
                cachedOrigin = origin
                lastFailureMessage = null
                lastDeniedAt = 0L
                Log.i(TAG, "Domaine AfterDark obtenu depuis KeepLinkAfterDark.txt : $origin")
                return@withLock origin
            }

            // A fresh install must still work when the announcement or GitHub
            // registry is unavailable. The built-in origin is never probed by
            // the native HTTP client: the browser is the sole access verifier.
            Log.i(TAG, "Domaine de secours intégré : $DEFAULT_ORIGIN (sans validation HTTPS native)")
            if (publishedBrowserCandidate == null) {
                publishedBrowserCandidate = DEFAULT_ORIGIN
                lastFailureMessage = "GoStrm : vérification navigateur en cours"
                AfterDarkBrowserCatalogue.startVerification(DEFAULT_ORIGIN)
            }
            publishedBrowserCandidate?.let { advertised ->
                // The published HTTPS URL is trusted, but its API will be
                // checked by the existing first-party WebView/JSON parser.
                // Never accept the URL merely because it looks like a site.
                cachedOrigin = advertised
                lastDeniedAt = 0L
                lastFailureMessage = "GoStrm : vérification dans le navigateur requise"
                Log.i(TAG, "Domaine publié résolu ; vérification WebView sur $advertised")
                AfterDarkBrowserCatalogue.startVerification(advertised)
                return@withLock advertised
            }
            if (lastFailureMessage == null) {
                lastFailureMessage = "GoStrm : résolution impossible (registre, KeepLink et secours indisponibles)"
            }
            // Avoid hiding the real failure behind a generic missing-link error.
            Log.w(TAG, "Aucun domaine GoStrm utilisable : ${lastFailureMessage}")
            if (lastFailureMessage?.contains("HTTP 403") == true ||
                lastFailureMessage?.contains("HTTP 503") == true) {
                lastDeniedAt = android.os.SystemClock.elapsedRealtime()
            }
            null
        }
    }

    private suspend fun resolveFromRegistry(): String? {
        val source = runCatching {
            app.get(
                url = SOURCE_URL,
                headers = SOURCE_HEADERS,
                cacheTime = 0,
                timeout = CLASSIC_TIMEOUT_SECONDS,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            lastFailureMessage = "Registre indisponible : ${error.javaClass.simpleName}"
            Log.w(TAG, "Échec du registre avec le client HTTP classique", error)
        }.getOrNull() ?: return null

        Log.i(TAG, "Registre HTTP ${source.okhttpResponse.code} type=${source.okhttpResponse.header("Content-Type")?.substringBefore(';').orEmpty()} hôteFinal=${source.okhttpResponse.request.url.host}")
        if (source.okhttpResponse.code !in 200..299) {
            lastFailureMessage = "Registre : HTTP ${source.okhttpResponse.code}"
            Log.w(TAG, lastFailureMessage.orEmpty())
            return null
        }

        // Only the directory's "Voir le site" button may publish an origin.
        // Read data-url, never data-smartlink, href or any other link.
        // An invalid or ambiguous target must fall back to GitHub.
        val published = extractCurrentOrigins(source.text)
        Log.i(TAG, "Registre : ${published.size} domaine(s) extrait(s) du bouton Voir le site")
        val publishedOrigin = published.singleOrNull() ?: run {
            lastFailureMessage = "Registre : lien Voir le site absent ou ambigu"
            Log.w(TAG, lastFailureMessage.orEmpty())
            return null
        }
        registryHealthy = true
        Log.i(TAG, "Registre : candidat $publishedOrigin")
        registryPublishedOrigin = publishedOrigin
        publishedBrowserCandidate = publishedOrigin
        lastFailureMessage = "GoStrm : vérification navigateur en cours"
        Log.i(TAG, "Registre : domaine publié accepté sans validation HTTPS native ; vérification WebView demandée")
        AfterDarkBrowserCatalogue.startVerification(publishedOrigin)
        return publishedOrigin
    }

    /**
     * Fallback equivalent to Frembed's KeepLink path: read the first valid
     * HTTPS origin published in KeepLinkAfterDark.txt. The target site itself is
     * not probed natively; the invisible WebView verifies access. Nothing is
     * persisted on the device.
     */
    private suspend fun resolveFromKeepLink(): String? {
        val response = runCatching {
            app.get(
                url = KEEP_LINK_URL,
                headers = mapOf(
                    "Accept" to "text/plain",
                    "User-Agent" to SOURCE_HEADERS["User-Agent"].orEmpty(),
                ),
                cacheTime = 0,
                timeout = KEEP_LINK_TIMEOUT_SECONDS,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            lastFailureMessage = "KeepLink : ${error.javaClass.simpleName}"
            Log.w(TAG, "Lecture de KeepLinkAfterDark.txt impossible", error)
        }.getOrNull() ?: return null

        Log.i(TAG, "KeepLink HTTP ${response.okhttpResponse.code} type=${response.okhttpResponse.header("Content-Type")?.substringBefore(';').orEmpty()}")
        if (response.okhttpResponse.code !in 200..299) {
            lastFailureMessage = "KeepLink : HTTP ${response.okhttpResponse.code}"
            return null
        }

        val candidates = response.text.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .mapNotNull(::normalizeOrigin)
            .distinct().toList()
        Log.i(TAG, "KeepLink : ${candidates.size} domaine(s) valide(s) syntaxiquement")
        if (candidates.isEmpty()) lastFailureMessage = "KeepLink : aucun domaine HTTPS valide"
        for (candidate in candidates) {
            Log.i(TAG, "KeepLink : candidat $candidate")
            if (isSourceOrigin(candidate)) continue
            publishedBrowserCandidate = candidate
            lastFailureMessage = "GoStrm : vérification navigateur en cours"
            Log.i(TAG, "KeepLink : domaine accepté sans validation HTTPS native ; vérification WebView demandée")
            AfterDarkBrowserCatalogue.startVerification(candidate)
            return candidate
        }
        return null
    }

    internal companion object {
        const val LEGACY_PREFERENCES_NAME = "afterdark_domains"
        const val DEFAULT_ORIGIN = "https://gostrm.mom"
        const val SOURCE_ORIGIN = "https://topsitestreaming.club"
        const val SOURCE_URL = "$SOURCE_ORIGIN/sites/afterdark/"
        const val SOURCE_HOST = "topsitestreaming.club"
        const val KEEP_LINK_ORIGIN = "https://raw.githubusercontent.com"
        const val KEEP_LINK_URL =
            "$KEEP_LINK_ORIGIN/yorik100/Cloudstream/refs/heads/main/KeepLinkAfterDark.txt"
        const val CLASSIC_TIMEOUT_SECONDS = 15L
        const val KEEP_LINK_TIMEOUT_SECONDS = 8L
        const val TAG = "AfterDarkResolver"
        const val DENIAL_COOLDOWN_MS = 5_000L
        private val ERROR_PAGE_TITLE = Regex(
            """<title\b[^>]*>(.*?)</title\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

        // The Server and CF-Ray headers alone do not prove a challenge.
        /** A published link may be checked after a transport failure or 503,
         * but not after a definite access denial or 404/410. */
        internal fun browserProbeUseful(failure: String?): Boolean = failure != null &&
            (failure.startsWith("GoStrm : connexion impossible") ||
                failure.startsWith("GoStrm : HTTP 503"))

        internal fun cloudflareServerHeader(header: String?): Boolean =
            header?.contains("cloudflare", ignoreCase = true) == true

        /** A published fallback may enter verification only on positive challenge
         * evidence. Server and CF-Ray headers alone do not identify a challenge. */
        internal fun mayUseTrustedFallbackWithCloudflare(
            trustedFallback: Boolean,
            code: Int,
            mitigation: String?,
            html: String,
            cloudflareServer: Boolean,
            cloudflareRay: Boolean,
        ): Boolean = trustedFallback && (code == 403 || code == 503) &&
            isChallengeResponse(mitigation, html)

        internal fun isChallengeResponse(mitigation: String?, html: String): Boolean =
            mitigation?.trim()?.equals("challenge", ignoreCase = true) == true ||
                (html.contains("/cdn-cgi/challenge-platform/", ignoreCase = true) &&
                    (html.contains("cf_chl_opt", ignoreCase = true) ||
                        html.contains("Just a moment", ignoreCase = true)))


        val SOURCE_HEADERS = mapOf(
            "User-Agent" to (
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/149.0 Mobile Safari/537.36"
                ),
            "Accept" to "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "fr-FR,fr;q=0.9,en;q=0.7",
        )

        private val BUTTON_TAG = Regex(
            """(<button\b(?:[^>"']|"[^"]*"|'[^']*')*>)(.*?)</button\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        // Consume full attributes, including unrelated quoted values, so text
        // resembling data-url inside another attribute cannot become a target.
        private val ATTRIBUTE = Regex(
            """\s+([^\s=<>/"']+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""",
        )
        private val NON_CONTENT = Regex(
            """<!--.*?-->|<(script|style|template)\b[^>]*>.*?</\1\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val SVG = Regex(
            """<svg\b[^>]*>.*?</svg\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val HTML_TAG = Regex("<[^>]+>")
        private val WHITESPACE = Regex("\\s+")
        private val APPLICATION_TITLE = Regex(
            "<title\\b[^>]*>\\s*(?:Afterdark|Gostrm)\\b",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Extract only the explicit directory CTA, without visiting sponsored
         * links. Repeated equivalent buttons are fine; conflicting or invalid
         * matching buttons force the independent GitHub fallback.
         */
        fun extractCurrentOrigins(html: String): List<String> {
            val candidates = mutableSetOf<String>()
            for (match in BUTTON_TAG.findAll(NON_CONTENT.replace(html, ""))) {
                val attributes = ATTRIBUTE.findAll(match.groupValues[1])
                    .groupBy { it.groupValues[1].lowercase() }
                fun attribute(name: String): String? = attributes[name]
                    ?.singleOrNull()
                    ?.let { attr -> (2..4).firstNotNullOfOrNull { attr.groups[it]?.value } }

                val classes = attribute("class")?.split(WHITESPACE)
                    ?.map { it.lowercase() }.orEmpty()
                if ("src" !in classes || "visit" !in classes) continue

                val label = HTML_TAG.replace(SVG.replace(match.groupValues[2], ""), " ")
                    .replace("&nbsp;", " ", ignoreCase = true)
                    .replace("&#160;", " ", ignoreCase = true)
                    .trim()
                    .replace(WHITESPACE, " ")
                if (!label.equals("Voir le site", ignoreCase = true)) continue

                val origin = attribute("data-url")?.let(::normalizeOrigin)
                    ?.takeUnless(::isSourceOrigin) ?: return emptyList()
                candidates.add(origin)
            }
            return candidates.singleOrNull()?.let { listOf(it) }.orEmpty()
        }

        /**
         * HTTP 200 alone is not evidence of a working AfterDark frontend.
         * Reject expired landing sites, CDN placeholders and challenges that
         * return HTML 200, so the validated GitHub KeepLink can be tried.
         * This fingerprint matches the real AfterDark SPA, not the registry.
         */
        fun looksLikeAfterDarkApplication(html: String): Boolean {
            val branding = APPLICATION_TITLE.containsMatchIn(html) ||
                (html.contains("og:site_name", ignoreCase = true) &&
                    Regex("""content=["'](?:Afterdark|Gostrm)["']""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(html))
            val frontend = html.contains("/assets/index-", ignoreCase = true) &&
                html.contains("<script", ignoreCase = true)
            return branding && frontend
        }

        fun normalizeOrigin(rawValue: String): String? {
            val uri = runCatching { URI(rawValue.trim()) }.getOrNull() ?: return null
            val host = uri.host
                ?.lowercase()
                ?.removePrefix("www.")
                ?.takeIf { it.isNotBlank() }
                ?: return null

            if (uri.scheme != "https") return null
            if (uri.userInfo != null) return null
            if (uri.port != -1 && uri.port != 443) return null

            return "https://$host"
        }

        fun isSourceOrigin(origin: String): Boolean {
            val host = runCatching { URI(origin).host }.getOrNull() ?: return true
            return host.removePrefix("www.").equals(SOURCE_HOST, ignoreCase = true)
        }

    }
}
