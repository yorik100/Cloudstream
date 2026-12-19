package com.flemmix.cloudstream

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.getContext
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Read the iframe already selected by the Flemmix page itself. This is passive:
 * no click dispatch, play(), trusted-gesture impersonation, or challenge handling.
 * It cannot discover other fx1_ buttons' destinations from the static HTML.
 */
internal object FlemmixFicheWebView {
    data class Result(val embedUrl: String?, val status: String)

    private val currentIframe = """
        (function() {
          var el = document.getElementById('x_player_wfx') ||
                   document.getElementById('x_player');
          if (!el) return '';
          var raw = el.getAttribute('src');
          if (!raw) return '';
          try { return new URL(raw, document.baseURI).href; }
          catch (e) { return ''; }
        })()
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun observe(pageUrl: String, timeoutMs: Long = 3_200L): Result =
        suspendCancellableCoroutine { continuation ->
            val parsed = runCatching { URI(pageUrl) }.getOrNull()
            if (parsed?.scheme != "https" || parsed.host.isNullOrBlank() || parsed.userInfo != null) {
                continuation.resume(Result(null, "fiche non HTTPS"))
                return@suspendCancellableCoroutine
            }
            val main = Handler(Looper.getMainLooper())
            val done = AtomicBoolean(false)
            var view: WebView? = null
            var check: Runnable? = null
            lateinit var deadline: Runnable

            fun finish(result: Result) {
                if (!done.compareAndSet(false, true)) return
                main.removeCallbacks(deadline)
                check?.let(main::removeCallbacks)
                main.post {
                    runCatching {
                        view?.let { w ->
                            (w.parent as? ViewGroup)?.removeView(w)
                            w.stopLoading()
                            w.destroy()
                        }
                    }
                    view = null
                }
                if (continuation.isActive) continuation.resume(result)
            }
            deadline = Runnable { finish(Result(null, "aucune iframe active sur la fiche")) }
            continuation.invokeOnCancellation { finish(Result(null, "annulé")) }
            main.post {
                if (done.get()) return@post
                val activity = FlemmixRuntimeV16.currentActivity()
                val context = activity ?: (getContext() as? Context)
                if (context == null || (activity != null && (activity.isFinishing || activity.isDestroyed))) {
                    finish(Result(null, "contexte WebView indisponible"))
                    return@post
                }
                try {
                    val w = WebView(context).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        alpha = 0.01f
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.setSupportMultipleWindows(false)
                        webViewClient = object : WebViewClient() {}
                    }
                    view = w
                    if (activity != null) activity.addContentView(w, ViewGroup.LayoutParams(1, 1))
                    lateinit var poll: Runnable
                    poll = Runnable {
                        if (done.get()) return@Runnable
                        w.evaluateJavascript(currentIframe) { returned ->
                            if (done.get()) return@evaluateJavascript
                            val raw = runCatching { JSONTokener(returned).nextValue() as? String }
                                .getOrNull().orEmpty()
                            if (raw.isNotBlank() && FlemmixHostFamilies.isKnownHost(raw)) {
                                finish(Result(raw, "iframe native de la fiche détectée"))
                            }
                        }
                        if (!done.get()) main.postDelayed(poll, 300L)
                    }
                    check = poll
                    w.loadUrl(pageUrl)
                    main.postDelayed(poll, 400L)
                    main.postDelayed(deadline, timeoutMs)
                } catch (_: Throwable) {
                    finish(Result(null, "WebView de la fiche non initialisable"))
                }
            }
        }
}
