package com.flemmix.cloudstream

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.getContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import kotlin.coroutines.resume

/** One WebView, one document, one initial gesture. Only native extractors publish media. */
internal object FlemmixFicheWebView {
    data class Progress(
        val stage: String,
        val confirmed: Boolean = false,
        val detected: Int = 0,
        val attempted: Int = 0,
        val resolved: Int = 0,
        val rejected: Int = 0,
    )

    private data class Group(val language: String, val tokens: List<String>)
    private class Stop(val reason: String) : Exception(reason)

    private fun sameFiche(original: URI, candidate: String): Boolean = runCatching {
        val url = URI(candidate)
        url.scheme.equals("https", true) && url.userInfo == null &&
            original.host.equals(url.host, true) &&
            original.rawPath.trimEnd('/') == url.rawPath.trimEnd('/') &&
            original.port == url.port
    }.getOrDefault(false)

    /** Run every WebView call and all state transitions on the UI thread.
     * Cancellation also reaches a pending evaluation and releases the view. */
    suspend fun collect(
        pageUrl: String,
        episode: Int?,
        onProgress: (Progress) -> Unit,
        onActivated: suspend () -> Boolean,
        onGroups: (Map<String, String>) -> Unit,
        onEmbed: (String, String, String) -> Unit,
    ): Progress = withContext(Dispatchers.Main.immediate) {
        val session = Session(pageUrl, episode, onProgress)
        try {
            val result = withTimeoutOrNull(36_000L) {
                session.open()
                session.activate()
                // The caller can now parse the fiche and start direct native jobs.
                session.report("Analyse de la fiche après confirmation")
                val waitForButtons = onActivated()
                session.discover(waitForButtons, onGroups, onEmbed)
            }
            result ?: session.report("Délai dépassé pendant ${session.progress.stage}")
        } catch (cancelled: CancellationException) {
            session.report("Annulé pendant ${session.progress.stage}")
            throw cancelled
        } catch (stop: Stop) {
            session.report(stop.reason)
        } catch (error: LinkageError) {
            session.report("API WebView indisponible (${error.javaClass.simpleName}) pendant ${session.progress.stage}")
        } catch (error: Exception) {
            session.report("Erreur ${error.javaClass.simpleName} pendant ${session.progress.stage}")
        } finally {
            session.close()
        }
    }

    private class Session(
        private val pageUrl: String,
        private val episode: Int?,
        private val onProgress: (Progress) -> Unit,
    ) {
        private lateinit var view: FlemmixFicheView
        private var panel: ViewGroup? = null
        private var lastPosition = 0L
        var progress = Progress("Préparation de la WebView")
            private set

        fun report(stage: String): Progress {
            progress = progress.copy(stage = stage)
            onProgress(progress)
            return progress
        }

        @SuppressLint("SetJavaScriptEnabled")
        fun open() {
            report("Création de la WebView")
            val original = runCatching { URI(pageUrl) }.getOrNull()
            if (original == null || original.scheme != "https" || original.host.isNullOrBlank() ||
                original.userInfo != null || original.rawPath.isNullOrEmpty()
            ) throw Stop("Adresse de fiche invalide")
            if (episode != null && episode !in 1..500) throw Stop("Épisode invalide")

            val activity = FlemmixRuntimeV16.currentActivity()?.takeUnless { it.isFinishing || it.isDestroyed }
            val context = activity ?: (getContext() as? Context) ?: throw Stop("Contexte WebView indisponible")
            view = FlemmixFicheView(context)
            val visible = activity != null && FlemmixWebViewSettings.isVisible()
            view.alpha = if (visible) 1.00f else 0.00f
            view.setBackgroundColor(Color.WHITE)
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && !sameFiche(original, request.url.toString())

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    !sameFiche(original, url)
            }

            // A hosted browser can have a working viewport without a local
            // hierarchy. Only the DOM decides whether we can send the gesture.
            var attachment = "sans panneau"
            if (activity != null) {
                report("Installation de la WebView")
                attachment = try {
                    if (visible) {
                        panel = FlemmixWebViewPanel.attach(activity, view, "Flemmix · fiche et lecteurs")
                    } else {
                        FlemmixWebViewPanel.attachBehind(activity, view)
                    }
                    if (view.parent == null) "sans panneau" else if (visible) "visible" else "masquée"
                } catch (error: LinkageError) {
                    "panneau indisponible (${error.javaClass.simpleName})"
                } catch (error: Exception) {
                    "panneau indisponible (${error.javaClass.simpleName})"
                }
            }
            report("Chargement de la fiche · WebView $attachment")
            view.loadUrl(pageUrl)
        }

        fun close() {
            if (!::view.isInitialized) return
            runCatching { FlemmixWebViewPanel.remove(view, panel) }
            runCatching { view.stopLoading() }
            runCatching { view.onPause() }
            runCatching { view.destroy() }
        }

        private suspend fun evaluate(script: String): JSONObject? {
            val raw = withTimeoutOrNull(3_000L) {
                suspendCancellableCoroutine<String?> { continuation ->
                    view.evaluateJavascript(script) { result ->
                        if (continuation.isActive) continuation.resume(result)
                    }
                }
            } ?: return null
            return runCatching {
                // Both a JSON string (Android) and a raw object (some hosts)
                // are accepted. Null or a malformed reply never opens the gate.
                when (val parsed = JSONTokener(raw).nextValue()) {
                    is JSONObject -> parsed
                    is String -> JSONObject(parsed)
                    else -> null
                }
            }.getOrNull()
        }

        private suspend fun tapState(check: Boolean): JSONObject? = evaluate(
            "JSON.stringify((${FlemmixFicheScripts.TAP})(${JSONObject.quote(pageUrl)},$check))"
        )

        private fun send(action: Int, start: Long, x: Float, y: Float): Boolean {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            return try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                view.sendNeutralInput(event)
            } finally {
                event.recycle()
            }
        }

        private suspend fun awaitHitArea(): JSONObject {
            val deadline = SystemClock.elapsedRealtime() + 9_000L
            while (true) {
                val response = tapState(false)
                if (response != null && response.optString("state") == "ready") {
                    return response
                }
                val stage = when (response?.optString("state")) {
                    "navigation" -> "Attente de la bonne fiche"
                    "loading" -> "Attente du document"
                    "layout" -> "Stabilisation de la zone de clic"
                    "covered" -> "Zone de clic recouverte"
                    else -> "Attente de la réponse JavaScript"
                }
                if (progress.stage != stage) report(stage)
                if (SystemClock.elapsedRealtime() >= deadline) throw Stop("Clic non envoyé · $stage")
                delay(110L)
            }
        }

        /** Only state is polled. A single DOWN/UP pair is sent after the page
         * has stabilized. Successful dispatch alone never unlocks discovery. */
        suspend fun activate() {
            val point = awaitHitArea()
            val x = point.optDouble("x", 0.0).toFloat()
            val y = point.optDouble("y", 0.0).toFloat()
            if (!x.isFinite() || !y.isFinite() || x <= 0f || y <= 0f) throw Stop("Zone de clic invalide")

            report("Envoi du clic initial")
            val start = SystemClock.uptimeMillis()
            if (!send(MotionEvent.ACTION_DOWN, start, x, y)) throw Stop("Appui initial refusé par la WebView")
            try {
                delay(85L)
            } catch (cancelled: CancellationException) {
                runCatching { send(MotionEvent.ACTION_CANCEL, start, x, y) }
                throw cancelled
            }
            if (!send(MotionEvent.ACTION_UP, start, x, y)) throw Stop("Relâchement refusé par la WebView")

            report("Clic envoyé · attente de la confirmation de la fiche")
            val until = SystemClock.elapsedRealtime() + 2_500L
            var downSeen = false
            do {
                delay(85L)
                when (tapState(true)?.optString("state")) {
                    "confirmed" -> {
                        view.initialGestureConfirmed = true
                        progress = progress.copy(confirmed = true)
                        report("Clic initial confirmé par la fiche")
                        return
                    }
                    "down" -> if (!downSeen) {
                        downSeen = true
                        report("Appui reçu · attente du clic")
                    }
                    "lost" -> throw Stop("Document remplacé pendant le clic initial")
                }
            } while (SystemClock.elapsedRealtime() < until)
            throw Stop(if (downSeen) "Appui reçu sans clic confirmé" else "Clic initial non confirmé par la fiche")
        }

        private suspend fun command(op: String, lang: String = "", token: String = ""): JSONObject {
            check(progress.confirmed)
            val now = SystemClock.elapsedRealtime()
            val position = if (now - lastPosition >= 260L) {
                lastPosition = now
                FlemmixKeepPlayerVisible.script + ";\n"
            } else ""
            val args = "${JSONObject.quote(op)},${episode ?: 0},${JSONObject.quote(lang)},${JSONObject.quote(token)}"
            val response = evaluate(position + "JSON.stringify((${FlemmixFicheScripts.READERS})($args))")
                ?: throw Stop("Aucune réponse JavaScript pendant ${progress.stage}")
            if (response.optString("state") == "lost") throw Stop("Fiche remplacée après le clic initial")
            return response
        }

        private suspend fun groups(waitForButtons: Boolean): List<Group> {
            val deadline = SystemClock.elapsedRealtime() + (if (waitForButtons) 6_000L else 600L)
            while (true) {
                val row = command("scan")
                if (row.optString("state") == "groups") {
                    val array = row.getJSONArray("groups")
                    return (0 until array.length()).mapNotNull { i ->
                        val group = array.getJSONObject(i)
                        val lang = group.optString("lang")
                        if (lang !in listOf("vf", "vs", "movie")) return@mapNotNull null
                        val values = group.getJSONArray("tokens")
                        val tokens = (0 until values.length()).map { values.optString(it) }
                            .filter { it.startsWith("fx1_") && it.length in 5..8192 }.distinct()
                        if (tokens.isEmpty()) null else Group(lang, tokens)
                    }
                }
                if (SystemClock.elapsedRealtime() >= deadline) {
                    if (row.optString("state") == "scripts") throw Stop("Fonction de lecture de la fiche indisponible")
                    return emptyList()
                }
                delay(170L)
            }
        }

        private suspend fun select(language: String): Boolean {
            val until = SystemClock.elapsedRealtime() + 1_800L
            var state = command("select", language).optString("state")
            while (state == "waiting" && SystemClock.elapsedRealtime() < until) {
                delay(120L)
                state = command("selected", language).optString("state")
            }
            return state == "selected"
        }

        private suspend fun readReader(language: String, token: String): String? {
            val initial = command("start", language, token)
            val action = when (initial.optString("state")) {
                "automatic" -> "activation par la fiche"
                "active" -> "déjà actif"
                "clicked" -> "clic sur le lecteur"
                else -> return null
            }
            progress = progress.copy(attempted = progress.attempted + 1)
            report("Lecteur ${progress.attempted}/${progress.detected} · $action")
            val until = SystemClock.elapsedRealtime() + 2_000L
            var row = initial
            var rejected = false
            while (true) {
                when (row.optString("state")) {
                    "active", "frame" -> {
                        val url = row.optString("url")
                        if (FlemmixHostFamilies.isSupportedEmbed(url)) return url
                        rejected = true
                    }
                    "changed", "missing" -> return null
                }
                if (SystemClock.elapsedRealtime() >= until) break
                delay(130L)
                row = command("poll", language, token)
            }
            if (rejected) {
                progress = progress.copy(rejected = progress.rejected + 1)
                report("Lecteur ${progress.attempted} · hôte non reconnu")
            } else {
                report("Lecteur ${progress.attempted} · iframe absente ou inchangée")
            }
            return null
        }

        suspend fun discover(
            waitForButtons: Boolean,
            onGroups: (Map<String, String>) -> Unit,
            onEmbed: (String, String, String) -> Unit,
        ): Progress {
            check(progress.confirmed)
            report("Recherche des boutons de lecture")
            val groups = groups(waitForButtons)
            if (groups.isEmpty()) return report("Aucun bouton fx1_ dans la fiche")
            val languages = groups.flatMap { group -> group.tokens.map { it to group.language } }.toMap()
            progress = progress.copy(detected = languages.size)
            onGroups(languages)
            val seen = hashSetOf<String>()
            var skipped = 0
            for (group in groups) {
                report("Sélection du groupe ${group.language}")
                if (!select(group.language)) {
                    skipped++
                    continue
                }
                for (token in group.tokens) {
                    if (!seen.add(token)) continue
                    val url = readReader(group.language, token) ?: continue
                    progress = progress.copy(resolved = progress.resolved + 1)
                    onEmbed(token, url, group.language)
                    report("Adresse ${progress.resolved} transmise au traitement natif")
                    delay(140L)
                }
            }
            val unchanged = progress.attempted - progress.resolved - progress.rejected
            return report("Collecte terminée · $skipped groupe(s) non sélectionné(s), " +
                "$unchanged lecteur(s) sans nouvelle adresse")
        }
    }
}
