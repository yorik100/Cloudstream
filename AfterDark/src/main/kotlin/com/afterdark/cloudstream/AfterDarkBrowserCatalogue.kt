package com.afterdark.cloudstream

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume
import kotlin.coroutines.Continuation

/**
 * The browser handles the site's normal Cloudflare verification, and makes
 * same-origin catalogue requests using the verified session. The video player
 * remains native. The browser stays attached behind the host UI at alpha=0,
 * without any foreground dialog, focus, touch input or audio. Successful
 * JSON requests keep the browser alive for subsequent API calls.
 *
 * A challenge requiring human interaction cannot be completed in this
 * non-interactive mode. We time out instead of opening UI or looping.
 * No automatic challenge clicks, token generation or external proxy are used.
 */
internal object AfterDarkBrowserCatalogue {
    private const val TAG = "AfterDarkBrowser"
    private const val TIMEOUT_MS = 29_000L
    private const val CHALLENGE_WAIT_MS = 14_000L
    private const val MAX_PASSIVE_RETRIES = 2
    private const val POLL_MS = 350L
    private const val CACHE_TTL_MS = 120_000L
    private val mutex = Mutex()
    private val handler = Handler(Looper.getMainLooper())
    private val verificationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // These are accessed exclusively on the main thread. A queued warmup
    // is started once the host Activity has actually resumed.
    private var requestedVerificationOrigin: String? = null
    private var attemptedVerificationOrigin: String? = null
    private var contextRef: WeakReference<Context>? = null
    private var lastActivity: WeakReference<Activity>? = null
    private var registeredApplication: Application? = null
    @Volatile
    private var session: Session? = null

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) {
            lastActivity = WeakReference(activity)
            launchVerificationIfPossible()
        }
        override fun onActivityPaused(activity: Activity) {
            if (lastActivity?.get() === activity) lastActivity = null
        }
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (lastActivity?.get() === activity) lastActivity = null
            if (session?.activity === activity) session?.dispose()
        }
    }

    fun init(context: Context) {
        contextRef = WeakReference(context)
        val app = context.applicationContext as? Application ?: return
        if (registeredApplication !== app) {
            registeredApplication?.unregisterActivityLifecycleCallbacks(lifecycle)
            app.registerActivityLifecycleCallbacks(lifecycle)
            registeredApplication = app
        }
        if (context is Activity) lastActivity = WeakReference(context)
        handler.post { launchVerificationIfPossible() }
    }

    /**
     * Called immediately when the directory has confirmed the GoStrm origin
     * but the native HTTP probe has hit a genuine Cloudflare challenge.
     * Never blocks the resolver or opens foreground UI.
     */
    fun startVerification(origin: String) {
        val normalized = canonicalOrigin(origin) ?: return
        handler.post {
            if (requestedVerificationOrigin != normalized) {
                requestedVerificationOrigin = normalized
                attemptedVerificationOrigin = null
            }
            Log.i(TAG, "Registre valide : vérification anticipée demandée pour $normalized")
            launchVerificationIfPossible()
        }
    }

    /** One automatic attempt per published origin, no reload/retry loop. */
    private fun launchVerificationIfPossible() {
        val origin = requestedVerificationOrigin ?: return
        if (attemptedVerificationOrigin == origin) return
        if (activity() == null) {
            Log.i(TAG, "Vérification anticipée différée : activité CloudStream non disponible")
            return
        }
        attemptedVerificationOrigin = origin
        verificationScope.launch {
            // A successful first-party JSON response also primes the 2-minute
            // cache for the upcoming Films home section.
            val result = try {
                get(origin, "/api/explore/films")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Vérification anticipée : erreur", error)
                null
            }
            if (result != null) {
                Log.i(TAG, "Vérification anticipée réussie : JSON films en cache")
            } else {
                Log.w(TAG, "Vérification anticipée non aboutie ; aucune relance automatique")
            }
        }
    }

    private fun activity(): Activity? {
        lastActivity?.get()?.let { if (!it.isFinishing && !it.isDestroyed) return it }
        var cursor: Context? = contextRef?.get()
        val seen = HashSet<Context>()
        while (cursor != null && seen.add(cursor)) {
            when (cursor) {
                is Activity -> return cursor.takeUnless { it.isFinishing || it.isDestroyed }
                is ContextWrapper -> cursor = cursor.baseContext
                else -> return null
            }
        }
        return null
    }

    /** Native requests may reuse verified cookies ONLY with the same WebView UA. */
    fun clearanceHeaders(origin: String): Map<String, String> {
        val context = contextRef?.get() ?: return emptyMap()
        val normalized = canonicalOrigin(origin) ?: return emptyMap()
        val cookie = runCatching { CookieManager.getInstance().getCookie("$normalized/") }
            .getOrNull()?.takeIf { value ->
                value.split(';').any { part -> part.trim().startsWith("cf_clearance=") }
            } ?: return emptyMap()
        val ua = runCatching { WebSettings.getDefaultUserAgent(context) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return emptyMap()
        return mapOf("Cookie" to cookie, "User-Agent" to ua)
    }

    /** True only AFTER a real API response has been fetched in this WebView. */
    fun hasVerifiedSession(origin: String): Boolean {
        val normalized = canonicalOrigin(origin) ?: return false
        val s = session
        return s != null && !s.closed && s.verified && s.origin == normalized &&
            !s.activity.isFinishing && !s.activity.isDestroyed
    }

    private fun canonicalOrigin(origin: String): String? {
        val uri = runCatching { Uri.parse(origin) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host.isNullOrBlank() ||
            (uri.port != -1 && uri.port != 443) || uri.authority?.contains('@') == true ||
            !uri.path.isNullOrEmpty() && uri.path != "/" || uri.query != null || uri.fragment != null
        ) return null
        return "https://${uri.host!!.lowercase()}"
    }

    private fun allowedPath(path: String): Boolean =
        path.startsWith("/api/explore/") || path.startsWith("/api/search?") ||
        path.startsWith("/api/titles/") || path.startsWith("/api/watch-title?") ||
        path.startsWith("/api/streams?") || path.startsWith("/api/subtitles?")

    suspend fun get(origin: String, path: String): String? {
        val normalized = canonicalOrigin(origin) ?: return null
        if (!allowedPath(path) || path.contains("..") || path.contains('\\') ||
            path.contains('#') || path.contains("//") || path.length > 2048) return null
        return mutex.withLock {
            withTimeoutOrNull(TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<String?> { continuation ->
                        val owner = activity()
                        if (owner == null) {
                            Log.w(TAG, "Aucune activité CloudStream utilisable pour la WebView en arrière-plan")
                            continuation.resume(null)
                            return@suspendCancellableCoroutine
                        }
                        try {
                            var current = session
                            if (current == null || current.closed || current.origin != normalized ||
                                current.activity !== owner) {
                                current?.dispose()
                                current = Session(owner, normalized)
                                session = current
                            }
                            val requested = current
                            continuation.invokeOnCancellation {
                                handler.post { requested.cancel(continuation) }
                            }
                            requested.request(path, continuation)
                        } catch (error: Exception) {
                            Log.w(TAG, "Création de la WebView invisible impossible", error)
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }
                }
            }
        }
    }

    // Layered audio isolation: native per-WebView muting covers WebAudio and
    // subframes when supported; the document-start script also mutes media.
    // Never touch the device-wide music stream (CloudStream's video player).
    private val muteMediaScript = """
        (() => {
          if (window.__afterdarkSilent) return;
          window.__afterdarkSilent = true;
          const mute = el => {
            try {
              if (!el.defaultMuted) el.defaultMuted = true;
              if (!el.muted) el.muted = true;
              if (el.volume !== 0) el.volume = 0;
            } catch (_) {}
          };
          const scan = node => {
            try {
              if (node instanceof HTMLMediaElement) mute(node);
              if (node.querySelectorAll) node.querySelectorAll('audio,video').forEach(mute);
            } catch (_) {}
          };
          document.addEventListener('play', e => {
            if (e.target instanceof HTMLMediaElement) mute(e.target);
          }, true);
          document.addEventListener('volumechange', e => {
            if (e.target instanceof HTMLMediaElement) mute(e.target);
          }, true);
          const install = () => {
            scan(document);
            if (!document.documentElement) return;
            new MutationObserver(list => {
              for (const change of list) {
                if (change.type === 'attributes') scan(change.target);
                for (const node of change.addedNodes) scan(node);
              }
            }).observe(document.documentElement, {
              subtree:true, childList:true, attributes:true,
              attributeFilter:['src','autoplay','muted']
            });
          };
          if (document.readyState === 'loading')
            document.addEventListener('DOMContentLoaded', install, {once:true});
          else install();
          setInterval(() => scan(document), 750);
        })();
    """.trimIndent()

    /**
     * CloudStream loads the plugin in its own class loader: Gradle dependencies
     * aren't necessarily packaged with the plugin at runtime. Avoid any typed
     * AndroidX WebKit reference (including a WebViewFeature field access) here.
     * If the host supplies androidx.webkit, keep its per-WebView native audio
     * mute and the document-start hook; otherwise use standard Android WebView.
     */
    private fun configureAudio(web: WebView): Pair<Boolean, Boolean> {
        val featureClass = try {
            Class.forName("androidx.webkit.WebViewFeature")
        } catch (_: Throwable) {
            Log.i(TAG, "AndroidX WebKit absent : audio sans lecture automatique et mute JavaScript standard")
            return false to false
        }
        val compatClass = try {
            Class.forName("androidx.webkit.WebViewCompat")
        } catch (_: Throwable) {
            Log.i(TAG, "WebViewCompat absent : mute JavaScript standard")
            return false to false
        }
        val checkFeature = runCatching {
            featureClass.getMethod("isFeatureSupported", String::class.java)
        }.getOrNull() ?: return false to false
        fun supports(name: String) = runCatching {
            checkFeature.invoke(null, name) == true
        }.getOrDefault(false)
        val native = if (supports("MUTE_AUDIO")) {
            runCatching {
                compatClass.getMethod("setAudioMuted", WebView::class.java, java.lang.Boolean.TYPE)
                    .invoke(null, web, true)
                compatClass.getMethod("isAudioMuted", WebView::class.java)
                    .invoke(null, web) == true
            }.onFailure { Log.w(TAG, "Mute natif WebView indisponible", it) }
                .getOrDefault(false)
        } else false
        val documentStart = if (supports("DOCUMENT_START_SCRIPT")) {
            runCatching {
                compatClass.getMethod(
                    "addDocumentStartJavaScript", WebView::class.java,
                    String::class.java, java.util.Set::class.java,
                ).invoke(null, web, muteMediaScript, setOf("*"))
                true
            }.onFailure { Log.w(TAG, "Script de mute document-start indisponible", it) }
                .getOrDefault(false)
        } else false
        return native to documentStart
    }

    /** Standard framework fallback. Runs on the WebView's main thread. */
    private fun injectMute(web: WebView?) {
        if (web == null) return
        runCatching { web.evaluateJavascript(muteMediaScript, null) }
            .onFailure { Log.i(TAG, "Script de mute différé à la fin de la navigation") }
    }

    /** Does not take any pointer, keyboard, hover or accessibility input. */
    private class PassiveWebView(context: Context) : WebView(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = false
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = false
        override fun dispatchHoverEvent(event: MotionEvent): Boolean = false
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = false
        override fun onCheckIsTextEditor(): Boolean = false
    }

    private class Session(val activity: Activity, val origin: String) {
        private val siteHost: String = Uri.parse(origin).host!!.lowercase()
        private val cookieManager = CookieManager.getInstance()
        private val web = PassiveWebView(activity)
        private val parent = activity.findViewById<FrameLayout>(android.R.id.content)
            ?: error("Conteneur CloudStream introuvable pour la WebView invisible")
        private var pageReady = false
        private var navigationEpoch = 0
        private var nextId = 0
        private var pending: Pending? = null
        private var poller: Runnable? = null
        private val cache = LinkedHashMap<String, Cached>()
        @Volatile
        var verified = false
            private set
        @Volatile
        var closed = false
            private set

        private data class Cached(val body: String, val timestampMs: Long)
        private class Pending(
            val id: Int,
            val path: String,
            val continuation: kotlinx.coroutines.CancellableContinuation<String?>,
        ) {
            var launched = false
            var epoch = -1
            var waitingChallenge = false
            var clearanceAtChallenge: String? = null
            var responseInFlight = false
            var challengeAtMs = 0L
            var passiveRetries = 0
        }

        init {
            web.apply {
                alpha = 0f
                visibility = View.VISIBLE // Invisible alpha, not GONE: renderer stays alive.
                isClickable = false
                isLongClickable = false
                isFocusable = false
                isFocusableInTouchMode = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadsImagesAutomatically = true
                    mediaPlaybackRequiresUserGesture = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    cacheMode = WebSettings.LOAD_DEFAULT
                }
            }
            // A native mute is strictly confined to THIS WebView when supported.
            // Framework mediaPlaybackRequiresUserGesture is always enabled;
            // standard JS fallback runs on each navigation, not just at creation.
            val (nativeMuted, documentMuted) = configureAudio(web)
            Log.i(TAG, "Audio WebView: natif=$nativeMuted documentStart=$documentMuted " +
                "secoursJS=true gesteMediaRequis=${web.settings.mediaPlaybackRequiresUserGesture}")
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(web, true)
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    if (request?.isForMainFrame != true) return false
                    val uri = request.url
                    return uri.scheme != "https" || uri.host?.lowercase() != siteHost
                }
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    navigationEpoch++
                    pageReady = false
                    pending?.apply {
                        launched = false
                        responseInFlight = false
                        waitingChallenge = false
                        challengeAtMs = 0L
                    }
                    super.onPageStarted(view, url, favicon)
                    if (!documentMuted) injectMute(view)
                }
                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    if (!documentMuted) injectMute(view)
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!documentMuted) injectMute(view)
                    val uri = runCatching { Uri.parse(url) }.getOrNull()
                    pageReady = uri?.scheme == "https" && uri.host?.lowercase() == siteHost
                    if (pageReady) {
                        // A passive Cloudflare redirect may have completed.
                        pending?.let(::launchFetch)
                    }
                }
                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) Log.w(TAG, "WebView réseau : ${error?.errorCode}")
                }
                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?) {
                    if (request?.isForMainFrame == true) Log.i(TAG, "WebView navigation HTTP ${response?.statusCode}")
                }
            }
            web.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                    resultMsg: android.os.Message?,
                ): Boolean = false // No pop-ups or foreground browser windows.
            }
            // Insert at index 0 so native CloudStream controls are ABOVE it.
            // Full geometry is deliberate: script, fetch and cookies keep working.
            parent.addView(web, 0, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            web.loadUrl("$origin/")
            Log.i(TAG, "WebView lancée derrière CloudStream, alpha=0, entrée bloquée, sans fenêtre")
        }

        private fun clearance(): String? = cookieManager.getCookie("$origin/")
            ?.split(';')?.map(String::trim)?.firstOrNull { it.startsWith("cf_clearance=") }

        fun request(path: String, continuation: kotlinx.coroutines.CancellableContinuation<String?>) {
            if (closed) {
                if (continuation.isActive) continuation.resume(null)
                return
            }
            val now = SystemClock.elapsedRealtime()
            val cached = cache[path]
            if (cached != null && now - cached.timestampMs < CACHE_TTL_MS) {
                Log.i(TAG, "Réponse catalogue réutilisée en cache (${path.substringBefore('?')})")
                if (continuation.isActive) continuation.resume(cached.body)
                return
            }
            if (cached != null) cache.remove(path)
            check(pending == null) { "Appel catalogue concurrent malgré le mutex" }
            val p = Pending(++nextId, path, continuation)
            pending = p
            if (pageReady) launchFetch(p)
            startPoller()
        }

        private fun launchFetch(p: Pending) {
            if (closed || pending !== p || !pageReady || p.launched || p.waitingChallenge) return
            p.launched = true
            p.epoch = navigationEpoch
            val quotedPath = JSONObject.quote(p.path)
            val script = """
                (function(){
                  const id=${p.id};
                  window.__afterdarkResponses = window.__afterdarkResponses || {};
                  delete window.__afterdarkResponses[id];
                  fetch($quotedPath, {credentials:'include',headers:{Accept:'application/json'}})
                    .then(async r=>({status:r.status,type:r.headers.get('content-type')||'',
                      mitigated:r.headers.get('cf-mitigated')||'',text:await r.text()}))
                    .then(v=>{window.__afterdarkResponses[id]=v;})
                    .catch(()=>{window.__afterdarkResponses[id]={status:0,type:'',text:''};});
                })();
            """.trimIndent()
            Log.i(TAG, "WebView fetch ${p.path.substringBefore('?')} (sans recharger la page)")
            web.evaluateJavascript(script, null)
        }

        private fun startPoller() {
            if (poller != null) return
            val task = object : Runnable {
                override fun run() {
                    val p = pending ?: run { poller = null; return }
                    if (closed) { poller = null; return }
                    if (p.waitingChallenge && pageReady) {
                        val currentClearance = clearance()
                        if (currentClearance != null && currentClearance != p.clearanceAtChallenge &&
                            p.passiveRetries < MAX_PASSIVE_RETRIES) {
                            p.passiveRetries++
                            p.waitingChallenge = false
                            p.launched = false
                            Log.i(TAG, "Cloudflare : nouvelle session reconnue, essai passif ${p.passiveRetries}")
                            launchFetch(p)
                        } else if (p.challengeAtMs > 0L &&
                            SystemClock.elapsedRealtime() - p.challengeAtMs >= CHALLENGE_WAIT_MS) {
                            Log.w(TAG, "Cloudflare : vérification interactive requise; " +
                                "WebView cachée, aucun rechargement ni clic automatique")
                            finish(p, null, keepSession = verified)
                            return
                        }
                    }
                    if (p.launched && !p.waitingChallenge && pageReady && !p.responseInFlight) {
                        p.responseInFlight = true
                        val pollEpoch = p.epoch
                        val script = "JSON.stringify(window.__afterdarkResponses && window.__afterdarkResponses[${p.id}] || null)"
                        web.evaluateJavascript(script) { result ->
                            p.responseInFlight = false
                            if (closed || pending !== p || pollEpoch != navigationEpoch) return@evaluateJavascript
                            val raw = runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()
                            val response = runCatching { raw?.takeUnless { it == "null" }?.let { JSONObject(it) } }.getOrNull()
                            if (response != null) handleResponse(p, response)
                        }
                    }
                    if (pending === p && !closed) handler.postDelayed(this, POLL_MS)
                    else poller = null
                }
            }
            poller = task
            handler.postDelayed(task, 200L)
        }

        private fun handleResponse(p: Pending, response: JSONObject) {
            val status = response.optInt("status")
            val mime = response.optString("type")
            val body = response.optString("text")
            if (status in 200..299 && body.isNotEmpty() && body.length <= 2_500_000 &&
                (mime.contains("json", ignoreCase = true) || body.trimStart().startsWith("{") || body.trimStart().startsWith("["))) {
                verified = true
                cache[p.path] = Cached(body, SystemClock.elapsedRealtime())
                while (cache.size > 48) cache.remove(cache.keys.first())
                Log.i(TAG, "JSON reçu : HTTP $status, session déjà invisible en arrière-plan")
                finish(p, body, keepSession = true)
                return
            }
            val challenge = response.optString("mitigated").equals("challenge", ignoreCase = true) ||
                (body.contains("/cdn-cgi/challenge-platform/", ignoreCase = true) &&
                    body.contains("Just a moment", ignoreCase = true))
            if ((status == 403 || status == 503) && challenge) {
                p.waitingChallenge = true
                p.clearanceAtChallenge = clearance()
                p.challengeAtMs = SystemClock.elapsedRealtime()
                Log.w(TAG, "HTTP $status depuis WebView : challenge passif, " +
                    "attente limitée de la validation, sans interface ni rechargement")
                return
            }
            if (status != 0) {
                Log.w(TAG, "WebView JSON indisponible HTTP $status (aucune relance en boucle)")
                finish(p, null, keepSession = verified)
                return
            }
            // No foreground error dialog in silent/background mode.
            Log.w(TAG, "Requête WebView échouée : fermeture sans boucle")
            finish(p, null, keepSession = verified)
        }

        private fun finish(p: Pending, value: String?, keepSession: Boolean) {
            if (pending !== p || closed) return
            pending = null
            poller?.let(handler::removeCallbacks)
            poller = null
            // The browser is long-lived: do not accumulate full JSON answers
            // on its window object over repeated movie/episode requests.
            if (keepSession) web.evaluateJavascript(
                "if(window.__afterdarkResponses){delete window.__afterdarkResponses[${p.id}];}", null,
            )
            if (p.continuation.isActive) p.continuation.resume(value)
            if (!keepSession) dispose()
        }

        fun cancel(continuation: Continuation<String?>) {
            val p = pending ?: return
            if (p.continuation !== continuation) return
            dispose()
        }

        fun dispose() {
            if (closed) return
            closed = true
            poller?.let(handler::removeCallbacks)
            poller = null
            val p = pending
            pending = null
            runCatching { web.stopLoading() }
            runCatching { web.onPause() }
            runCatching { (web.parent as? ViewGroup)?.removeView(web) }
            runCatching { web.destroy() }
            cache.clear()
            if (session === this) session = null
            if (p != null && p.continuation.isActive) p.continuation.resume(null)
        }
    }
}
