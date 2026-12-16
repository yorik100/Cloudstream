package com.afterdark.cloudstream

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.URI

/** The unmodified Android/CS3D SubtitleFile contract only accepts a remote URL.
 * Validate the same direct HTTP route the player can use. Do not expose local
 * paths, start a local server, or route media through Tor. */
internal object AfterDarkSubtitles {
    private const val TAG = "AfterDarkSubtitles"
    private const val MAX_BYTES = 512 * 1024
    private const val TIMEOUT_MS = 6_000L
    private data class Candidate(val url: String, val headers: Map<String, String>, val info: AfterDarkSubtitlePolicy.Inspection)

    suspend fun playable(track: ParsedSubtitle, origin: String): ParsedSubtitle? {
        // Preserve existing external/embedded tracks; the observed problem is
        // specific to the first-party GoStrm signed subtitle endpoint.
        if (!AfterDarkSubtitlePolicy.isFirstPartySubtitle(track.url, origin)) return track
        val source = AfterDarkSubtitlePolicy.stremioSource(track.url, origin)
        val preferDirectProvider = AfterDarkEmbeddedTor.prefersTor(track.url)
        val candidates = buildList {
            // Preserve a working first-party direct route where one exists.
            // If the origin already needs Tor, check the public subtitle provider first.
            if (!preferDirectProvider) add(track.url to track.headers)
            if (source != null) {
                add(source to emptyMap<String, String>())
                AfterDarkSubtitlePolicy.withoutServerConversion(source)?.let { add(it to emptyMap<String, String>()) }
            }
            if (preferDirectProvider) add(track.url to track.headers)
        }.distinct()
        var best: Candidate? = null
        for ((url, headers) in candidates) {
            val info = probe(url, headers, track.language) ?: continue
            val candidate = Candidate(url, headers, info)
            // The alternate representation must refer to the same file. If
            // a previously verified representation exists, a radically
            // different number of cues is not evidence of an encoding fix.
            val previous = best
            if (previous != null && previous.info.cues != info.cues) {
                Log.w(TAG, "Piste ${track.language}: variante avec un nombre de repères différent; ignorée")
                continue
            }
            if (previous == null || info.corruption < previous.info.corruption) best = candidate
            if (info.corruption == 0) break
        }
        val selected = best ?: run {
            Log.w(TAG, "Piste ${track.language}: aucun fichier direct vérifié; URL non publiée")
            return null
        }
        if (selected.info.corruption > 0) {
            Log.w(TAG, "Piste ${track.language}: texte potentiellement mal encodé; aucune représentation directe plus propre trouvée")
        }
        Log.i(TAG, "Piste ${track.language}: hôte=${host(selected.url)} format=${selected.info.format} cues=${selected.info.cues} anomalies=${selected.info.corruption}")
        return track.copy(url = AfterDarkSubtitlePolicy.withFormat(selected.url, selected.info.format), headers = selected.headers)
    }

    private fun host(url: String) = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    private suspend fun probe(url: String, headers: Map<String, String>, language: String): AfterDarkSubtitlePolicy.Inspection? =
        try {
            withTimeoutOrNull(TIMEOUT_MS) {
                val response = app.get(url = url, headers = headers, cacheTime = 0, timeout = 5L)
                val raw = response.okhttpResponse
                try {
                    if (response.code != 200) {
                        Log.w(TAG, "Piste $language: HTTP ${response.code} hôte=${host(url)}")
                        return@withTimeoutOrNull null
                    }
                    val body = raw.body ?: return@withTimeoutOrNull null
                    if (body.contentLength() > MAX_BYTES) return@withTimeoutOrNull null
                    val bytes = runInterruptible(Dispatchers.IO) {
                        body.byteStream().use { input ->
                            val out = ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (out.size() + n > MAX_BYTES) return@runInterruptible null
                                out.write(buffer, 0, n)
                            }
                            out.toByteArray()
                        }
                    } ?: return@withTimeoutOrNull null
                    AfterDarkSubtitlePolicy.inspect(bytes).also {
                        if (it == null) Log.w(TAG, "Piste $language: réponse inutilisable hôte=${host(url)} octets=${bytes.size}")
                    }
                } finally {
                    raw.close()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Piste $language: hôte=${host(url)} erreur=${error.javaClass.simpleName}")
            null
        }
}
