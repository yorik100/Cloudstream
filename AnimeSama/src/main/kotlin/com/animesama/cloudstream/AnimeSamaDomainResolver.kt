package com.animesama.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Referia's single labelled CTA -> GitHub KeepLink -> built-in HTTPS fallback. */
internal class AnimeSamaDomainResolver {
    private val lock = Mutex()
    private var cached: String? = null

    private var validatedAt = 0L

    suspend fun resolve(failed: String? = null): String = lock.withLock {
        cached?.let {
            if (it != failed && android.os.SystemClock.elapsedRealtime() - validatedAt < 900_000L)
                return@withLock it
        }
        cached = null
        val candidates = linkedSetOf<String>()
        val registry = request(REFERIA_URL)
        if (registry != null && registry.first in 200..299) {
            AnimeSamaParser.referiaDomain(registry.second)?.let {
                candidates.add(it)
                Log.i(TAG, "Referia : domaine du bouton Accéder à Anime-Sama détecté")
            } ?: Log.w(TAG, "Referia : bouton unique non trouvé ; repli GitHub")
        } else Log.w(TAG, "Referia indisponible : HTTP ${registry?.first ?: "réseau"}")

        val github = request(KEEP_LINK_URL)
        if (github != null && github.first in 200..299) {
            val lines = github.second.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
            if (lines.size == 1) AnimeSamaParser.origin(lines[0])?.let(candidates::add)
            if (lines.size != 1) Log.w(TAG, "KeepLink : un seul domaine HTTPS attendu")
        } else Log.w(TAG, "KeepLink indisponible : HTTP ${github?.first ?: "réseau"}")
        candidates.add(DEFAULT_ORIGIN)
        candidates.add(LEGACY_ORIGIN)
        if (failed != null && candidates.remove(failed)) candidates.add(failed)
        for (domain in candidates) {
            val response = request("$domain/")
            if (response == null) {
                Log.w(TAG, "Validation $domain : erreur réseau")
                continue
            }
            Log.i(TAG, "Validation $domain : HTTP ${response.first}")
            if (response.first !in 200..299) continue
            val html = response.second
            if (!html.contains("catalogue", ignoreCase = true) ||
                !html.contains("anime", ignoreCase = true)) continue
            validatedAt = android.os.SystemClock.elapsedRealtime()
            cached = domain
            return@withLock domain
        }
        throw IllegalStateException("Anime-Sama : aucun domaine de catalogue valide")
    }

    private suspend fun request(url: String): Pair<Int, String>? = try {
        val response = app.get(url, headers = HEADERS, cacheTime = 0, timeout = 9L)
        response.code to response.text
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Connexion impossible (${error.javaClass.simpleName})")
        null
    }

    companion object {
        const val TAG = "AnimeSamaResolver"
        const val REFERIA_URL = "https://referia.lol/animesama"
        const val KEEP_LINK_URL = "https://raw.githubusercontent.com/yorik100/Cloudstream/refs/heads/main/KeepLinkAnimeSama.txt"
        const val DEFAULT_ORIGIN = "https://animes-sama.fr"
        const val LEGACY_ORIGIN = "https://anime-sama.tv"
        val HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "fr-FR,fr;q=0.9",
        )
    }
}
