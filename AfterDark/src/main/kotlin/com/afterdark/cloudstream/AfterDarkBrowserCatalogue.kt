package com.afterdark.cloudstream

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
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
 * remains native. Once a response succeeds, the WebView is hidden, NOT
 * destroyed or navigated to about:blank. Subsequent JSON requests reuse it.
 *
 * No automatic challenge clicks, token generation or external proxy are used.
 */
internal object AfterDarkBrowserCatalogue {
    private const val TAG = "AfterDarkBrowser"
    private const val TIMEOUT_MS = 90_000L
    private const val POLL_MS = 350L
    private const val CACHE_TTL_MS = 120_000L
    private val mutex = Mutex()
    private val handler = Handler(Looper.getMainLooper())
    private var contextRef: WeakReference<Context>? = null
    private var lastActivity: WeakReference<Activity>? = null
    private var registeredApplication: Application? = null
    @Volatile
    private var session: Session? = null

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) { lastActivity = WeakReference(activity) }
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
                            Log.w(TAG, "Aucune activité visible pour la vérification")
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
                            Log.w(TAG, "Ouverture du navigateur impossible", error)
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }
                }
            }
        }
    }

    private class Session(val activity: Activity, val origin: String) {
        private val siteHost: String = Uri.parse(origin).host!!.lowercase()
        private val cookieManager = CookieManager.getInstance()
        private val message = TextView(activity).apply {
            text = "GoStrm · Vérification Cloudflare. Complétez-la si elle apparaît."
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(20, 12, 12, 12)
        }
        private val retry = Button(activity).apply { text = "Réessayer" }
        private val cancelButton = Button(activity).apply { text = "Annuler" }
        private val web = WebView(activity)
        private val dialog: Dialog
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
        }

        init {
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.BLACK)
            }
            retry.setOnClickListener {
                val p = pending ?: return@setOnClickListener
                p.waitingChallenge = false
                p.launched = false
                pageReady = false
                message.text = "GoStrm · Actualisation demandée…"
                web.reload() // Only when the user explicitly taps Retry.
            }
            cancelButton.setOnClickListener { dispose() }
            val heading = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(message, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(retry, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(cancelButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            web.setBackgroundColor(Color.BLACK)
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = true
                cacheMode = WebSettings.LOAD_DEFAULT
            }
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
                    }
                    super.onPageStarted(view, url, favicon)
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    val uri = runCatching { Uri.parse(url) }.getOrNull()
                    pageReady = uri?.scheme == "https" && uri.host?.lowercase() == siteHost
                    if (pageReady) {
                        message.text = "GoStrm · Consultation du catalogue…"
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
            web.webChromeClient = WebChromeClient()
            root.addView(heading)
            root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
                setContentView(root)
                setCancelable(true)
                setOnCancelListener { dispose() }
                show()
            }
            // Exactly one initial navigation per session, never per API call.
            web.loadUrl("$origin/")
            Log.i(TAG, "Session WebView créée, une seule navigation initiale")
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
            if (!verified) {
                if (!dialog.isShowing) dialog.show()
                message.text = "GoStrm · Vérification Cloudflare. Complétez-la si elle apparaît."
            }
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
                        if (currentClearance != null && currentClearance != p.clearanceAtChallenge) {
                            p.waitingChallenge = false
                            p.launched = false
                            launchFetch(p)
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
                Log.i(TAG, "JSON reçu : HTTP $status, session conservée, WebView masquée")
                finish(p, body, keepSession = true)
                return
            }
            val challenge = response.optString("mitigated").equals("challenge", ignoreCase = true) ||
                (body.contains("/cdn-cgi/challenge-platform/", ignoreCase = true) &&
                    body.contains("Just a moment", ignoreCase = true))
            if ((status == 403 || status == 503) && challenge) {
                p.waitingChallenge = true
                p.clearanceAtChallenge = clearance()
                if (!dialog.isShowing) dialog.show()
                message.text = "GoStrm · Vérification requise. Effectuez-la, ou appuyez sur Réessayer."
                Log.w(TAG, "HTTP $status depuis WebView ; attente de vérification, sans rechargement automatique")
                return
            }
            if (status != 0) {
                Log.w(TAG, "WebView JSON indisponible HTTP $status (aucune relance en boucle)")
                finish(p, null, keepSession = verified)
                return
            }
            // Network/fetch error: show a clear prompt instead of infinite polling.
            if (!dialog.isShowing) dialog.show()
            p.waitingChallenge = true
            p.clearanceAtChallenge = clearance()
            message.text = "GoStrm · Requête impossible. Appuyez sur Réessayer ou Annuler."
            Log.w(TAG, "Requête WebView échouée, attente d'une action utilisateur")
        }

        private fun finish(p: Pending, value: String?, keepSession: Boolean) {
            if (pending !== p || closed) return
            pending = null
            poller?.let(handler::removeCallbacks)
            poller = null
            if (keepSession) dialog.hide()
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
            dialog.setOnCancelListener(null)
            runCatching { dialog.dismiss() }
            runCatching { web.stopLoading() }
            runCatching { web.loadUrl("about:blank") }
            runCatching { web.removeAllViews() }
            runCatching { web.destroy() }
            cache.clear()
            if (session === this) session = null
            if (p != null && p.continuation.isActive) p.continuation.resume(null)
        }
    }
}
