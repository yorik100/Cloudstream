package com.frembed.cloudstream

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * A visible, disposable browser, similar to the legacy AfterDark flow.
 * It visits the normal title page, lets the website run its real click
 * handlers, and observes actual HLS requests made by the embedded player.
 * It does not construct signed URLs, skip timers or replay advertising calls.
 */
internal object FrembedVipWebView {
    private const val TAG = "FrembedVIP"
    private const val TIMEOUT_MS = 110_000L
    private const val POLL_MS = 900L
    private val sessionMutex = Mutex()
    private var contextRef: WeakReference<Context>? = null
    private var foregroundActivity: WeakReference<Activity>? = null
    private var registeredApplication: Application? = null
    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) {
            foregroundActivity = WeakReference(activity)
        }
        override fun onActivityPaused(activity: Activity) {
            if (foregroundActivity?.get() === activity) foregroundActivity = null
        }
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (foregroundActivity?.get() === activity) foregroundActivity = null
        }
    }

    data class Media(
        val url: String,
        val referer: String,
        val headers: Map<String, String>,
    )

    fun init(context: Context) {
        contextRef = WeakReference(context)
        val application = context.applicationContext as? Application ?: return
        if (registeredApplication !== application) {
            registeredApplication?.unregisterActivityLifecycleCallbacks(callbacks)
            application.registerActivityLifecycleCallbacks(callbacks)
            registeredApplication = application
        }
        if (context is Activity) foregroundActivity = WeakReference(context)
    }

    private fun activity(): Activity? {
        foregroundActivity?.get()?.let { active ->
            if (!active.isFinishing && !active.isDestroyed) return active
        }
        var context = contextRef?.get()
        val visited = HashSet<Context>()
        while (context != null && visited.add(context)) {
            when (context) {
                is Activity -> return context
                is ContextWrapper -> context = context.baseContext
                else -> return null
            }
        }
        return null
    }

    private fun isManifest(raw: String): Boolean {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return false
        val path = uri.path.orEmpty().lowercase()
        if (!path.endsWith(".m3u8")) return false
        // The free resolver already rejects this decoy; don't bring it back via VIP.
        if (raw.contains("test-video", true) || raw.contains("test_video", true)) return false
        return true
    }

    private fun playbackPages(mainUrl: String, request: FrembedPlaybackRequest): List<String> {
        val slug = request.slug.orEmpty()
            .takeIf { it.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")) }
            ?: "cloudstream"
        val id = request.tmdbId
        if (request.type == "movie") {
            return listOf(
                "$mainUrl/movies/$slug/$id",
                "$mainUrl/films?id=$id",
            ).distinct()
        }
        request.season ?: return emptyList()
        request.episode ?: return emptyList()
        // The website selects episodes inside the series page. /series?id=...
        // produces a 404/redirect for some titles, and adding ?epi=2 to the
        // catalogue page does not select episode 2. Open the catalogue itself,
        // then select and confirm the requested episode in its UI.
        return listOf(
            "$mainUrl/animes/tv/$slug/$id",
            "$mainUrl/tv-show/$slug/$id",
        ).distinct()
    }

    suspend fun resolve(mainUrl: String, request: FrembedPlaybackRequest): Media? =
        sessionMutex.withLock {
            withTimeoutOrNull(TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { continuation ->
                        val handler = Handler(Looper.getMainLooper())
                        val ended = AtomicBoolean(false)
                        var dialog: Dialog? = null
                        var browser: WebView? = null
                        var poll: Runnable? = null

                        fun finish(media: Media?) {
                            if (!ended.compareAndSet(false, true)) return
                            handler.post {
                                poll?.let(handler::removeCallbacks)
                                dialog?.setOnCancelListener(null)
                                runCatching { dialog?.dismiss() }
                                runCatching {
                                    browser?.stopLoading()
                                    browser?.loadUrl("about:blank")
                                    browser?.removeAllViews()
                                    browser?.destroy()
                                }
                                dialog = null
                                browser = null
                                if (continuation.isActive) continuation.resume(media)
                            }
                        }

                        continuation.invokeOnCancellation {
                            if (ended.compareAndSet(false, true)) {
                                handler.post {
                                    poll?.let(handler::removeCallbacks)
                                    dialog?.setOnCancelListener(null)
                                    runCatching { dialog?.dismiss() }
                                    runCatching {
                                        browser?.stopLoading()
                                        browser?.loadUrl("about:blank")
                                        browser?.removeAllViews()
                                        browser?.destroy()
                                    }
                                }
                            }
                        }

                        try {
                            val activity = activity()?.takeUnless { it.isFinishing }
                            if (activity == null) {
                                Log.w(TAG, "Activity indisponible pour le navigateur VIP")
                                finish(null)
                                return@suspendCancellableCoroutine
                            }

                            val pages = playbackPages(mainUrl, request)
                            if (pages.isEmpty()) {
                                finish(null)
                                return@suspendCancellableCoroutine
                            }

                            val root = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                setBackgroundColor(Color.BLACK)
                            }
                            val info = TextView(activity).apply {
                                text = "Frembed VIP · ouverture du lecteur…"
                                setTextColor(Color.WHITE)
                                textSize = 14f
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(22, 14, 22, 14)
                            }
                            val cancel = Button(activity).apply {
                                text = "Annuler"
                                setOnClickListener { finish(null) }
                            }
                            val bar = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                                addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                            }
                            val view = WebView(activity)
                            browser = view
                            view.setBackgroundColor(Color.BLACK)
                            view.settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                loadsImagesAutomatically = true
                                mediaPlaybackRequiresUserGesture = false
                                javaScriptCanOpenWindowsAutomatically = false
                                setSupportMultipleWindows(true)
                                cacheMode = WebSettings.LOAD_DEFAULT
                            }
                            CookieManager.getInstance().apply {
                                setAcceptCookie(true)
                                setAcceptThirdPartyCookies(view, true)
                            }
                            val userAgent = view.settings.userAgentString.orEmpty()
                            var pageIndex = 0
                            var pageSince = SystemClock.uptimeMillis()
                            var lastTapAt = 0L
                            var lastTapStep = -1
                            var stepAttempts = 0
                            var seenVipControl = false
                            val claimed = AtomicBoolean(false)
                            val vipActivated = AtomicBoolean(false)
                            // Never return a manifest for episode 1 when episode 2 was requested.
                            val episodeConfirmed = AtomicBoolean(request.type == "movie")
                            val firstManifest = AtomicReference<Media?>(null)
                            val masterManifest = AtomicReference<Media?>(null)
                            var selectionScheduled = false

                            fun describeStep(step: Int): String = when (step) {
                                0 -> "Lecteur VIP"
                                1 -> "Voir une publicité / Clique pour le lien"
                                2 -> "Lancer la vidéo / Clique pour le lien"
                                else -> "Sélection de l’épisode ${request.episode}"
                            }

                            fun makeMedia(req: WebResourceRequest): Media {
                                val url = req.url.toString()
                                val webHeaders = req.requestHeaders
                                fun capturedHeader(name: String): String? = webHeaders.entries
                                    .firstOrNull { it.key.equals(name, true) }
                                    ?.value?.takeIf { it.isNotBlank() }
                                val headers = linkedMapOf("User-Agent" to userAgent)
                                capturedHeader("Referer")?.let { headers["Referer"] = it }
                                capturedHeader("Origin")?.let { headers["Origin"] = it }
                                CookieManager.getInstance().getCookie(url)
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { headers["Cookie"] = it }
                                // The iframe's referrerPolicy is often no-referrer.
                                // Never invent a Referer/Origin that the browser did not send.
                                return Media(url, headers["Referer"].orEmpty(), headers)
                            }

                            view.webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?, request: WebResourceRequest?,
                                ): Boolean {
                                    val scheme = request?.url?.scheme?.lowercase()
                                    return scheme != "https" && scheme != "http"
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?, request: WebResourceRequest?,
                                ): android.webkit.WebResourceResponse? {
                                    if (request != null && vipActivated.get() && episodeConfirmed.get()) {
                                        val uri = request.url
                                        val path = uri.path.orEmpty().lowercase()
                                        if (isManifest(uri.toString())) {
                                            // Snapshot the request on its callback thread. No WebResourceRequest
                                            // is retained across threads (it may be reused by WebView).
                                            val media = makeMedia(request)
                                            firstManifest.compareAndSet(null, media)
                                            if (path.endsWith("master.m3u8")) masterManifest.compareAndSet(null, media)
                                            handler.post {
                                                if (!selectionScheduled) {
                                                    selectionScheduled = true
                                                    // Give the browser time to request a media segment.
                                                    handler.postDelayed({
                                                        val selected = masterManifest.get() ?: firstManifest.get()
                                                        if (!ended.get() && selected != null && claimed.compareAndSet(false, true)) {
                                                            Log.i(TAG, "HLS VIP détecté, transfert au lecteur natif")
                                                            finish(selected)
                                                        }
                                                    }, 7_000L)
                                                }
                                            }
                                        } else if (firstManifest.get() != null &&
                                            (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac"))) {
                                            val selected = masterManifest.get() ?: firstManifest.get()
                                            if (selected != null && claimed.compareAndSet(false, true)) {
                                                handler.post {
                                                    if (!ended.get()) {
                                                        Log.i(TAG, "HLS VIP et segments détectés hôte=${uri.host}")
                                                        finish(selected)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    // Passive observation: WebView performs the original request.
                                    return null
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    Log.i(TAG, "Page VIP chargée host=${runCatching { Uri.parse(url).host }.getOrNull()}")
                                }
                            }
                            view.webChromeClient = object : WebChromeClient() {
                                override fun onCreateWindow(
                                    view: WebView?, isDialog: Boolean,
                                    isUserGesture: Boolean, resultMsg: Message?,
                                ): Boolean {
                                    // Do not navigate away from the real VIP player
                                    // when an unrelated pop-up window is requested.
                                    return false
                                }
                            }
                            root.addView(bar)
                            root.addView(view, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                            ))
                            dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
                                setContentView(root)
                                setCancelable(true)
                                setOnCancelListener { finish(null) }
                                show()
                            }

                            // WebView.evaluateJavascript runs only in the main document.
                            // Cross-origin/sandboxed player media is captured by
                            // shouldInterceptRequest above (which sees subframes).
                            val script = """
                                (function(){
                                  const normalize = s => String(s || '').normalize('NFD')
                                    .replace(/[\u0300-\u036f]/g, '').toLowerCase().trim()
                                    .replace(/\s+/g,' ');
                                  const buttons = [...document.querySelectorAll(
                                    'button,[role="button"],a,input[type="button"],input[type="submit"]')];
                                  const visible = e => {
                                    const r=e.getBoundingClientRect();
                                    const st=getComputedStyle(e);
                                    return r.width>4 && r.height>4 && st.display!=='none' &&
                                        st.visibility!=='hidden' && !e.disabled &&
                                        e.getAttribute('aria-disabled')!=='true';
                                  };
                                  const expectedEpisode = ${request.episode ?: 0};
                                  const expectedSeason = ${request.season ?: 0};
                                  // Site episodes are buttons like "E02 E02 VIP Épisode 2";
                                  // the selected button includes "EN LECTURE".
                                  // Do not assume ?epi=2 changes the player: it doesn't.
                                  const episodeButtons = buttons.map(e=>({e,t:normalize(
                                    e.innerText||e.textContent||e.value||e.getAttribute('aria-label'))}))
                                    .filter(x=>visible(x.e))
                                    .map(x=>({...x,m:x.t.match(/^e\s*0*(\d+)(?=\s|$)/)}))
                                    .filter(x=>x.m);
                                  if (expectedEpisode>0) {
                                    const target=episodeButtons.find(x=>Number(x.m[1])===expectedEpisode);
                                    if (!target) return JSON.stringify({found:false,reason:'episode_missing',
                                      requested:expectedEpisode,season:expectedSeason,
                                      listed:episodeButtons.slice(0,40).map(x=>Number(x.m[1]))});
                                    const active=/\ben lecture\b/.test(target.t)||
                                      target.e.getAttribute('aria-current')==='true'||
                                      target.e.getAttribute('aria-selected')==='true'||
                                      target.e.getAttribute('data-state')==='active';
                                    if (!active) {
                                      const r=target.e.getBoundingClientRect();
                                      if (r.bottom<0 || r.top>window.innerHeight) {
                                        target.e.scrollIntoView({block:'center',behavior:'instant'});
                                        return JSON.stringify({found:true,step:-1,reason:'scroll_episode'});
                                      }
                                      return JSON.stringify({found:true,step:3,
                                        requested:expectedEpisode,season:expectedSeason,
                                        x:r.left+r.width/2,y:r.top+r.height/2,
                                        vw:window.innerWidth,vh:window.innerHeight});
                                    }
                                  }
                                  const patterns = [
                                    /^(lecteur vip|vip)$/,
                                    /^(voir une publicite|clique pour le lien|continuer pour le lien)$/,
                                    /^(lancer la video|clique pour le lien|regarder la video)$/
                                  ];
                                  const candidates = buttons.map(e=>({e,t:normalize(
                                    e.innerText||e.textContent||e.value||e.getAttribute('aria-label'))}))
                                    .filter(x=>visible(x.e));
                                  let found=null;
                                  // Last step has priority only when its distinctive label is present.
                                  found=candidates.find(x=>/^(lancer la video|regarder la video)$/.test(x.t));
                                  let stage=2;
                                  if(!found){found=candidates.find(x=>/^(voir une publicite|continuer pour le lien)$/.test(x.t));stage=1;}
                                  if(!found){found=candidates.find(x=>patterns[0].test(x.t));stage=0;}
                                  if(!found){found=candidates.find(x=>x.t==='clique pour le lien');stage=1;}
                                  if(!found)return JSON.stringify({found:false,vip:candidates.some(x=>x.t.includes('vip'))});
                                  const r=found.e.getBoundingClientRect();
                                  if (r.bottom<0 || r.top>window.innerHeight) {
                                    found.e.scrollIntoView({block:'center',behavior:'instant'});
                                    return JSON.stringify({found:true,step:-1});
                                  }
                                  return JSON.stringify({found:true,step:stage,
                                    episodeReady:expectedEpisode>0,
                                    requested:expectedEpisode,
                                    x:r.left+r.width/2,y:r.top+r.height/2,
                                    vw:window.innerWidth,vh:window.innerHeight});
                                })();
                            """.trimIndent()

                            fun startPage() {
                                if (pageIndex >= pages.size || ended.get()) return
                                seenVipControl = false
                                vipActivated.set(false)
                                episodeConfirmed.set(request.type == "movie")
                                firstManifest.set(null)
                                masterManifest.set(null)
                                selectionScheduled = false
                                claimed.set(false)
                                lastTapStep = -1
                                stepAttempts = 0
                                pageSince = SystemClock.uptimeMillis()
                                lastTapAt = 0L
                                info.text = "Frembed VIP · recherche du lecteur (${pageIndex + 1}/${pages.size})"
                                view.loadUrl(pages[pageIndex])
                            }

                            fun dispatchTap(x: Float, y: Float) {
                                val now = SystemClock.uptimeMillis()
                                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                                val up = MotionEvent.obtain(now, now + 90, MotionEvent.ACTION_UP, x, y, 0)
                                try {
                                    view.dispatchTouchEvent(down)
                                    view.dispatchTouchEvent(up)
                                } finally {
                                    down.recycle()
                                    up.recycle()
                                }
                            }

                            val polling = object : Runnable {
                                override fun run() {
                                    if (ended.get()) return
                                    val now = SystemClock.uptimeMillis()
                                    view.evaluateJavascript(script) { result ->
                                        if (ended.get()) return@evaluateJavascript
                                        val json = runCatching {
                                            JSONObject(JSONTokener(result).nextValue() as String)
                                        }.getOrNull()
                                        if (json?.optBoolean("found") == true) {
                                            val step = json.optInt("step", -1)
                                            if (json.optBoolean("episodeReady") && !episodeConfirmed.getAndSet(true)) {
                                                Log.i(TAG, "Épisode VIP sélectionné : saison=${request.season} épisode=${request.episode}")
                                            }
                                            // Selecting a numbered episode must happen before any VIP click.
                                            if (step == 3) episodeConfirmed.set(false)
                                            if (step != 3 && step >= 0) seenVipControl = true
                                            if (step in 0..3) {
                                                // Avoid repeated ad clicks / duplicate navigations.
                                                if (step != lastTapStep) stepAttempts = 0
                                                val delay = if (step == lastTapStep) 12_000L else 1_000L
                                                if (stepAttempts < 2 && now - lastTapAt > delay) {
                                                    val vw = json.optDouble("vw", 0.0)
                                                    val vh = json.optDouble("vh", 0.0)
                                                    if (vw > 0 && vh > 0 && view.width > 0 && view.height > 0) {
                                                        val x = (json.getDouble("x") * view.width / vw).toFloat()
                                                        val y = (json.getDouble("y") * view.height / vh).toFloat()
                                                        if (x >= 0 && y >= 0 && x < view.width && y < view.height) {
                                                            lastTapAt = now
                                                            lastTapStep = step
                                                            if (step == 0) vipActivated.set(true)
                                                            stepAttempts++
                                                            info.text = "Frembed VIP · ${describeStep(step)}"
                                                            Log.i(TAG, "Clic natif VIP étape=$step essai=$stepAttempts")
                                                            dispatchTap(x, y)
                                                        }
                                                    }
                                                }
                                            }
                                        } else if (!seenVipControl && now - pageSince > 13_000L && pageIndex + 1 < pages.size) {
                                            pageIndex++
                                            startPage()
                                        }
                                        // A missing/unselectable episode must not fall through to episode 1.
                                        if (!ended.get() && request.type == "tv" &&
                                            !episodeConfirmed.get() && now - pageSince > 28_000L) {
                                            if (pageIndex + 1 < pages.size) {
                                                pageIndex++
                                                startPage()
                                            } else {
                                                Log.w(TAG, "Épisode VIP ${request.season}x${request.episode} introuvable ou non sélectionnable")
                                                finish(null)
                                            }
                                        }
                                    }
                                    handler.postDelayed(this, POLL_MS)
                                }
                            }
                            poll = polling
                            startPage()
                            handler.postDelayed(polling, 1_000L)
                        } catch (error: Exception) {
                            Log.e(TAG, "Impossible de lancer le navigateur VIP", error)
                            finish(null)
                        }
                    }
                }
            }
        }
}
