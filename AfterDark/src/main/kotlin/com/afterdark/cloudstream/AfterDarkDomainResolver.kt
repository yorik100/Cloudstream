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

    @Volatile
    private var nativeValidatedOrigin: String? = null

    fun isNativeValidated(origin: String): Boolean = nativeValidatedOrigin == origin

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
        nativeValidatedOrigin = null
        Log.i(TAG, "Domaine invalidé après erreur catalogue")
        true
    }

    /**
     * Resolves the current AfterDark origin with the regular CloudStream HTTP
     * client. Only a successful resolution is cached, and only in RAM.
     *
     * Ordinary failures are not remembered. An access denial is kept only
     * for a short cooldown to avoid repeating simultaneous denied requests.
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
            // false: attempted but not known to be a Cloudflare denial;
            // true: the same trusted domain was denied by Cloudflare already.
            // Avoid sending another identical request via KeepLink/default.
            val attempted = mutableMapOf<String, Boolean>()
            Log.i(TAG, "Diagnostic v135 : début résolution du domaine")
            resolveWithClassicHttp(attempted)?.let { origin ->
                cachedOrigin = origin
                lastFailureMessage = null
                lastDeniedAt = 0L
                Log.i(TAG, "Domaine AfterDark obtenu depuis topsitestreaming.club : $origin")
                return@withLock origin
            }

            // The registry has already published the correct first-party host.
            // Its Cloudflare challenge is NOT a reason to run domain fallbacks.
            // Let catalogue/search use normal, user-assisted verification.
            if (registryHealthy && cloudflareVerificationRequired) {
                registryPublishedOrigin?.let { published ->
                    cachedOrigin = published
                    lastFailureMessage = "GoStrm : vérification Cloudflare requise"
                    Log.w(TAG, "Registre valide ; GoStrm demande une vérification Cloudflare : $published")
                    // Do not wait for the first home/catalogue request: begin the
                    // first-party browser verification as soon as the registry
                    // positively identifies the host and reports a challenge.
                    AfterDarkBrowserCatalogue.startVerification(published)
                    return@withLock published
                }
            }
            // The registry has positively identified the origin. A plain 403
            // is an access denial, not evidence that the origin has changed.
            // Do not probe the same denied site again through fallback paths.
            if (registryHealthy && lastFailureMessage == ACCESS_DENIED_403) {
                lastDeniedAt = android.os.SystemClock.elapsedRealtime()
                Log.w(TAG, "Domaine publié confirmé, accès refusé HTTP 403 ; arrêt sans WebView ni secours redondant")
                return@withLock null
            }
            Log.w(TAG, if (registryHealthy) {
                "Registre fonctionnel, mais accès GoStrm non confirmé : essai de KeepLinkAfterDark.txt"
            } else {
                "Registre inaccessible ou publication absente : essai de KeepLinkAfterDark.txt"
            })
            resolveFromKeepLink(attempted)?.let { origin ->
                cachedOrigin = origin
                lastFailureMessage = null
                lastDeniedAt = 0L
                Log.i(TAG, "Domaine AfterDark obtenu depuis KeepLinkAfterDark.txt : $origin")
                return@withLock origin
            }

            // A fresh install must still work when the announcement or GitHub
            // registry is unavailable. Validate the shipped origin as well.
            Log.i(TAG, "Validation du domaine de secours intégré : $DEFAULT_ORIGIN")
            validateWithClassicHttp(DEFAULT_ORIGIN, attempted, trustedFallback = true)?.let { origin ->
                cachedOrigin = origin
                if (!cloudflareVerificationRequired) lastFailureMessage = null
                lastDeniedAt = 0L
                return@withLock origin
            }
            if (publishedBrowserCandidate == null && browserProbeUseful(lastFailureMessage)) {
                // The built-in origin is the very last fallback, and its actual
                // identity is still verified only by the JSON parser/WebView.
                publishedBrowserCandidate = DEFAULT_ORIGIN
                Log.w(TAG, "Secours intégré : échec HTTP natif ; vérification par WebView")
            }
            publishedBrowserCandidate?.let { advertised ->
                // The published HTTPS URL is trusted, but its API will be
                // checked by the existing first-party WebView/JSON parser.
                // Never accept the URL merely because it looks like a site.
                cachedOrigin = advertised
                lastDeniedAt = 0L
                lastFailureMessage = "GoStrm : vérification dans le navigateur requise"
                Log.w(TAG, "Domaine publié non joignable par HTTP natif ; " +
                    "vérification WebView sur $advertised")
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

    /** Recheck a previously discovered origin using the ordinary HTTP client.
     * No challenge handling, alternate identity or automatic retry here. */
    suspend fun recheckCatalogueAccess(origin: String): Boolean = resolutionMutex.withLock {
        if (cachedOrigin != origin) return@withLock false
        if (nativeValidatedOrigin == origin) return@withLock true
        val response = try {
            app.get(
                url = "$origin/api/explore/films",
                headers = NATIVE_VALIDATION_HEADERS + ("Accept" to "application/json"),
                cacheTime = 0,
                timeout = CLASSIC_TIMEOUT_SECONDS,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            lastFailureMessage = "GoStrm : connexion impossible (${error.javaClass.simpleName})"
            Log.w(TAG, "Nouvel essai HTTP : ${error.javaClass.simpleName}")
            return@withLock false
        }
        val raw = response.okhttpResponse
        val finalOrigin = normalizeOrigin(raw.request.url.toString())
        val code = raw.code
        Log.i(TAG, "Nouvel essai HTTP $code ; cf-mitigated=${raw.header("cf-mitigated").orEmpty()} ; " +
            "cf-ray=${raw.header("cf-ray").orEmpty()}")
        if (code !in 200..299 || finalOrigin != origin) {
            lastFailureMessage = "GoStrm : accès non confirmé (HTTP $code)"
            return@withLock false
        }
        val valid = runCatching {
            AfterDarkCatalogue.parse(response.text, home = true).any { it.optString("title").isNotBlank() }
        }.getOrDefault(false)
        if (!valid) {
            lastFailureMessage = "GoStrm : réponse de validation non reconnue"
            return@withLock false
        }
        nativeValidatedOrigin = origin
        lastFailureMessage = null
        cloudflareVerificationRequired = false
        true
    }

    private suspend fun resolveWithClassicHttp(attempted: MutableMap<String, Boolean>): String? {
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
        return validateWithClassicHttp(publishedOrigin, attempted).also { validated ->
            if (validated == null && browserProbeUseful(lastFailureMessage)) {
                publishedBrowserCandidate = publishedOrigin
                Log.w(TAG, "Registre : candidat publié conservé pour vérification WebView")
            }
        }
    }

    /**
     * Fallback equivalent to Frembed's KeepLink path: read the first valid
     * HTTPS origin published in KeepLinkAfterDark.txt, then validate the actual site
     * before accepting or caching it. Nothing is persisted on the device.
     */
    private suspend fun resolveFromKeepLink(attempted: MutableMap<String, Boolean>): String? {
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
            validateWithClassicHttp(candidate, attempted, trustedFallback = true)?.let { return it }
            if (publishedBrowserCandidate == null && browserProbeUseful(lastFailureMessage)) {
                publishedBrowserCandidate = candidate
                Log.w(TAG, "KeepLink : candidat publié conservé pour vérification WebView")
            }
        }
        return null
    }

    private suspend fun validateWithClassicHttp(
        candidateOrigin: String, attempted: MutableMap<String, Boolean>,
        trustedFallback: Boolean = false,
    ): String? {
        val normalizedCandidate = normalizeOrigin(candidateOrigin) ?: run {
            Log.w(TAG, "Validation : origine syntaxiquement invalide")
            return null
        }
        if (isSourceOrigin(normalizedCandidate)) {
            Log.w(TAG, "Validation : le candidat est le registre lui-même")
            return null
        }
        val previousCloudflareDenial = attempted[normalizedCandidate]
        if (previousCloudflareDenial != null) {
            if (trustedFallback && previousCloudflareDenial) {
                Log.w(TAG, "Source de secours reconnue après précédent refus Cloudflare : $normalizedCandidate")
                cloudflareVerificationRequired = true
                lastFailureMessage = "GoStrm : accès HTTP 403 non confirmé"
                AfterDarkBrowserCatalogue.startVerification(normalizedCandidate)
                return normalizedCandidate
            }
            Log.i(TAG, "Candidat déjà testé, requête ignorée : $normalizedCandidate")
            return null
        }
        attempted[normalizedCandidate] = false
        Log.i(TAG, "Validation HTTP de $normalizedCandidate")

        val response = runCatching {
            app.get(
                url = "$normalizedCandidate/",
                headers = NATIVE_VALIDATION_HEADERS,
                cacheTime = 0,
                timeout = CLASSIC_TIMEOUT_SECONDS,
            )
        }.onFailure { error ->
            if (error is CancellationException) throw error
            lastFailureMessage = "GoStrm : connexion impossible (${error.javaClass.simpleName})"
            Log.w(TAG, "Validation HTTP classique impossible pour $normalizedCandidate", error)
        }.getOrNull() ?: return null

        Log.i(TAG, "Validation $normalizedCandidate HTTP ${response.okhttpResponse.code} " +
            "type=${response.okhttpResponse.header("Content-Type")?.substringBefore(';').orEmpty()} " +
            "hôteFinal=${response.okhttpResponse.request.url.host}")
        if (response.okhttpResponse.code !in 200..299) {
            val code = response.okhttpResponse.code
            if (code == 403 || code == 503) {
                val mitigation = response.okhttpResponse.header("cf-mitigated")
                val cloudflareServer = response.okhttpResponse.header("Server")
                    ?.contains("cloudflare", ignoreCase = true) == true
                val cloudflareRay = response.okhttpResponse.header("cf-ray") != null
                val errorHtml = runCatching { response.text }.getOrDefault("")
                val challenge = isChallengeResponse(mitigation, errorHtml)
                val title = ERROR_PAGE_TITLE.find(errorHtml.take(12_000))?.groupValues?.get(1)
                    ?.replace(HTML_TAG, " ")?.replace(WHITESPACE, " ")?.trim()?.take(120).orEmpty()
                Log.w(TAG, "Réponse HTTP $code : challengeCloudflare=$challenge " +
                    "serveurCloudflare=$cloudflareServer cfRayPrésent=$cloudflareRay " +
                    "cf-mitigated=${mitigation.orEmpty()} cf-ray=${response.okhttpResponse.header("cf-ray").orEmpty()} " +
                    "titreErreur=$title codeCloudflare=${AfterDarkHttpErrorDiagnostic.cloudflareCode(errorHtml) ?: "non indiqué"}")
                if (code == 403 && !challenge) {
                    lastFailureMessage = ACCESS_DENIED_403
                    val errorCode = AfterDarkHttpErrorDiagnostic.cloudflareCode(errorHtml)
                    Log.w(TAG, "HTTP 403 sans challenge identifié : accès refusé, pas de vérification automatique ; " +
                        "codeCloudflare=${errorCode ?: "non indiqué"}")
                    return null
                }
                if (challenge) cloudflareVerificationRequired = true
                if (code == 403 || challenge) {
                    lastFailureMessage = if (challenge) {
                        "GoStrm : vérification Cloudflare requise (HTTP $code)"
                    } else {
                        "GoStrm : accès refusé par le serveur (HTTP $code)"
                    }
                }
            }
            // The registry can be blocked on a real phone while GitHub KeepLink
            // is reachable. KeepLink/default are pre-existing trusted sources:
            // a Cloudflare denial proves the host responds, not that it is dead.
            // This branch is never used for arbitrary URL candidates.
            val cloudflareDenial = mayUseTrustedFallbackWithCloudflare(
                trustedFallback = true, code = code,
                mitigation = response.okhttpResponse.header("cf-mitigated"),
                html = runCatching { response.text.take(12_000) }.getOrDefault(""),
                cloudflareServer = cloudflareServerHeader(response.okhttpResponse.header("Server")),
                cloudflareRay = response.okhttpResponse.header("cf-ray") != null,
            )
            if (cloudflareDenial) attempted[normalizedCandidate] = true
            if (trustedFallback && cloudflareDenial) {
                cloudflareVerificationRequired = true
                lastFailureMessage = "GoStrm : accès HTTP $code non confirmé"
                Log.w(TAG, "Source de secours reconnue, mais accès HTTP $code : $normalizedCandidate")
                AfterDarkBrowserCatalogue.startVerification(normalizedCandidate)
                return normalizedCandidate
            }
            lastFailureMessage = "GoStrm : HTTP $code"
            Log.w(TAG, "Domaine rejeté : HTTP $code")
            return null
        }
        val html = response.text
        val recognizableFrontend = looksLikeAfterDarkApplication(html)
        Log.i(TAG, "Validation HTML : taille=${html.length} frontendReconnu=$recognizableFrontend " +
            "titreReconnu=${APPLICATION_TITLE.containsMatchIn(html)} " +
            "assetIndex=${html.contains("/assets/index-", ignoreCase = true)} " +
            "script=${html.contains("<script", ignoreCase = true)}")

        val finalOrigin = response.okhttpResponse.request.url.let { url ->
            val scheme = url.scheme
            val host = url.host.lowercase().removePrefix("www.")
            if (scheme != "https" || host.isBlank() || url.port != 443) {
                Log.w(TAG, "Domaine rejeté : redirection finale incompatible (schéma=$scheme, port=${url.port})")
                return null
            }
            "https://$host"
        }
        if (isSourceOrigin(finalOrigin)) {
            Log.w(TAG, "Domaine rejeté : redirection vers le registre")
            return null
        }

        // The HTML title and asset names are only hints, not mandatory when
        // a real catalogue response confirms the application's identity.
        if (!recognizableFrontend) {
            val catalogue = try {
                app.get(
                    url = "$finalOrigin/api/explore/films",
                    headers = NATIVE_VALIDATION_HEADERS + ("Accept" to "application/json"),
                    referer = "$finalOrigin/",
                    cacheTime = 0,
                    timeout = 5L,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Validation catalogue impossible : ${error.javaClass.simpleName}", error)
                return null
            }
            Log.i(TAG, "Validation catalogue HTTP ${catalogue.okhttpResponse.code} " +
                "type=${catalogue.okhttpResponse.header("Content-Type")?.substringBefore(';').orEmpty()}")
            if (catalogue.okhttpResponse.code !in 200..299) {
                Log.w(TAG, "Domaine rejeté : HTTP ${catalogue.okhttpResponse.code} sur le catalogue")
                return null
            }
            val items = runCatching { AfterDarkCatalogue.parse(catalogue.text, home = true) }
                .onFailure { error -> Log.w(TAG, "Validation catalogue : JSON non reconnu (${error.javaClass.simpleName})") }
                .getOrNull().orEmpty()
            Log.i(TAG, "Validation catalogue : ${items.size} éléments lus")
            if (items.none { it.optString("title").isNotBlank() }) {
                Log.w(TAG, "Domaine $finalOrigin : frontend et catalogue non reconnus")
                return null
            }
            Log.i(TAG, "Domaine validé par le JSON du catalogue")
        }
        Log.i(TAG, "Domaine validé : $finalOrigin")
        cloudflareVerificationRequired = false
        nativeValidatedOrigin = finalOrigin
        return finalOrigin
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
        private const val ACCESS_DENIED_403 = "GoStrm : accès refusé par le serveur (HTTP 403)"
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

        // A native HTTP request must identify the native client, not claim
        // to be Chrome or borrow a browser's security clearance cookies.
        internal val NATIVE_VALIDATION_HEADERS = mapOf(
            "User-Agent" to "AfterDark/135 (CloudStream plugin)",
            "Accept" to "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "fr-FR,fr;q=0.9,en;q=0.7",
        )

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
