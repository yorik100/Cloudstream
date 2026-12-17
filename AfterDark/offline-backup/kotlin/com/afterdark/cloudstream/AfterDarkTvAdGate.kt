package com.afterdark.cloudstream

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Official TV advertising handshake observed in the supplied APK.
 * The original TV client normally attaches an OAuth Bearer access token:
 * POST /ads/session -> AdSession(id, ads, expiresIn)
 * GET /ads/session/{id} -> AdProgress(ads, done).
 *
 * Only the advertisement service may set `scanned` or `done`. This class NEVER
 * sends synthetic completion events or assumes that viewing a link unlocked media.
 * There is at most one network call per user-initiated loadLinks attempt, plus
 * one-time device enrollment if the official API requests it.
 */
internal object AfterDarkTvAdGate {
    private const val TAG = "AfterDarkTvAdGate"
    private const val MAX_SESSIONS = 8
    private val lock = Mutex()
    private val sessions = LinkedHashMap<String, AdSession>()

    internal data class Ad(val id: String, val scanUrl: String?, val scanned: Boolean)
    internal data class AdSession(val id: String, val ads: List<Ad>, val expiresAt: Long)
    sealed class State {
        data class Pending(val instructions: String) : State()
        data class Complete(val sessionId: String) : State()
        data class Unavailable(val explanation: String) : State()
    }

    fun reset() {
        // Called at each extension load; ad sessions never span plugin loads.
        synchronized(sessions) { sessions.clear() }
    }

    private fun safeAdUrl(value: String?): String? = runCatching {
        if (value.isNullOrBlank() || value.length > 2000) return@runCatching null
        val uri = URI(value)
        val host = uri.host?.lowercase() ?: return@runCatching null
        if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.port !in setOf(-1, 443) ||
            host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") ||
            host.matches(Regex("""\d{1,3}(?:\.\d{1,3}){3}""")) || host.contains(':')) null
        else value
    }.getOrNull()

    internal fun parseAds(array: JSONArray?): List<Ad> = buildList {
        if (array == null) return@buildList
        for (i in 0 until minOf(array.length(), 8)) {
            val a = array.optJSONObject(i) ?: continue
            val id = a.optString("id").takeIf { it.isNotBlank() && it.length <= 120 } ?: continue
            add(Ad(id, safeAdUrl(a.optString("scanUrl")), a.optBoolean("scanned", false)))
        }
    }

    internal fun instructions(ads: List<Ad>, remainingSeconds: Long): String {
        val waiting = ads.filterNot { it.scanned }
        val urls = waiting.mapNotNull { it.scanUrl }.distinct().take(4)
        return buildString {
            append("GoStrm TV : publicités à valider sur téléphone. ")
            append("L'application officielle affiche ces adresses sous forme de QR codes. ")
            append("Ouvre chaque lien sur ton téléphone, regarde la publicité, puis clique sur Réessayer dans CloudStream. ")
            append("L'extension ne peut pas afficher les QR codes dans ce message.")
            if (urls.isNotEmpty()) {
                append("\nLiens publicitaires :\n")
                urls.forEachIndexed { index, url -> append("${index + 1}. $url\n") }
            } else {
                append("\nAucun lien publicitaire lisible n'a été fourni par l'API.")
            }
            append("\n${waiting.size} publicité(s) non validée(s). Session : ")
            append(remainingSeconds.coerceAtLeast(0))
            append(" s restantes.")
        }
    }

    suspend fun checkpoint(request: PlaybackRequest): State = lock.withLock {
        val key = request.sessionKey
        val now = SystemClock.elapsedRealtime()
        val active = synchronized(sessions) { sessions[key]?.takeIf { it.expiresAt > now } }
        if (active == null) {
            synchronized(sessions) { sessions.remove(key) }
            val response = AfterDarkTvGuest.adsRequest("POST", "/ads/session")
            if (response.status !in 200..201) {
                Log.w(TAG, "Guest advertising session HTTP ${response.status ?: "network-error"}")
                return@withLock State.Unavailable(
                    "Service des publicités TV : ${response.diagnostic.ifBlank { "HTTP ${response.status ?: "indisponible"}" }}"
                )
            }
            val node = runCatching { JSONObject(response.body) }.getOrNull()
                ?: return@withLock State.Unavailable("GoStrm TV : session publicitaire JSON invalide")
            val id = node.optString("id").takeIf { it.matches(Regex("""[A-Za-z0-9_-]{1,160}""")) }
                ?: return@withLock State.Unavailable("GoStrm TV : identifiant de session publicitaire manquant")
            val seconds = node.optInt("expiresIn", 300).coerceIn(15, 900)
            val advertised = node.optJSONArray("ads")
                ?: return@withLock State.Unavailable("GoStrm TV : liste publicitaire manquante")
            val ads = parseAds(advertised)
            val created = AdSession(id, ads, now + seconds * 1000L)
            synchronized(sessions) {
                if (sessions.size >= MAX_SESSIONS) sessions.remove(sessions.keys.first())
                sessions[key] = created
            }
            Log.i(TAG, "Ad session created: ${ads.size} ad(s), ttl=${seconds}s, scan URLs=${ads.count { it.scanUrl != null }}")
            // GoStrm TV proceeds directly when its ad list is empty.
            if (advertised.length() == 0) return@withLock State.Complete(id)
            return@withLock State.Pending(instructions(ads, seconds.toLong()))
        }
        val response = AfterDarkTvGuest.adsRequest("GET", "/ads/session/${active.id}")
        if (response.status == 404 || response.status == 410) {
            synchronized(sessions) { sessions.remove(key) }
            return@withLock State.Unavailable("Session publicitaire expirée. Réessaie pour créer une nouvelle session.")
        }
        if (response.status != 200) {
            Log.w(TAG, "Ad status HTTP ${response.status ?: "network-error"}")
            return@withLock State.Unavailable(
                "Vérification des publicités impossible : ${response.diagnostic.ifBlank { "HTTP ${response.status ?: "indisponible"}" }}"
            )
        }
        val node = runCatching { JSONObject(response.body) }.getOrNull()
            ?: return@withLock State.Unavailable("GoStrm TV : état publicitaire JSON invalide")
        if (node.optBoolean("done", false)) {
            Log.i(TAG, "TV advertising verified by server for requested title")
            return@withLock State.Complete(active.id)
        }
        val progress = parseAds(node.optJSONArray("ads"))
        val ads = if (progress.isNotEmpty()) progress else active.ads
        val updated = active.copy(ads = ads)
        synchronized(sessions) { sessions[key] = updated }
        return@withLock State.Pending(instructions(ads, (updated.expiresAt - now) / 1000L))
    }
}
