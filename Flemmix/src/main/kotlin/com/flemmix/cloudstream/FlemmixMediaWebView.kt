package com.flemmix.cloudstream

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
 * A short-lived WebView used ONLY to observe openly loaded media URLs.
 * It does not navigate the Flemmix player buttons, solve challenges, execute
 * trusted-gesture simulations, harvest cookies, or render the final video.
 * CloudStream's native player receives the resulting media URL, if any.
 */
internal object FlemmixMediaWebView {
    data class Media(
        val url: String,
        val referer: String,
        val userAgent: String?,
        val origin: String?,
    )

    data class Result(val media: Media?, val status: String)

    // Query strings are allowed. Never treat arbitrary links or HTML embeds as video.
    private val mediaPath = Regex("""(?i)\.(?:m3u8|mp4|mpd|webm)(?:$|[?#])""")

    internal fun mediaType(url: String): String? {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return null
        if (parsed.scheme != "https" || parsed.host.isNullOrBlank() || parsed.userInfo != null) return null
        val path = parsed.path.orEmpty().lowercase()
        return when {
            path.endsWith(".m3u8") -> "hls"
            path.endsWith(".mpd") -> "dash"
            path.endsWith(".mp4") || path.endsWith(".webm") -> "video"
            else -> null
        }
    }

    private fun originOf(value: String?): String? = runCatching {
        val uri = URI(value)
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) null
        else "${uri.scheme}://${uri.rawAuthority}"
    }.getOrNull()

    /**
     * Observe an embed in an isolated WebView for a bounded period, without a click.
     * The browser may not request a stream until the user interacts; that is a
     * genuine limitation and is reported as no media, not a successful link.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniff(embedUrl: String, referer: String?, timeoutMs: Long = 3_500L): Result =
        suspendCancellableCoroutine { continuation ->
            val main = Handler(Looper.getMainLooper())
            val done = AtomicBoolean(false)
            var view: WebView? = null
            var visiblePanel: ViewGroup? = null
            var poll: Runnable? = null
            var scrollKeeper: FlemmixKeepPlayerVisible? = null
            lateinit var deadline: Runnable
            val safeReferer = referer?.takeIf { originOf(it) != null } ?: embedUrl
            val expected = runCatching { URI(embedUrl) }.getOrNull()
            if (expected?.scheme != "https" || expected.host.isNullOrBlank() || expected.userInfo != null) {
                continuation.resume(Result(null, "adresse du lecteur non HTTPS"))
                return@suspendCancellableCoroutine
            }

            fun finish(result: Result) {
                if (!done.compareAndSet(false, true)) return
                main.removeCallbacks(deadline)
                poll?.let(main::removeCallbacks)
                scrollKeeper?.stop()
                scrollKeeper = null
                main.post {
                    runCatching {
                        view?.let { w ->
                            FlemmixWebViewPanel.remove(w, visiblePanel)
                            w.stopLoading()
                            w.destroy()
                        }
                    }
                    visiblePanel = null
                    view = null
                }
                if (continuation.isActive) continuation.resume(result)
            }

            fun deliver(raw: String?, pageReferer: String?, userAgent: String?, origin: String?) {
                if (done.get() || raw.isNullOrBlank()) return
                val candidateUrl = raw.trim()
                if (mediaType(candidateUrl) == null || candidateUrl == embedUrl) return
                val resolvedReferer = pageReferer?.takeIf { originOf(it) != null } ?: embedUrl
                finish(Result(Media(candidateUrl, resolvedReferer, userAgent, origin?.takeIf { originOf(it) != null }), "média HTTPS observé"))
            }

            // Passively inspect HTML video/source elements. This does NOT call
            // .play(), click player controls, or interact with a challenge.
            val inspectVideoTags = """
                (function(){
                  var found=[];
                  function add(u){
                    if(!u || typeof u!=='string')return;
                    try {var full=new URL(u,document.baseURI).href;
                      if(/^https:\/\//.test(full)) found.push(full);
                    } catch(e){}
                  }
                  document.querySelectorAll('video,video source').forEach(function(v){
                    add(v.currentSrc); add(v.src); add(v.getAttribute('src'));
                    if(v.tagName==='VIDEO' && !v.dataset.flemmixProbe &&
                       (v.src || v.querySelector('source[src]'))) {
                      v.dataset.flemmixProbe='1';
                      v.muted=true; v.preload='metadata';
                      try{v.load();}catch(e){}
                    }
                  });
                  return JSON.stringify(found.slice(0,12));
                })();
            """.trimIndent()

            deadline = Runnable { finish(Result(null, "aucune requête vidéo observée")) }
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
                    val visible = FlemmixWebViewSettings.isVisible() && activity != null
                    val w = WebView(context).apply {
                        // Quiet mode must keep a normally rendered WebView.
                        setBackgroundColor(Color.WHITE)
                        alpha = 1f
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.setSupportMultipleWindows(false)
                        // The WebView is not used as a video player; no gesture
                        // emulation or autoplay is required for URL observation.
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest,
                            ): WebResourceResponse? {
                                if (!done.get()) {
                                    val mediaUrl = request.url.toString()
                                    if (mediaPath.containsMatchIn(mediaUrl)) {
                                        val reqHeaders = request.requestHeaders
                                        main.post {
                                            deliver(
                                                mediaUrl,
                                                reqHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value,
                                                settings.userAgentString,
                                                reqHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value,
                                            )
                                        }
                                    }
                                }
                                return null // allow normal browser requests
                            }
                        }
                    }
                    view = w
                    val attached = if (activity != null && visible) {
                        visiblePanel = FlemmixWebViewPanel.attach(activity, w, "Flemmix · lecteur vidéo")
                        w.parent != null
                    } else if (activity != null) {
                        FlemmixWebViewPanel.attachBehind(activity, w)
                    } else false
                    if (!attached) {
                        finish(Result(null, "impossible d'attacher le lecteur à la fenêtre Android"))
                        return@post
                    }
                    val agent = w.settings.userAgentString
                    lateinit var check: Runnable
                    check = Runnable {
                        if (done.get()) return@Runnable
                        w.evaluateJavascript(inspectVideoTags) { result ->
                            if (done.get()) return@evaluateJavascript
                            val encoded = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()
                            val links = runCatching { JSONArray(encoded ?: "[]") }.getOrNull()
                            if (links != null) {
                                for (index in 0 until links.length()) {
                                    val found = links.optString(index)
                                    if (mediaType(found) != null) {
                                        deliver(found, embedUrl, agent, originOf(embedUrl))
                                        break
                                    }
                                }
                            }
                        }
                        if (!done.get()) main.postDelayed(check, 350L)
                    }
                    poll = check
                    w.loadUrl(embedUrl, mapOf("Referer" to safeReferer))
                    scrollKeeper = FlemmixKeepPlayerVisible(
                        w, FlemmixKeepPlayerVisible.Mode.EMBED, main
                    ).also { it.start() }
                    // Inspect video tags only after bringing the video area
                    // into view. Network interception stays passive while it
                    // loads, and the keeper continues through any auto-scroll.
                    scrollKeeper?.beforeCapture(1_250L) { _ ->
                        if (!done.get()) main.post(check)
                    }
                    main.postDelayed(deadline, timeoutMs)
                } catch (_: Throwable) {
                    finish(Result(null, "WebView non initialisable"))
                }
            }
        }
}
