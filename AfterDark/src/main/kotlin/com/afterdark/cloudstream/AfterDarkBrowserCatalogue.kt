package com.afterdark.cloudstream

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * First-party browser transport for GoStrm JSON APIs, used only when
 * the ordinary HTTP request received a real Cloudflare challenge.
 * The user can complete the challenge normally; no challenge is clicked,
 * bypassed or replayed by this class.
 *
 * A native player WebView is never created here.
 */
internal object AfterDarkBrowserCatalogue {
    private const val TAG = "AfterDarkBrowser"
    private const val TIMEOUT_MS = 90_000L
    private const val POLL_MS = 500L
    private val mutex = Mutex()
    private var contextRef: WeakReference<Context>? = null
    private var lastActivity: WeakReference<Activity>? = null
    private var registeredApplication: Application? = null
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) {
            lastActivity = WeakReference(activity)
        }
        override fun onActivityPaused(activity: Activity) {
            if (lastActivity?.get() === activity) lastActivity = null
        }
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (lastActivity?.get() === activity) lastActivity = null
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

    /** Reuses only clearance earned by this device's WebView, together with its UA. */
    fun clearanceHeaders(origin: String): Map<String, String> {
        val context = contextRef?.get() ?: return emptyMap()
        if (!origin.startsWith("https://") || origin.contains('@')) return emptyMap()
        val cookie = runCatching { CookieManager.getInstance().getCookie("$origin/") }
            .getOrNull()?.takeIf { value ->
                value.split(';').any { part -> part.trim().startsWith("cf_clearance=") }
            } ?: return emptyMap()
        val ua = runCatching { WebSettings.getDefaultUserAgent(context) }
            .getOrNull()?.takeIf(String::isNotBlank) ?: return emptyMap()
        return mapOf("Cookie" to cookie, "User-Agent" to ua)
    }

    private fun allowedPath(path: String): Boolean =
        path.startsWith("/api/explore/") || path.startsWith("/api/search?") ||
        path.startsWith("/api/titles/") || path.startsWith("/api/watch-title?") ||
        path.startsWith("/api/streams?") || path.startsWith("/api/subtitles?")

    suspend fun get(origin: String, path: String): String? {
        if (!origin.startsWith("https://") || !allowedPath(path) ||
            path.contains("..") || path.contains('\\') || path.contains('#')) return null
        return mutex.withLock {
            withTimeoutOrNull(TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { continuation ->
                        val handler = Handler(Looper.getMainLooper())
                        val ended = AtomicBoolean(false)
                        var dialog: Dialog? = null
                        var browser: WebView? = null
                        var timer: Runnable? = null

                        fun destroy() {
                            timer?.let(handler::removeCallbacks)
                            runCatching { dialog?.setOnCancelListener(null) }
                            runCatching { dialog?.dismiss() }
                            runCatching {
                                browser?.stopLoading()
                                browser?.loadUrl("about:blank")
                                browser?.removeAllViews()
                                browser?.destroy()
                            }
                            dialog = null
                            browser = null
                        }

                        fun finish(value: String?) {
                            if (!ended.compareAndSet(false, true)) return
                            handler.post {
                                destroy()
                                if (continuation.isActive) continuation.resume(value)
                            }
                        }
                        continuation.invokeOnCancellation {
                            if (ended.compareAndSet(false, true)) handler.post { destroy() }
                        }
                        try {
                            val activity = activity()
                            if (activity == null) {
                                Log.w(TAG, "Impossible de présenter la vérification : aucune activité visible")
                                finish(null)
                                return@suspendCancellableCoroutine
                            }
                            val root = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setBackgroundColor(Color.BLACK)
                            }
                            val message = TextView(activity).apply {
                                text = "GoStrm · Vérification Cloudflare. Complétez-la si elle apparaît."
                                setTextColor(Color.WHITE)
                                textSize = 14f
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(20, 12, 12, 12)
                            }
                            val cancel = Button(activity).apply {
                                text = "Annuler"
                                setOnClickListener { finish(null) }
                            }
                            val heading = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                addView(message, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                                addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                            }
                            val view = WebView(activity)
                            browser = view
                            view.settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                loadsImagesAutomatically = true
                                cacheMode = WebSettings.LOAD_DEFAULT
                            }
                            CookieManager.getInstance().apply {
                                setAcceptCookie(true)
                                setAcceptThirdPartyCookies(view, true)
                            }
                            val targetOrigin = android.net.Uri.parse(origin).host?.lowercase()
                            // JS runs only on the real published first-party site.
                            // Never evaluate scripts on Cloudflare or external origins.
                            var currentOriginReady = false
                            var requestRunning = false
                            var lastRequestAt = 0L
                            val jsPath = JSONObject.quote(path)
                            val launchFetch = """
                                (function(){
                                  if (window.__afterdarkCataloguePending) return;
                                  window.__afterdarkCataloguePending = true;
                                  window.__afterdarkCatalogueAnswer = null;
                                  fetch($jsPath, {credentials:'include',headers:{Accept:'application/json'}})
                                    .then(async r=>({status:r.status,type:r.headers.get('content-type')||'',text:await r.text()}))
                                    .then(x=>{window.__afterdarkCatalogueAnswer=x;})
                                    .catch(()=>{window.__afterdarkCatalogueAnswer={status:0,type:'',text:''};})
                                    .finally(()=>{window.__afterdarkCataloguePending=false;});
                                })();
                            """.trimIndent()
                            view.webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                    currentOriginReady = false
                                    requestRunning = false
                                    super.onPageStarted(view, url, favicon)
                                }
                                override fun onReceivedError(
                                    view: WebView?, request: WebResourceRequest?, error: WebResourceError?,
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        Log.w(TAG, "Chargement de la vérification : WebView erreur=${error?.errorCode}")
                                    }
                                }
                                override fun onReceivedHttpError(
                                    view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?,
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        Log.i(TAG, "Page de vérification HTTP ${response?.statusCode}")
                                    }
                                }
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    val uri = runCatching { android.net.Uri.parse(url) }.getOrNull()
                                    currentOriginReady = uri?.scheme == "https" && uri.host?.lowercase() == targetOrigin
                                    if (currentOriginReady) message.text = "GoStrm · Recherche du catalogue après vérification…"
                                }
                            }
                            view.webChromeClient = WebChromeClient()
                            root.addView(heading)
                            root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                            dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
                                setContentView(root)
                                setCancelable(true)
                                setOnCancelListener { finish(null) }
                                show()
                            }
                            view.loadUrl("$origin/")
                            val poller = object : Runnable {
                                override fun run() {
                                    if (ended.get()) return
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (currentOriginReady && !requestRunning && now - lastRequestAt >= 1_800L) {
                                        requestRunning = true
                                        lastRequestAt = now
                                        view.evaluateJavascript(launchFetch, null)
                                    }
                                    if (currentOriginReady) {
                                        view.evaluateJavascript("JSON.stringify(window.__afterdarkCatalogueAnswer || null)") { output ->
                                            if (ended.get() || !currentOriginReady) return@evaluateJavascript
                                            val parsed = runCatching {
                                                val text = JSONTokener(output).nextValue() as? String
                                                if (text.isNullOrBlank() || text == "null") null else JSONObject(text)
                                            }.getOrNull()
                                            if (parsed != null) {
                                                requestRunning = false
                                                val status = parsed.optInt("status")
                                                val type = parsed.optString("type")
                                                val body = parsed.optString("text")
                                                if (status in 200..299 &&
                                                    (type.contains("json", ignoreCase = true) || body.trimStart().startsWith("{")) &&
                                                    body.isNotEmpty() && body.length <= 1_500_000) {
                                                    Log.i(TAG, "Catalogue reçu depuis le navigateur après vérification, status=$status")
                                                    finish(body)
                                                } else if (status != 0) {
                                                    Log.i(TAG, "Catalogue navigateur HTTP $status, nouvelle tentative après vérification")
                                                    view.evaluateJavascript(
                                                        "window.__afterdarkCatalogueAnswer = null", null)
                                                }
                                            }
                                        }
                                    }
                                    handler.postDelayed(this, POLL_MS)
                                }
                            }
                            timer = poller
                            handler.postDelayed(poller, 500L)
                        } catch (error: Exception) {
                            Log.w(TAG, "Navigateur de vérification indisponible", error)
                            finish(null)
                        }
                    }
                }
            }
        }
    }
}
