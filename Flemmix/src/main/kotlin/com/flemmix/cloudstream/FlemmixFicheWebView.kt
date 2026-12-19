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
import org.json.JSONArray
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Load a Flemmix fiche once, then activate its fx1_ buttons with ordinary
 * DOM element.click() calls. No trusted-event impersonation or coordinate
 * injection is used. If the site rejects synthetic clicks, that button is
 * simply reported as unresolved.
 */
internal object FlemmixFicheWebView {
    data class Result(
        val firstEmbedUrl: String?,
        val embedsByToken: Map<String, String>,
        val attemptedClicks: Int,
        val resolvedClicks: Int,
        val status: String,
    )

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

    private val tokensScript = """
        (function() {
          var out = [];
          var seen = Object.create(null);
          document.querySelectorAll('[data-v^="fx1_"]').forEach(function(el) {
            var v = el.getAttribute('data-v') || '';
            if (v && !seen[v]) { seen[v] = true; out.push(v); }
          });
          return JSON.stringify(out);
        })()
    """.trimIndent()

    private fun clickScript(token: String): String {
        // fx1_ tokens are opaque ASCII identifiers, but quote defensively.
        val quoted = org.json.JSONObject.quote(token)
        return """
            (function() {
              var token = $quoted;
              var nodes = document.querySelectorAll('[data-v]');
              for (var i = 0; i < nodes.length; i++) {
                if ((nodes[i].getAttribute('data-v') || '') === token) {
                  try { nodes[i].click(); return 'clicked'; }
                  catch (e) { return 'error'; }
                }
              }
              return 'missing';
            })()
        """.trimIndent()
    }

    private fun decodeJsString(value: String?): String =
        runCatching { JSONTokener(value ?: "null").nextValue() as? String }
            .getOrNull().orEmpty()

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun collect(pageUrl: String, timeoutMs: Long = 20_000L): Result =
        suspendCancellableCoroutine { continuation ->
            val parsed = runCatching { URI(pageUrl) }.getOrNull()
            if (parsed?.scheme != "https" || parsed.host.isNullOrBlank() || parsed.userInfo != null) {
                continuation.resume(Result(null, emptyMap(), 0, 0, "fiche non HTTPS"))
                return@suspendCancellableCoroutine
            }

            val main = Handler(Looper.getMainLooper())
            val done = AtomicBoolean(false)
            var view: WebView? = null
            val embeds = linkedMapOf<String, String>()
            var firstEmbed: String? = null
            var attempted = 0
            var resolved = 0
            var deadline: Runnable? = null

            fun finish(status: String) {
                if (!done.compareAndSet(false, true)) return
                deadline?.let(main::removeCallbacks)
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
                if (continuation.isActive) {
                    continuation.resume(Result(firstEmbed, embeds.toMap(), attempted, resolved, status))
                }
            }

            fun readIframe(w: WebView, callback: (String) -> Unit) {
                w.evaluateJavascript(currentIframe) { returned -> callback(decodeJsString(returned)) }
            }

            fun clickAndWait(w: WebView, tokens: List<String>, index: Int, previous: String) {
                if (done.get()) return
                if (index >= tokens.size) {
                    finish("${resolved}/${attempted} clic(s) DOM résolu(s)")
                    return
                }
                val token = tokens[index]
                attempted++
                w.evaluateJavascript(clickScript(token)) {
                    val started = android.os.SystemClock.elapsedRealtime()
                    fun poll() {
                        if (done.get()) return
                        readIframe(w) { current ->
                            if (done.get()) return@readIframe
                            if (current.isNotBlank() && current != previous && FlemmixHostFamilies.isKnownHost(current)) {
                                embeds[token] = current
                                resolved++
                                main.postDelayed({ clickAndWait(w, tokens, index + 1, current) }, 180L)
                            } else if (android.os.SystemClock.elapsedRealtime() - started >= 1_500L) {
                                // The first button may already be selected before the click.
                                if (index == 0 && current.isNotBlank() && FlemmixHostFamilies.isKnownHost(current)) {
                                    embeds[token] = current
                                    if (firstEmbed == null) firstEmbed = current
                                    resolved++
                                }
                                main.postDelayed({ clickAndWait(w, tokens, index + 1, current.ifBlank { previous }) }, 100L)
                            } else {
                                main.postDelayed({ poll() }, 180L)
                            }
                        }
                    }
                    main.postDelayed({ poll() }, 120L)
                }
            }

            continuation.invokeOnCancellation { finish("annulé") }
            main.post {
                if (done.get()) return@post
                val activity = FlemmixRuntimeV16.currentActivity()
                val context = activity ?: (getContext() as? Context)
                if (context == null || (activity != null && (activity.isFinishing || activity.isDestroyed))) {
                    finish("contexte WebView indisponible")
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

                    val timeout = Runnable { finish("expiration après ${attempted} clic(s), ${resolved} résolu(s)") }
                    deadline = timeout
                    main.postDelayed(timeout, timeoutMs)

                    w.loadUrl(pageUrl)
                    main.postDelayed({
                        if (done.get()) return@postDelayed
                        readIframe(w) { initial ->
                            if (initial.isNotBlank() && FlemmixHostFamilies.isKnownHost(initial)) firstEmbed = initial
                            w.evaluateJavascript(tokensScript) { returned ->
                                if (done.get()) return@evaluateJavascript
                                val json = decodeJsString(returned)
                                val tokens = runCatching {
                                    val arr = JSONArray(json)
                                    buildList {
                                        for (i in 0 until arr.length()) {
                                            val token = arr.optString(i)
                                            if (token.startsWith("fx1_") && token.length <= 8192) add(token)
                                        }
                                    }
                                }.getOrDefault(emptyList())
                                if (tokens.isEmpty()) {
                                    finish(if (firstEmbed != null) "iframe initial uniquement" else "aucun bouton fx1_ dans le DOM")
                                } else {
                                    clickAndWait(w, tokens, 0, initial)
                                }
                            }
                        }
                    }, 700L)
                } catch (_: Throwable) {
                    finish("WebView de la fiche non initialisable")
                }
            }
        }
}
