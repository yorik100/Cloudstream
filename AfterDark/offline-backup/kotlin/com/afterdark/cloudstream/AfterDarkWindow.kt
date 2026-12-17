package com.afterdark.cloudstream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import org.json.JSONArray
import android.graphics.Bitmap
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.lagradost.cloudstream3.ErrorLoadingException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import kotlin.coroutines.resume

/** One visible visit. All UI state belongs to the main looper. */
internal class AfterDarkWindow(
    private val activity: Activity,
    private val request: PlaybackRequest?,
    private val abort: (String) -> Unit,
) {
    private var nativeMode = true
    private var tlsDiagnostic = false
    private val tlsUrl = "https://tls.peet.ws/api/all"
    private var diagnosticOnly = true
    @Volatile private var mainDenied = false
    private val requestTimes = ArrayDeque<Long>()
    private var peakRequestsPerSecond = 0
    @Synchronized private fun countRequest() {
        val now = SystemClock.elapsedRealtime()
        while (requestTimes.isNotEmpty() && now - requestTimes.first() >= 1000) requestTimes.removeFirst()
        requestTimes.addLast(now)
        peakRequestsPerSecond = maxOf(peakRequestsPerSecond, requestTimes.size)
    }
    private fun safeHeaders(headers: Map<String, String>?, response: Boolean): JSONObject {
        val allowed = if (response) setOf("server", "content-type", "retry-after", "cf-mitigated", "alt-svc", "cf-ray")
            else setOf("user-agent", "accept", "accept-language", "sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform", "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-fetch-user")
        return JSONObject().apply {
            headers.orEmpty().forEach { (key, value) ->
                val name = key.lowercase(java.util.Locale.ROOT)
                if (name in allowed) put(name, value.take(512))
            }
        }
    }
    private val debugEvents = ArrayDeque<JSONObject>()
    private var droppedDebugEvents = 0
    @Synchronized private fun record(type: String, data: JSONObject = JSONObject()) {
        if (debugEvents.size >= 500) { debugEvents.removeFirst(); droppedDebugEvents++ }
        debugEvents.addLast(JSONObject().put("time", System.currentTimeMillis()).put("type", type).put("data", data))
    }
    @Synchronized private fun report(): String = JSONObject().put("format", "afterdark-webview-debug").put("events", JSONArray(debugEvents.toList())).put("droppedEvents", droppedDebugEvents).put("peakObservedRequestsPerSecond", peakRequestsPerSecond).put("httpHeadersComplete", false).toString(2)
    private fun copyReport() {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AfterDark diagnostic", report()))
        Toast.makeText(activity, "Diagnostic copié", Toast.LENGTH_SHORT).show()
    }
    private fun host(url: String?): String = runCatching { URI(url ?: "").host ?: "unknown" }.getOrDefault("unknown")
    private val handler = Handler(Looper.getMainLooper())
    private var main: Panel? = null
    private var child: Panel? = null
    private var closed = false
    private var lastDebugState = ""
    private var attempted = false
    private var popupBlocked = false
    private var automatedPopupArmed = false
    private var automatedPopupDeadline = 0L
    private var httpError = 0
    private var navigation = 0
    private var finished = false
    private val observations = ArrayBlockingQueue<ParsedSource>(32)
    @Volatile private var capture = false

    private val startUrl = request?.watchUrl(AfterDarkWebPolicy.ORIGIN) ?: "${AfterDarkWebPolicy.ORIGIN}/"
    private val tip = if (request == null) "Valide le site si une vérification s’affiche."
        else "Effectue les étapes demandées. La lecture se lance dès que le bouton est disponible."

    private inner class Panel(val secondary: Boolean) {
        val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
        val view = WebView(activity)
        private val info = TextView(activity)

        @SuppressLint("SetJavaScriptEnabled")
        fun show() {
            val pad = (12 * activity.resources.displayMetrics.density).toInt()
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(22, 24, 30))
            }
            val bar = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(pad, pad / 2, pad, pad / 2)
            }
            info.setTextColor(Color.WHITE)
            info.textSize = 14f
            bar.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            bar.addView(Button(activity).apply {
                text = if (secondary) "Retour" else "Fermer"
                setAllCaps(false)
                setOnClickListener { cancelPanel() }
            })
            bar.addView(Button(activity).apply {
                text = "Debug"
                setAllCaps(false)
                setOnClickListener { copyReport() }
            })
            root.addView(bar, LinearLayout.LayoutParams(-1, -2))
            root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
            dialog.setContentView(root)
            dialog.setCanceledOnTouchOutside(false)
            dialog.setOnCancelListener { cancelPanel() }

            // The same settings apply before loadUrl and before WebViewTransport.
            view.settings.apply {
                if (!nativeMode) userAgentString = AfterDarkWebPolicy.USER_AGENT
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(true)
                mediaPlaybackRequiresUserGesture = secondary || request == null
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
            }
            record("webview.settings", JSONObject().put("secondary", secondary)
                .put("configuredUserAgent", view.settings.userAgentString)
                .put("androidSdk", android.os.Build.VERSION.SDK_INT)
                .put("engine", runCatching { WebViewCompat.getCurrentWebViewPackage(activity)?.versionName }.getOrNull() ?: "unknown"))
            record("diagnostic.mode", JSONObject().put("native", nativeMode).put("passive", diagnosticOnly))
            val muted = runCatching {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) return@runCatching false
                WebViewCompat.setAudioMuted(view, true)
                WebViewCompat.isAudioMuted(view)
            }.getOrDefault(false)
            if (secondary && !muted) throw IllegalStateException("Audio WebView indisponible")
            if (!diagnosticOnly && !secondary && request != null) {
                // Older providers install the observer on the first DOM poll.
                runCatching {
                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                        WebViewCompat.addDocumentStartJavaScript(
                            view, AfterDarkWebScript.build(request, autoPlay = false, installOnly = true),
                            setOf(AfterDarkWebPolicy.ORIGIN),
                        )
                    }
                }
            }
            view.webViewClient = Client(this)
            view.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message,
                ): Boolean {
                    if (diagnosticOnly || closed || secondary || child != null || request == null ||
                        !AfterDarkWebPolicy.target(view.url, request)) return false
                    val automated = !isUserGesture && consumeAutomatedPopup(view)
                    if (!isUserGesture && !automated) return false
                    disarmAutomatedPopup()
                    val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                    return try {
                        val popup = Panel(true)
                        child = popup
                        popup.show()
                        popupBlocked = false
                        transport.webView = popup.view
                        resultMsg.sendToTarget()
                        handler.postDelayed({ if (child === popup) closeChild() }, 3_000L)
                        true
                    } catch (_: Exception) {
                        closeChild()
                        popupBlocked = true
                        status("Fenêtre bloquée. Vérifie la prise en charge du mode muet par Android WebView.")
                        false
                    }
                }

                override fun onCloseWindow(window: WebView) {
                    if (window === child?.view) closeChild()
                }
            }
            status(if (secondary) "Fenêtre externe · son coupé · fermeture dans 3 s" else tip)
            dialog.show()
            dialog.window?.setLayout(-1, -1)
            view.requestFocus()
        }

        private fun cancelPanel() {
            if (secondary) {
                if (child === this) closeChild()
            } else cancel("Fenêtre GoStrm fermée.")
        }

        fun status(message: String) {
            val caption = if (tlsDiagnostic) "Diagnostic TLS · tls.peet.ws\n$message" else if (secondary) message else "GoStrm · gostrm.mom\n$message"
            if (info.text.toString() != caption) info.text = caption
        }

        fun destroy() {
            dialog.setOnCancelListener(null)
            runCatching { dialog.dismiss() }
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.stopLoading() }
            runCatching { view.destroy() }
        }
    }

    private inner class Client(private val panel: Panel) : WebViewClient() {
        private fun allowed(url: String?): Boolean = if (tlsDiagnostic) {
            url == tlsUrl
        } else if (panel.secondary) {
            url == "about:blank" || AfterDarkWebPolicy.publicPage(url)
        } else AfterDarkWebPolicy.firstParty(url)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            if (request.isForMainFrame) !allowed(request.url.toString())
            else if (tlsDiagnostic) !allowed(request.url.toString()) else request.url.scheme !in setOf("https", "about", "blob")

        @Deprecated("Compatibility with Android 5 and 6")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !allowed(url)

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            record("page.started", JSONObject().put("host", host(url)).put("secondary", panel.secondary))
            if (closed || (panel !== main && panel !== child)) return
            if (!allowed(url)) {
                view.stopLoading()
                if (panel.secondary) closeChild() else cancel("GoStrm a redirigé vers un autre site.")
                return
            }
            if (panel.secondary) {
                val host = runCatching { URI(url).host }.getOrNull() ?: return
                panel.status("Site externe · $host\nSon coupé · fermeture dans 3 s")
            } else {
                navigation++
                finished = false
                if (!mainDenied) httpError = 0
                capture = false
                observations.clear()
                panel.status(tip)
            }
        }

        override fun onPageFinished(view: WebView, url: String) {
            record("page.finished", JSONObject().put("host", host(url)))
            if (!closed && panel === main && allowed(url) && url == view.url) {
                finished = true
                if (tlsDiagnostic && url == tlsUrl) {
                    view.evaluateJavascript("""(()=>{try{const j=JSON.parse(document.body.innerText);const t=j.tls||{};const h=j.http2||{};return JSON.stringify({userAgent:j.user_agent,httpVersion:j.http_version,ja3:t.ja3_hash,ja4:t.ja4,tlsVersion:t.tls_version_negotiated,ciphers:t.ciphers,extensions:(t.extensions||[]).map(e=>e.name),http2Fingerprint:h.akamai_fingerprint_hash})}catch(e){return JSON.stringify({error:"Diagnostic JSON indisponible"})}})()""") { raw ->
                        if (!closed && view.url == tlsUrl) {
                            runCatching { record("tls.diagnostic", JSONObject(org.json.JSONTokener(raw).nextValue() as String)) }
                            panel.status("Test TLS terminé · Debug pour copier")
                        }
                    }
                }
                view.evaluateJavascript("""JSON.stringify({userAgent:navigator.userAgent,platform:navigator.platform,language:navigator.language,secureContext:isSecureContext,readyState:document.readyState,cookieEnabled:navigator.cookieEnabled,navigation:(()=>{const n=performance.getEntriesByType("navigation")[0];return n?{protocol:n.nextHopProtocol,status:n.responseStatus||null,redirectCount:n.redirectCount,responseStart:n.responseStart}:null})(),clientHints:navigator.userAgentData?{brands:navigator.userAgentData.brands,mobile:navigator.userAgentData.mobile,platform:navigator.userAgentData.platform}:null})""") { raw ->
                    runCatching { record("browser", JSONObject(org.json.JSONTokener(raw).nextValue() as String)) }
                }
            }
        }

        override fun onReceivedHttpError(
            view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse,
        ) {
            record("http.error", JSONObject().put("host", host(request.url.toString())).put("status", errorResponse.statusCode).put("mainFrame", request.isForMainFrame).put("responseHeaders", safeHeaders(errorResponse.responseHeaders, true)))
            if (closed || panel !== main || !request.isForMainFrame) return
            httpError = errorResponse.statusCode
            mainDenied = true
            if (httpError in setOf(403, 429, 503)) {
                panel.status("HTTP $httpError. Termine la vérification si le site la propose.")
            } else cancel("GoStrm a répondu HTTP $httpError.")
        }

        @Deprecated("Also called for main-frame errors on newer Android versions")
        override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
            record("network.error", JSONObject().put("code", errorCode).put("host", host(failingUrl)))
            if (closed) return
            if (panel === main) cancel("Impossible de charger GoStrm dans WebView (erreur $errorCode).")
            if (panel === child) closeChild()
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            record("ssl.error", JSONObject().put("code", error.primaryError))
            handler.cancel()
            if (panel === main && view.url == error.url) cancel("Certificat HTTPS de GoStrm refusé.")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (panel === main) cancel("Le processus Android WebView a été interrompu.")
            if (panel === child) closeChild()
            return true
        }

        // Runs off the UI thread. Do not consume a response or forward cookies.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            countRequest()
            record("request.observed", JSONObject().put("host", host(request.url.toString())).put("method", request.method).put("mainFrame", request.isForMainFrame).put("observedHeaders", safeHeaders(request.requestHeaders, false)).put("cookieHeaderPresent", request.requestHeaders.orEmpty().keys.any { it.equals("Cookie", true) }))
            if (tlsDiagnostic) return null
            val target = this@AfterDarkWindow.request ?: return null
            if (panel.secondary || !capture || request.isForMainFrame || request.method != "GET") return null
            val url = request.url.toString()
            if (url.length <= 8192) {
                val context = request.requestHeaders.orEmpty().filterKeys {
                    it.equals("Referer", true) || it.equals("Origin", true)
                }
                AfterDarkWebPolicy.observed(url, target, context)?.let { observations.offer(it) }
            }
            return null
        }
    }

    fun open() {
        val choices = arrayOf("WebView native (diagnostic)", "WebView UA configuré (diagnostic)", "TLS · WebView native", "TLS · WebView UA configuré", "TLS · Probe natif")
        AlertDialog.Builder(activity).setTitle("AfterDark v172 · Diagnostic")
            .setItems(choices) { _, which ->
                if (closed) return@setItems
                if (which == 4) {
                    Thread {
                        val result = AfterDarkNativeProbe.run()
                        handler.post {
                            if (!closed && !activity.isFinishing) {
                                record("native.probe", result)
                                AlertDialog.Builder(activity).setTitle("Probe natif")
                                    .setMessage(result.toString(2))
                                    .setPositiveButton("Copier JSON") { _, _ -> copyReport(); cancel("Probe terminé, validation non effectuée.") }
                                    .setNegativeButton("Fermer") { _, _ -> cancel("Probe terminé.") }
                                    .setOnCancelListener { cancel("Probe terminé.") }.show()
                            }
                        }
                    }.start()
                } else {
                    tlsDiagnostic = which == 2 || which == 3
                    nativeMode = which == 0 || which == 2
                    openPanel()
                }
            }.setOnCancelListener { cancel("Diagnostic annulé.") }.show()
    }

    private fun openPanel() {
        val panel = Panel(false)
        main = panel
        panel.show()
        panel.view.loadUrl(if (tlsDiagnostic) tlsUrl else startUrl)
    }

    fun cancel(message: String) {
        if (!closed) {
            abort(message)
            close()
        }
    }

    fun status(message: String) { main?.status(message) }

    fun timeoutMessage(): String = when {
        popupBlocked -> "La fenêtre externe n’a pas pu être ouverte en mode muet."
        httpError != 0 -> "GoStrm refuse toujours la page (HTTP $httpError)."
        request == null -> "Impossible de confirmer l’accueil GoStrm dans le délai imparti."
        else -> "Aucun flux GoStrm vérifié. Réessaie après avoir terminé les étapes du site."
    }

    private fun armAutomatedPopup(view: WebView) {
        automatedPopupArmed = true
        automatedPopupDeadline = SystemClock.uptimeMillis() + 1_500L
        view.settings.javaScriptCanOpenWindowsAutomatically = true
        handler.postDelayed({
            if (automatedPopupArmed && SystemClock.uptimeMillis() >= automatedPopupDeadline) {
                disarmAutomatedPopup()
            }
        }, 1_550L)
    }

    private fun consumeAutomatedPopup(view: WebView): Boolean {
        val allowed = automatedPopupArmed && view === main?.view &&
            SystemClock.uptimeMillis() <= automatedPopupDeadline
        if (allowed || SystemClock.uptimeMillis() > automatedPopupDeadline) disarmAutomatedPopup()
        return allowed
    }

    private fun disarmAutomatedPopup() {
        automatedPopupArmed = false
        automatedPopupDeadline = 0L
        runCatching { main?.view?.settings?.javaScriptCanOpenWindowsAutomatically = false }
    }

    private suspend fun clickNextAd(view: WebView): JSONObject? {
        val target = request ?: return null
        if (closed || child != null || !finished || !AfterDarkWebPolicy.target(view.url, target) || !view.hasWindowFocus()) {
            return null
        }
        armAutomatedPopup(view)
        val raw = suspendCancellableCoroutine<String?> { cont ->
            view.evaluateJavascript(AfterDarkWebScript.build(target, autoPlay = false, clickAd = true)) { result ->
                if (cont.isActive) cont.resume(result)
            }
        } ?: run {
            disarmAutomatedPopup()
            return null
        }
        val result = runCatching { JSONObject(raw) }.getOrNull()
        if (result?.optString("state") != "ad-clicked") disarmAutomatedPopup()
        return result
    }

    private fun closeChild() {
        val popup = child ?: return
        child = null
        popup.destroy()
        main?.view?.requestFocus()
    }

    fun close() {
        if (closed) return
        record("session.closed")
        closed = true
        capture = false
        disarmAutomatedPopup()
        handler.removeCallbacksAndMessages(null)
        closeChild()
        val panel = main
        main = null
        panel?.destroy()
        observations.clear()
        if (!activity.isFinishing && !activity.isDestroyed) runCatching {
            AlertDialog.Builder(activity).setTitle("Diagnostic AfterDark").setMessage("Copier le journal de cette session ?").setPositiveButton("Copier JSON") { _, _ -> copyReport() }.setNegativeButton("Fermer", null).show()
        }
    }

    fun stillOnTarget(): Boolean {
        val view = main?.view ?: return false
        return httpError == 0 && if (request != null) AfterDarkWebPolicy.target(view.url, request)
            else AfterDarkWebPolicy.firstParty(view.url)
    }

    suspend fun poll(): JSONObject? {
        val view = main?.view ?: return null
        if (diagnosticOnly || mainDenied) return null
        if (!AfterDarkWebPolicy.firstParty(view.url) || child != null) return null
        val version = navigation
        val allowPlay = request != null && !attempted && finished && stillOnTarget() && view.hasWindowFocus()
        val script = AfterDarkWebScript.build(request, autoPlay = allowPlay)
        val raw = suspendCancellableCoroutine<String?> { cont ->
            view.evaluateJavascript(script) { result -> if (cont.isActive) cont.resume(result) }
        } ?: return null
        if (closed || version != navigation || child != null || raw.length > 1_200_000) return null
        val page = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val state = page.optString("state")
        if (state != lastDebugState) { record("page.state", JSONObject().put("state", state)); lastDebugState = state }
        if (state == "agent") throw ErrorLoadingException("WebView n’a pas appliqué le User-Agent de Chrome 159.")
        if (state == "ad") {
            capture = false
            observations.clear()
            if (popupBlocked) {
                status("La publicité n’a pas pu être ouverte dans une WebView muette.")
                return null
            }
            val clicked = clickNextAd(view)
            if (clicked?.optString("state") == "ad-clicked") {
                val name = clicked.optString("ad").take(48).ifBlank { "la publicité" }
                status("Ouverture automatique de $name…")
            } else {
                status("Publicité détectée, mais le bouton n’est pas encore cliquable.")
            }
            return null
        }
        if (state == "pending" || state == "challenge") {
            capture = false
            observations.clear()
            if (!popupBlocked) status(if (state == "pending") "GoStrm attend encore une publicité. AfterDark réessaiera automatiquement dès qu’un bouton Pub sera cliquable."
                else "Termine la vérification affichée par le site.")
            return null
        }
        if (!stillOnTarget()) {
            capture = false
            observations.clear()
            if (state == "other" && finished) status("Reviens au titre et à l’épisode sélectionnés.")
            return null
        }
        if (state == "manual") {
            status("Si le bouton reste affiché, sélectionne « Lancer la lecture » sur le site.")
            return null
        }
        if (state == "starting") {
            attempted = true
            capture = true
            status("Recherche des sources de lecture…")
        }
        if (state == "player") capture = true
        return page
    }

    fun drainObserved(): List<ParsedSource> = ArrayList<ParsedSource>().also { observations.drainTo(it) }
}
