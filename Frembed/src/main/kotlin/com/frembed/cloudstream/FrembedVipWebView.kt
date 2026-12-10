package com.frembed.cloudstream

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
 * An attached, invisible WebView, based on the verified v51 VIP click flow.
 * It stays below CloudStream's actual player/content hierarchy rather than
 * opening a Dialog. It visits the title page, performs the original click
 * handlers, and observes HLS requests made by the embedded player.
 * It does not construct signed URLs, skip timers or replay advertising calls.
 */
internal object FrembedVipWebView {
    private const val TAG = "FrembedVIP"
    private const val TIMEOUT_MS = 110_000L
    // Short UI polling while the temporary WebView is active. The website still
    // controls when each button becomes available; no server waits are skipped.
    // Check at 50 ms intervals so short click/retry delays can actually apply.
    private const val POLL_MS = 50L
    private const val FIRST_POLL_MS = 50L
    // Different button: 5 ms after previous tap. Same button: retry after 250 ms.
    private const val NEW_CONTROL_DELAY_MS = 5L
    private const val RETRY_EPISODE_MS = 250L
    private const val RETRY_VIP_MS = 250L
    private const val MANIFEST_CONFIRM_MS = 2_000L

    // Fallback for WebView implementations without the native per-WebView mute API.
    // Installed before loading when DOCUMENT_START_SCRIPT is supported, including
    // in child frames. No app-wide stream volume or CloudStream player audio change.
    private val muteMediaScript = """
        (() => {
          if (window.__frembedVipSilentInstalled) return;
          window.__frembedVipSilentInstalled = true;
          const mute = element => {
            try {
              if (!element.muted) element.muted = true;
              if (element.volume !== 0) element.volume = 0;
              if (!element.defaultMuted) element.defaultMuted = true;
            } catch (_) {}
          };
          const scan = root => {
            try {
              if (root instanceof HTMLMediaElement) mute(root);
              if (root.querySelectorAll) root.querySelectorAll('video,audio').forEach(mute);
            } catch (_) {}
          };
          document.addEventListener('play', event => {
            if (event.target instanceof HTMLMediaElement) mute(event.target);
          }, true);
          document.addEventListener('volumechange', event => {
            if (event.target instanceof HTMLMediaElement) mute(event.target);
          }, true);
          const watch = () => {
            scan(document);
            if (!document.documentElement) return;
            new MutationObserver(changes => {
              for (const change of changes) {
                if (change.type === 'attributes') scan(change.target);
                for (const node of change.addedNodes) scan(node);
              }
            }).observe(document.documentElement, {
              subtree: true, childList: true, attributes: true,
              attributeFilter: ['src', 'autoplay', 'muted']
            });
            // Some players explicitly unmute after each ad/player transition.
            setInterval(() => scan(document), 250);
          };
          if (document.readyState === 'loading')
            document.addEventListener('DOMContentLoaded', watch, { once: true });
          else watch();
        })();
    """.trimIndent()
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
        val type: ExtractorLinkType = ExtractorLinkType.M3U8,
    )

    /**
     * The browser has a normal viewport for rendering/JavaScript, but it is
     * never an input target for the user. Touch events generated by our own
     * episode/VIP automation are dispatched explicitly via a separate method.
     * This avoids a transparent WebView consuming taps intended for CloudStream.
     */
    private class InputIsolatedWebView(context: Context) : WebView(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = false
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = false
        override fun dispatchHoverEvent(event: MotionEvent): Boolean = false
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = false
        override fun onCheckIsTextEditor(): Boolean = false

        fun dispatchAutomationTouchEvent(event: MotionEvent): Boolean =
            super.dispatchTouchEvent(event)
    }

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

    private fun isMediaUrl(uri: Uri): Boolean {
        val url = uri.toString()
        return (uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank() &&
            uri.userInfo == null && !url.contains("test-video", true) && !url.contains("test_video", true)
    }

    private fun playableType(path: String): ExtractorLinkType? {
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".webm") -> ExtractorLinkType.VIDEO
            else -> null
        }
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
                        var browser: WebView? = null
                        var poll: Runnable? = null
                        // Do not install a Dialog, overlay, or a separately focusable window.
                        // A full-size but transparent WebView is attached behind the actual
                        // CloudStream content so the site still has a nonzero viewport.
                        fun disposeBrowser() {
                            poll?.let(handler::removeCallbacks)
                            val oldView = browser
                            browser = null
                            runCatching {
                                if (oldView != null) {
                                    oldView.stopLoading()
                                    (oldView.parent as? ViewGroup)?.removeView(oldView)
                                    oldView.removeAllViews()
                                    oldView.destroy()
                                }
                            }.onFailure { Log.w(TAG, "Nettoyage WebView VIP", it) }
                        }

                        fun finish(media: Media?) {
                            if (!ended.compareAndSet(false, true)) return
                            handler.post {
                                disposeBrowser()
                                if (continuation.isActive) continuation.resume(media)
                            }
                        }

                        continuation.invokeOnCancellation {
                            if (ended.compareAndSet(false, true)) {
                                handler.post {
                                    disposeBrowser()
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

                            val parent = activity.findViewById<FrameLayout>(android.R.id.content)
                            if (parent == null || !parent.isAttachedToWindow) {
                                Log.w(TAG, "Conteneur CloudStream non disponible pour le VIP invisible")
                                finish(null)
                                return@suspendCancellableCoroutine
                            }
                            // Used only for internal progress messages. No visible status bar
                            // is ever attached above CloudStream's source selection/player.
                            val info = TextView(activity)
                            val view = InputIsolatedWebView(activity)
                            browser = view
                            view.apply {
                                alpha = 0.0f
                                visibility = View.VISIBLE
                                isFocusable = false
                                isFocusableInTouchMode = false
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                                // Physical input belongs to CloudStream, not this browser.
                                // Automatic clicks bypass these input filters via a private method.
                            }
                            view.settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                loadsImagesAutomatically = true
                                mediaPlaybackRequiresUserGesture = false
                                javaScriptCanOpenWindowsAutomatically = false
                                setSupportMultipleWindows(true)
                                cacheMode = WebSettings.LOAD_DEFAULT
                            }
                            val playerOrigin = mainUrl.trimEnd('/')
                            val playerProbe = vipPlayerProbe(playerOrigin, request)
                            runCatching {
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                    WebViewCompat.addDocumentStartJavaScript(
                                        view, "$playerProbe(window);", setOf(playerOrigin),
                                    )
                                }
                            }.onFailure { Log.w(TAG, "Observation du lecteur VIP après chargement", it) }
                            // Native audio muting is scoped to THIS WebView and covers
                            // subframes / WebAudio too. Apply it before any title loads.
                            // Falling back to JS does not alter STREAM_MUSIC volume or
                            // the CloudStream player's sound.
                            val nativeAudioMuted = runCatching {
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                                    WebViewCompat.setAudioMuted(view, true)
                                    WebViewCompat.isAudioMuted(view)
                                } else false
                            }.onFailure { Log.w(TAG, "Coupure audio native VIP indisponible", it) }
                                .getOrDefault(false)
                            var silentDocumentStart = false
                            if (!nativeAudioMuted) {
                                silentDocumentStart = runCatching {
                                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                        WebViewCompat.addDocumentStartJavaScript(
                                            view, muteMediaScript, setOf("*"))
                                        true
                                    } else false
                                }.onFailure { Log.w(TAG, "Injection audio silencieux précoce impossible", it) }
                                    .getOrDefault(false)
                                Log.w(TAG, if (silentDocumentStart)
                                    "VIP silencieux par JavaScript document-start (mute natif non disponible)"
                                else "VIP: mute natif et document-start indisponibles, injection JS après chargement")
                            } else {
                                Log.i(TAG, "WebView VIP: audio coupé nativement et vérifié")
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
                            var lastTapControlId = ""
                            var stepAttempts = 0
                            // Progress is monotonic within a title page: VIP -> link -> play -> HLS.
                            // Once episode selection is confirmed, do not reselect it just because
                            // its button disappears when React switches into the player view.
                            // vipPhase is the NEXT REQUIRED action, never an inferred later UI.
                            // awaitingPhase is set only when that action was actually clicked.
                            // The phase changes only when the following UI is observed.
                            var vipPhase = 0
                            var awaitingPhase = -1
                            var phaseAttemptCount = 0
                            // Snapshot of the following control before a click. A button already
                            // present before the click is not proof that this click succeeded.
                            var pendingNextSignature = ""
                            var episodeLocked = request.type == "movie"
                            var previousLinkControlId = ""
                            var seenVipControl = false
                            var episodeExpansionActive = false
                            var pollInFlight = false
                            var pollStartedAt = 0L
                            val vipActivated = AtomicBoolean(false)
                            // Accept media from the second confirmed VIP step onward.
                            // Some titles begin playback before a final play button appears.
                            val linkStepClicked = AtomicBoolean(false)
                            // Never return a manifest for episode 1 when episode 2 was requested.
                            val episodeConfirmed = AtomicBoolean(request.type == "movie")
                            val firstManifest = AtomicReference<Media?>(null)
                            val masterManifest = AtomicReference<Media?>(null)
                            // An episode is valid only when both the season and episode
                            // are selected, and the actual player iframe confirms sa/ep.
                            val iframeConfirmed = AtomicBoolean(request.type == "movie")
                            val firstManifestAt = AtomicLong(0L)
                            val segmentObserved = AtomicBoolean(false)
                            var lastIframeMismatch = ""
                            var loggedPlaying = false
                            // shouldInterceptRequest runs off the UI thread. Keep only the
                            // header values needed for a URL identified by the playing frame.
                            val observedGets = Collections.synchronizedMap(
                                object : LinkedHashMap<String, Map<String, String>>() {
                                    override fun removeEldestEntry(
                                        eldest: MutableMap.MutableEntry<String, Map<String, String>>,
                                    ): Boolean = size > 160
                                }
                            )

                            fun describeStep(step: Int): String = when (step) {
                                0 -> "Lecteur VIP"
                                1 -> "Voir une publicité / Clique pour le lien"
                                2 -> "Lancer la vidéo / Clique pour le lien"
                                3 -> "Sélection de l’épisode ${request.episode}"
                                4 -> "Sélection de la saison ${request.season}"
                                5 -> "Ouverture du sélecteur de saison"
                                6 -> "Affichage des épisodes"
                                else -> "Chargement de la saison"
                            }

                            fun makeMedia(url: String, type: ExtractorLinkType, webHeaders: Map<String, String>?): Media {
                                val headers = linkedMapOf("User-Agent" to userAgent)
                                if (webHeaders != null) {
                                    for (name in listOf("Referer", "Origin")) {
                                        webHeaders.entries.firstOrNull { it.key.equals(name, true) }
                                            ?.value?.takeIf { it.isNotBlank() }?.let { headers[name] = it }
                                    }
                                    CookieManager.getInstance().getCookie(url)
                                        ?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
                                }
                                return Media(url, headers["Referer"].orEmpty(), headers, type)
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
                                    if (!ended.get() && request != null && request.method == "GET" && episodeConfirmed.get()) {
                                        val uri = request.url
                                        val url = uri.toString()
                                        if (!isMediaUrl(uri)) return null
                                        val path = uri.path.orEmpty().lowercase()
                                        val webHeaders = request.requestHeaders
                                        val playbackHeaders = webHeaders.filterKeys {
                                            it.equals("Referer", true) || it.equals("Origin", true)
                                        }
                                        observedGets[url] = playbackHeaders
                                        if (!vipActivated.get() || !linkStepClicked.get()) return null
                                        val type = playableType(path)
                                        if (type != null) {
                                            // The player can use MP4/DASH, not just HLS. All media
                                            // requests are observed in subframes as well as the page.
                                            val media = makeMedia(url, type, playbackHeaders)
                                            firstManifest.compareAndSet(null, media)
                                            if (path.endsWith("master.m3u8")) {
                                                masterManifest.compareAndSet(null, media)
                                            }
                                            firstManifestAt.compareAndSet(0L, SystemClock.uptimeMillis())
                                            if (type == ExtractorLinkType.VIDEO &&
                                                webHeaders.keys.any { it.equals("Range", true) }) {
                                                segmentObserved.set(true)
                                            }
                                            Log.i(TAG, "Média VIP observé type=$type host=${uri.host}")
                                            // A request alone never skips season/episode verification.
                                        } else if (firstManifest.get() != null &&
                                            (path.endsWith(".ts") || path.endsWith(".m4s") ||
                                                path.endsWith(".aac") || path.endsWith(".mp4"))) {
                                            segmentObserved.set(true)
                                        }
                                    }
                                    // Passive observation: WebView performs the original request.
                                    return null
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    // On legacy WebView without native mute, reinforce the
                                    // HTML media fallback after each navigation as well.
                                    if (!nativeAudioMuted) {
                                        view?.evaluateJavascript(muteMediaScript, null)
                                    }
                                    Log.i(TAG, "Page VIP chargée host=${runCatching { Uri.parse(url).host }.getOrNull()}")
                                    // Do not wait for the next periodic tick after navigation.
                                    // The first page may finish before the poller is installed.
                                    handler.post {
                                        if (!ended.get()) poll?.let { current ->
                                            handler.removeCallbacks(current)
                                            handler.post(current)
                                        }
                                    }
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
                            // Insert at index 0: the existing app views, buttons and
                            // foreground player remain ABOVE the transparent WebView.
                            // Do not use GONE/INVISIBLE or 1x1: WebView needs layout,
                            // scripting and an actual viewport for the original clicker.
                            parent.addView(view, 0, FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ))
                            Log.i(TAG, "WebView VIP attachée en arrière-plan, alpha=0.0")

                            val script = """
                                (function(){
                                  const normalize = s => String(s || '').normalize('NFD')
                                    .replace(/[\u0300-\u036f]/g,'').toLowerCase().trim().replace(/\s+/g,' ');
                                  const label = e => normalize(e.innerText || e.textContent || e.value || e.getAttribute('aria-label') || '');
                                  const visible = e => {
                                    const r=e.getBoundingClientRect(), st=getComputedStyle(e);
                                    return r.width>4 && r.height>4 && st.display!=='none' &&
                                      st.visibility!=='hidden' && !e.disabled && e.getAttribute('aria-disabled')!=='true';
                                  };
                                  const active = e => e.getAttribute('aria-current')==='true' ||
                                    e.getAttribute('aria-selected')==='true' || e.getAttribute('aria-pressed')==='true' ||
                                    e.getAttribute('data-state')==='active' || e.getAttribute('data-state')==='checked' ||
                                    e.getAttribute('data-selected')==='true' ||
                                    e.classList.contains('active') || e.classList.contains('selected');
                                  const expectedSeason = ${request.season ?: 0}, expectedEpisode = ${request.episode ?: 0}, expectedTmdb = ${request.tmdbId};
                                  const phase = Math.max(0, Number(window.__frembedVipPhase) || 0), awaiting = Number(window.__frembedVipAwaiting), previouslyVerified = window.__frembedVipEpisodeLocked===true;
                                  const previousLinkId = String(window.__frembedVipPreviousLinkId || '');
                                  const allButtons = [...document.querySelectorAll(
                                    'button,[role="button"],[role="tab"],[role="option"],a,input[type="button"],input[type="submit"],[role="combobox"]')];
                                  const buttons = allButtons.filter(visible);
                                  const ids = window.__frembedVipIds || (window.__frembedVipIds = new WeakMap());
                                  const controlId = e => {
                                    if (!ids.has(e)) {
                                      window.__frembedVipNextId = (window.__frembedVipNextId || 0)+1;
                                      ids.set(e,String(window.__frembedVipNextId));
                                    }
                                    return ids.get(e);
                                  };
                                  const iframeStates = [...document.querySelectorAll('iframe[src]')].map(e=>{
                                    try {
                                      const u = new URL(e.getAttribute('src'),location.href);
                                      if(!u.searchParams.has('sa') || !u.searchParams.has('ep'))return null;
                                      return {season:Number(u.searchParams.get('sa')),episode:Number(u.searchParams.get('ep')),
                                        tmdb:Number(u.searchParams.get('tmdb'))};
                                    } catch(_) { return null; }
                                  }).filter(Boolean);
                                  const iframeState = expectedEpisode<=0 ? 'movie' :
                                    iframeStates.length && iframeStates.every(s=>s.season===expectedSeason &&
                                      s.episode===expectedEpisode && s.tmdb===expectedTmdb) ? 'match' :
                                    iframeStates.length ? 'mismatch' : 'none';
                                  // The actual player title (S01 · E03) is stronger evidence than a previously
                                  // selected card. Never allow a stale "episodeLocked" flag to hide a mismatch.
                                  const playerBadges = [...document.querySelectorAll('span,small,strong,p,div')]
                                    .map(e=>({e,t:normalize(e.textContent)}))
                                    // Avoid repeated layout calculations on large React containers.
                                    .filter(x=>x.t.length<=32 && /^s\s*0*\d+\s*[·:|\/\-]\s*e\s*0*\d+$/i.test(x.t))
                                    .filter(x=>visible(x.e))
                                    .map(x=>x.t.match(/^s\s*0*(\d+)\s*[·:|\/\-]\s*e\s*0*(\d+)$/i))
                                    .filter(Boolean).map(m=>({season:Number(m[1]),episode:Number(m[2])}));
                                  const playerBadge=playerBadges.length ? playerBadges[playerBadges.length-1] : null;
                                  const seasonNumber=t=>{const m=t.match(/^saison\s*0*(\d+)(?:\b|$)/);return m?Number(m[1]):null;};
                                  const seasonControls=buttons.filter(e=>label(e).length<65 && seasonNumber(label(e))!==null);
                                  const selectedSeason=seasonControls.find(active);
                                  const selectedSeasonNum=selectedSeason ? seasonNumber(label(selectedSeason)) : null;
                                  const episodeControls=buttons.map(e=>({e,t:label(e)}))
                                    .map(x=>({...x,m:x.t.match(/^e\s*0*(\d+)(?=\s|$)/)})).filter(x=>x.m);
                                  const selectedEpisodes=episodeControls.filter(x=>/\ben lecture\b/.test(x.t)||active(x.e));
                                  const selectedEpisodeNum=selectedEpisodes.length ? Number(selectedEpisodes[0].m[1]) : null;
                                  const targetEpisode = episodeControls.find(x=>Number(x.m[1])===expectedEpisode);
                                  const mismatch = expectedEpisode>0 && (
                                    (playerBadge && (playerBadge.season!==expectedSeason || playerBadge.episode!==expectedEpisode)) ||
                                    (selectedEpisodeNum!==null && selectedEpisodeNum!==expectedEpisode) ||
                                    (selectedSeasonNum!==null && selectedSeasonNum!==expectedSeason) ||
                                    iframeState==='mismatch');
                                  let selectionConfirmed=expectedEpisode<=0;
                                  const details = {iframeState,playingEpisode: playerBadge?.episode??selectedEpisodeNum,
                                    playingSeason:playerBadge?.season??selectedSeasonNum, mismatched:Boolean(mismatch)};
                                  const inspect = $playerProbe;
                                  const playback = () => {
                                    if (!((phase===1 && awaiting===1) || phase===2)) return null;
                                    const here = inspect(window);
                                    if (here) return here;
                                    for (const frame of document.querySelectorAll('iframe[src]')) {
                                      const state = inspect(frame.contentWindow);
                                      if (state) return state;
                                    }
                                    return null;
                                  };
                                  const reply=x=>JSON.stringify({...details,episodeReady:selectionConfirmed,player:playback(),...x});
                                  const preciseClick=(e,step,reason)=>{
                                    const key=String(step)+':'+expectedSeason+':'+expectedEpisode;
                                    const attempts=window.__frembedVipClicks||(window.__frembedVipClicks=Object.create(null));
                                    const state=attempts[key]||(attempts[key]={last:0,count:0});
                                    const now=Date.now();
                                    if(state.last && now-state.last < 250) return reply({found:false,step:-5,reason:'selection_pending',domStep:step});
                                    state.last=now;state.count++;
                                    try { e.click(); return reply({found:true,step:-3,reason,domStep:step,attempt:state.count}); }
                                    catch(_){return reply({found:false,reason:'selection_click_failed',domStep:step});}
                                  };
                                  const coords=(e,step,extra={})=>{
                                    const r=e.getBoundingClientRect();
                                    if(r.bottom<0 || r.top>window.innerHeight) {
                                      e.scrollIntoView({block:'center',behavior:'instant'});
                                      return reply({found:false,reason:'scroll_to_control',step:-1});
                                    }
                                    return reply({found:true,step,controlId:controlId(e),
                                      x:r.left+r.width/2,y:r.top+r.height/2,
                                      vw:window.innerWidth,vh:window.innerHeight,...extra});
                                  };
                                  if(expectedEpisode>0) {
                                    // During initial selection we require current evidence, not historical state.
                                    // Once VIP has been entered, missing badges are acceptable; conflicting
                                    // badges, tabs, cards or iframes always terminate the session.
                                    if (phase>0 && mismatch)
                                      return reply({found:false,reason:'selection_lost_after_vip',integrityFailure:true});
                                    if(phase===0) {
                                      const seasonSelect=[...document.querySelectorAll('select')].find(e=>
                                        [...e.options].some(o=>seasonNumber(normalize(o.textContent))===expectedSeason));
                                      let seasonReady=false;
                                      if(seasonSelect) {
                                        const opt=[...seasonSelect.options].find(o=>seasonNumber(normalize(o.textContent))===expectedSeason);
                                        if(seasonSelect.value!==opt.value){
                                          seasonSelect.value=opt.value;
                                          seasonSelect.dispatchEvent(new Event('input',{bubbles:true}));
                                          seasonSelect.dispatchEvent(new Event('change',{bubbles:true}));
                                          return reply({found:false,reason:'select_season',step:-2});
                                        }
                                        seasonReady=true;
                                      } else if (playerBadge && playerBadge.season===expectedSeason) {
                                        seasonReady=true;
                                      } else if (selectedSeasonNum!==null) {
                                        seasonReady=selectedSeasonNum===expectedSeason;
                                      } else if (expectedSeason===1 && seasonControls.length===0) {
                                        seasonReady=true; // No other season evidence; episode must still be verified.
                                      }
                                      if(!seasonReady){
                                        const target=seasonControls.find(e=>seasonNumber(label(e))===expectedSeason);
                                        if(target) return preciseClick(target,4,'select_season');
                                        const menu=buttons.find(e=>e.getAttribute('role')==='combobox' || e.getAttribute('aria-haspopup')==='listbox');
                                        if(menu) return preciseClick(menu,5,'open_season_selector');
                                        return reply({found:false,reason:'season_not_confirmed'});
                                      }
                                      if(!targetEpisode) {
                                        // The season page can render a short list before the user
                                        // expands the cards. Never assume a fixed episode count.
                                        // Keep this state scoped to this title/season/episode.
                                        const expansionKey=expectedTmdb+':'+expectedSeason+':'+expectedEpisode;
                                        let state=window.__frembedVipExpand;
                                        if(!state || state.key!==expansionKey){
                                          state={key:expansionKey,last:0,attempts:0,
                                            baseline:episodeControls.length,requested:false,opened:false};
                                          window.__frembedVipExpand=state;
                                        }
                                        const expandPattern=/^(?:voir|afficher|montrer|deplier)\s+(?:(?:tous?\s+)?(?:les?\s+)?(?:\d+\s+)?episodes?|(?:plus|davantage)\s+d[' ]?episodes?)\b/;
                                        const collapsePattern=/^(?:voir\s+moins|afficher\s+moins|montrer\s+moins|replier|reduire|masquer|cacher)(?:\s+(?:les?|des?|d[' ]?)?episodes?)?\b/;
                                        const expander=buttons.find(e=>expandPattern.test(label(e)));
                                        const collapseControl=buttons.find(e=>collapsePattern.test(label(e)));
                                        const attr=e=>e&&(
                                          e.getAttribute('aria-expanded')==='true'||
                                          e.getAttribute('data-state')==='open'||
                                          e.getAttribute('data-state')==='expanded');
                                        const openedByCount=state.requested && state.baseline>0 &&
                                          episodeControls.length>state.baseline;
                                        // Positive evidence that the list is already open takes
                                        // precedence over a stale "Voir les ..." label.
                                        if(collapseControl || attr(expander) || openedByCount){
                                          state.opened=true;
                                          return reply({found:false,reason:'episode_list_open',
                                            requested:expectedEpisode,attempts:state.attempts,
                                            visibleEpisodes:episodeControls.length});
                                        }
                                        const now=Date.now();
                                        // If the opener disappears, the state is ambiguous; never
                                        // click a collapse control or guess another target.
                                        if(!expander){
                                          return reply({found:false,reason:'episode_list_state_unknown',
                                            requested:expectedEpisode,attempts:state.attempts});
                                        }
                                        // A clearly collapsed control can supersede an earlier
                                        // open state if React rebuilt the list in closed form.
                                        const explicitlyClosed=expander.getAttribute('aria-expanded')==='false' ||
                                          expander.getAttribute('data-state')==='closed';
                                        const definitelyClosed=explicitlyClosed ||
                                          (!state.opened && expandPattern.test(label(expander)) &&
                                            (!state.baseline || episodeControls.length<=state.baseline));
                                        // Once an open list was observed, a momentarily missing
                                        // group of cards is NOT proof it closed. Require an explicit
                                        // closed attribute before clicking a possible toggle again.
                                        if(!definitelyClosed){
                                          return reply({found:false,reason:'episode_list_state_unknown',
                                            requested:expectedEpisode,attempts:state.attempts});
                                        }
                                        // Wait 500 ms after each attempt so React can render. No
                                        // arbitrary cap: keep retrying while confirmed closed,
                                        // until the surrounding WebView's global timeout/cancel.
                                        if(state.last && now-state.last<500){
                                          return reply({found:false,reason:'episode_list_expanding',
                                            requested:expectedEpisode,attempts:state.attempts});
                                        }
                                        state.opened=false;
                                        const outcome=JSON.parse(preciseClick(expander,6,'expand_episode_list'));
                                        if(outcome.step===-3){state.last=now;state.attempts++;state.requested=true;}
                                        return JSON.stringify({...outcome,expandAttempts:state.attempts});
                                      }
                                      const episodeReady = selectedEpisodes.length===1 && selectedEpisodeNum===expectedEpisode &&
                                        (!playerBadge || (playerBadge.season===expectedSeason && playerBadge.episode===expectedEpisode));
                                      if(!episodeReady) return preciseClick(targetEpisode.e,3,'select_episode');
                                      // A selected E06 and the matching S01 E06 header are independently
                                      // checked whenever both are available. No latch bypasses this condition.
                                      selectionConfirmed=true;
                                    } else if (!previouslyVerified) {
                                      return reply({found:false,reason:'episode_not_confirmed_before_vip',integrityFailure:true});
                                    } else {
                                      selectionConfirmed=true;
                                    }
                                  }
                                  const candidates=buttons.map(e=>({e,t:label(e)}));
                                  const findVip=()=>candidates.find(x=>/^(lecteur vip|vip)$/.test(x.t)) ||
                                    candidates.find(x=>x.t==='lancer le lecteur vip' ||
                                      normalize(x.e.getAttribute('aria-label'))==='lancer le lecteur vip');
                                  const findInter=()=>candidates.find(x=>x.t==='clique pour le lien' && controlId(x.e)!==previousLinkId) ||
                                    candidates.find(x=>/^(voir une publicite|continuer pour le lien)$/.test(x.t)) ||
                                    candidates.find(x=>x.t==='clique pour le lien');
                                  // Two different "Clique pour le lien" controls are a DOM
                                  // transition, not proof merely because we already clicked.
                                  const findFinal=()=>candidates.find(x=>/^(lancer la video|regarder la video)$/.test(x.t)) ||
                                    (phase===2 || (phase===1 && awaiting===1) ?
                                      candidates.find(x=>x.t==='clique pour le lien' &&
                                        controlId(x.e)!==previousLinkId) : null);
                                  // The next phase must be OBSERVED in the DOM before Kotlin can advance.
                                  // Detecting a later button never authorizes skipping the current stage.
                                  const nextControl = phase===0 ? findInter() : phase===1 ? findFinal() : null;
                                  const nextVisible = Boolean(nextControl);
                                  const nextSignature = nextControl ? controlId(nextControl.e)+':'+nextControl.t : '';
                                  const previousNextSignature = String(window.__frembedVipNextBeforeClick || '');
                                  if(awaiting===phase && nextVisible && nextSignature!==previousNextSignature)
                                    return reply({found:false,reason:'phase_confirmed',nextConfirmed:true,
                                      nextSignature});
                                  if(phase>=3) return reply({found:false,reason:'awaiting_hls'});
                                  const element=phase===0 ? findVip() : phase===1 ? findInter() : findFinal();
                                  if(!element) return reply({found:false,reason:'awaiting_phase_control',phase,nextVisible:false});
                                  return coords(element.e,phase,{reason:'current_phase_only',nextVisible,
                                    nextSignature});
                                })()
                            """.trimIndent()

                            fun startPage() {
                                if (pageIndex >= pages.size || ended.get()) return
                                seenVipControl = false
                                episodeExpansionActive = false
                                vipActivated.set(false)
                                linkStepClicked.set(false)
                                episodeConfirmed.set(request.type == "movie")
                                firstManifest.set(null)
                                masterManifest.set(null)
                                iframeConfirmed.set(request.type == "movie")
                                firstManifestAt.set(0L)
                                segmentObserved.set(false)
                                observedGets.clear()
                                lastIframeMismatch = ""
                                loggedPlaying = false
                                vipPhase = 0
                                awaitingPhase = -1
                                phaseAttemptCount = 0
                                pendingNextSignature = ""
                                episodeLocked = request.type == "movie"
                                previousLinkControlId = ""
                                lastTapStep = -1
                                lastTapControlId = ""
                                stepAttempts = 0
                                pageSince = SystemClock.uptimeMillis()
                                lastTapAt = 0L
                                pollInFlight = false
                                pollStartedAt = 0L
                                info.text = "Frembed VIP · recherche du lecteur (${pageIndex + 1}/${pages.size})"
                                view.loadUrl(pages[pageIndex])
                            }

                            fun dispatchTap(x: Float, y: Float) {
                                val now = SystemClock.uptimeMillis()
                                val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
                                val up = MotionEvent.obtain(now, now + 90, MotionEvent.ACTION_UP, x, y, 0)
                                try {
                                    view.dispatchAutomationTouchEvent(down)
                                    view.dispatchAutomationTouchEvent(up)
                                } finally {
                                    down.recycle()
                                    up.recycle()
                                }
                            }

                            fun maybeFinishPlayback(player: JSONObject?): Boolean {
                                if (ended.get() || !vipActivated.get() || !linkStepClicked.get() ||
                                    !episodeConfirmed.get() || !iframeConfirmed.get()) return false
                                if (player?.optBoolean("playing") == true) {
                                    val url = player.optString("url")
                                    val type = when (player.optString("type")) {
                                        "hls" -> ExtractorLinkType.M3U8
                                        "dash" -> ExtractorLinkType.DASH
                                        "video" -> ExtractorLinkType.VIDEO
                                        else -> null
                                    }
                                    val headers = observedGets[url]
                                    // A readable GET in the playing frame also works when WebView
                                    // omits the native request callback. Timing-only hints require it.
                                    if (type != null && (headers != null || player.optBoolean("fromGet")) &&
                                        isMediaUrl(Uri.parse(url))) {
                                        Log.i(TAG, "Lecture VIP confirmée dans le lecteur TMDB ${request.tmdbId}, type=$type")
                                        finish(makeMedia(url, type, headers))
                                        return true
                                    }
                                    if (!loggedPlaying) {
                                        loggedPlaying = true
                                        Log.i(TAG, "Lecture VIP démarrée pour TMDB ${request.tmdbId}, en attente de la source HTTP")
                                    }
                                }
                                // Keep the network fallback for older embeds. Within the
                                // identified player an MP4 fragment is not a standalone video.
                                if (vipPhase != 2 || (awaitingPhase != 2 && !segmentObserved.get())) return false
                                val selected = masterManifest.get() ?: firstManifest.get() ?: return false
                                if (player != null && selected.type == ExtractorLinkType.VIDEO) return false
                                if (!segmentObserved.get() &&
                                    SystemClock.uptimeMillis() - firstManifestAt.get() < MANIFEST_CONFIRM_MS) return false
                                Log.i(TAG, "Média VIP confirmé par le réseau, type=${selected.type}")
                                finish(selected)
                                return true
                            }

                            val polling = object : Runnable {
                                override fun run() {
                                    if (ended.get()) return
                                    val startedAt = SystemClock.uptimeMillis()
                                    // Never overlap evaluateJavascript callbacks. A WebView DOM
                                    // mutation may be in flight while an earlier scan is pending.
                                    if (pollInFlight && startedAt - pollStartedAt < 1_500L) return
                                    pollInFlight = true
                                    pollStartedAt = startedAt
                                    // Pass the current progression in the SAME JS evaluation as
                                    // the scan, so no asynchronous injected-state race is possible.
                                    val statefulScript = "window.__frembedVipPhase = $vipPhase; " +
                                        "window.__frembedVipAwaiting = $awaitingPhase; " +
                                        "window.__frembedVipEpisodeLocked = $episodeLocked; " +
                                        "window.__frembedVipNextBeforeClick = ${JSONObject.quote(pendingNextSignature)}; " +
                                        "window.__frembedVipPreviousLinkId = '$previousLinkControlId';\n" + script
                                    view.evaluateJavascript(statefulScript) { result ->
                                        if (ended.get()) return@evaluateJavascript
                                        if (pollStartedAt != startedAt) return@evaluateJavascript
                                        pollInFlight = false
                                        val now = SystemClock.uptimeMillis()
                                        val json = runCatching {
                                            JSONObject(JSONTokener(result).nextValue() as String)
                                        }.getOrNull()
                                        if (json == null) {
                                            Log.w(TAG, "Réponse de la vérification DOM illisible: aucune progression")
                                            if (!ended.get()) handler.postDelayed(this, POLL_MS)
                                            return@evaluateJavascript
                                        }
                                        if (request.type == "tv") {
                                            when (json?.optString("iframeState")) {
                                                "match" -> iframeConfirmed.set(true)
                                                "none" -> iframeConfirmed.set(false)
                                                "mismatch" -> {
                                                    iframeConfirmed.set(false)
                                                    val signature = "${request.season}x${request.episode}"
                                                    if (signature != lastIframeMismatch) {
                                                        Log.w(TAG, "Iframe VIP sur un autre épisode : attendu=$signature")
                                                        lastIframeMismatch = signature
                                                    }
                                                    // A media URL observed on a wrong episode must never
                                                    // leak into the final CloudStream link.
                                                    firstManifest.set(null)
                                                    masterManifest.set(null)
                                                    firstManifestAt.set(0L)
                                                    segmentObserved.set(false)
                                                    observedGets.clear()
                                                }
                                            }
                                        }
                                        if (json?.optBoolean("integrityFailure") == true) {
                                            Log.w(TAG, "Sélection perdue après le début du VIP: demandé " +
                                                "S${request.season} E${request.episode}, observé " +
                                                "S${json.optInt("playingSeason", -1)} " +
                                                "E${json.optInt("playingEpisode", -1)}")
                                            finish(null)
                                            return@evaluateJavascript
                                        }
                                        // Never latch episodeReady from a prior scan. The DOM is
                                        // explicitly verified BEFORE allowing any VIP stage.
                                        if (vipPhase == 0 && request.type == "tv") {
                                            val ready = json?.optBoolean("episodeReady") == true &&
                                                json.optBoolean("mismatched") == false
                                            if (ready && !episodeLocked) {
                                                episodeLocked = true
                                                episodeConfirmed.set(true)
                                                Log.i(TAG, "Sélection HTML confirmée : " +
                                                    "S${request.season} E${request.episode}")
                                            } else if (!ready) {
                                                episodeLocked = false
                                                episodeConfirmed.set(false)
                                                vipActivated.set(false)
                                                firstManifest.set(null)
                                                masterManifest.set(null)
                                                firstManifestAt.set(0L)
                                                segmentObserved.set(false)
                                                observedGets.clear()
                                            }
                                        }
                                        if (json?.optBoolean("found") == true) seenVipControl = true
                                        if (json?.optBoolean("found") == true &&
                                            json.optInt("step", -1) == -3) {
                                            val target = json.optInt("domStep", -1)
                                            info.text = "Frembed VIP · ${describeStep(target)}"
                                            Log.i(TAG, "Sélection DOM demandée : étape $target " +
                                                "S${request.season} E${request.episode}, " +
                                                "actuel E${json.optInt("playingEpisode", -1)}")
                                        }
                                        val player = json.optJSONObject("player")
                                        if (maybeFinishPlayback(player)) return@evaluateJavascript
                                        val nextConfirmed = json.optBoolean("nextConfirmed")
                                        if (nextConfirmed && awaitingPhase == vipPhase && vipPhase in 0..1 &&
                                            episodeLocked && episodeConfirmed.get()) {
                                            val done = vipPhase
                                            vipPhase += 1
                                            awaitingPhase = -1
                                            phaseAttemptCount = 0
                                            pendingNextSignature = ""
                                            lastTapControlId = ""
                                            lastTapStep = -1
                                            Log.i(TAG, "VIP étape $done confirmée par le DOM -> étape $vipPhase")
                                        } else if (player?.optBoolean("playing") != true &&
                                            json.optBoolean("found") && episodeLocked &&
                                            episodeConfirmed.get() && json.optInt("step", -1) == vipPhase &&
                                            vipPhase in 0..2) {
                                            val step = vipPhase
                                            val controlId = json.optString("controlId", "")
                                            val delay = if (phaseAttemptCount == 0) NEW_CONTROL_DELAY_MS else
                                                if (step == 2) 1_500L else RETRY_VIP_MS
                                            val maxAttempts = if (step == 2) 3 else 15
                                            if (phaseAttemptCount >= maxAttempts && now - lastTapAt > 2_500L) {
                                                Log.w(TAG, "VIP étape $step non confirmée après $phaseAttemptCount essais")
                                                info.text = "Frembed VIP · étape $step non confirmée"
                                                finish(null)
                                                return@evaluateJavascript
                                            }
                                            if (phaseAttemptCount < maxAttempts && now - lastTapAt >= delay) {
                                                val vw = json.optDouble("vw", 0.0)
                                                val vh = json.optDouble("vh", 0.0)
                                                if (vw > 0 && vh > 0 && view.width > 0 && view.height > 0) {
                                                    val x = (json.getDouble("x") * view.width / vw).toFloat()
                                                    val y = (json.getDouble("y") * view.height / vh).toFloat()
                                                    if (x >= 0 && y >= 0 && x < view.width && y < view.height) {
                                                        lastTapAt = now
                                                        lastTapStep = step
                                                        lastTapControlId = controlId
                                                        if (awaitingPhase != step) {
                                                            pendingNextSignature = json.optString("nextSignature", "")
                                                            if (step == 1) {
                                                                // Do not retain trailers/ads from the first
                                                                // VIP control before the link stage starts.
                                                                firstManifest.set(null)
                                                                masterManifest.set(null)
                                                                firstManifestAt.set(0L)
                                                                segmentObserved.set(false)
                                                                linkStepClicked.set(true)
                                                            }
                                                        }
                                                        awaitingPhase = step
                                                        phaseAttemptCount++
                                                        // The click arms capture for the selected title.
                                                        vipActivated.set(true)
                                                        if (step == 1) previousLinkControlId = controlId
                                                        info.text = "Frembed VIP · ${describeStep(step)}"
                                                        Log.i(TAG, "VIP clic étape=$step tentative=$phaseAttemptCount " +
                                                            "en attente de confirmation")
                                                        dispatchTap(x, y)
                                                    }
                                                }
                                            }
                                        } else if (json?.optString("reason") == "season_not_confirmed" ||
                                            json?.optString("reason") == "episode_not_listed") {
                                            info.text = "Frembed VIP · sélection de l’épisode ${request.episode}"
                                        }
                                        val listReason = json.optString("reason")
                                        if (listReason == "expand_episode_list" ||
                                            listReason == "episode_list_expanding" ||
                                            listReason == "episode_list_open" ||
                                            listReason == "episode_list_state_unknown") {
                                            episodeExpansionActive = true
                                            if (listReason == "episode_list_open") {
                                                info.text = "Frembed VIP · liste ouverte, recherche de E${request.episode}"
                                            } else if (listReason == "episode_list_state_unknown") {
                                                info.text = "Frembed VIP · état de la liste inconnu, observation…"
                                            } else {
                                                info.text = "Frembed VIP · dépliage des épisodes…"
                                            }
                                        }
                                        if (json.optBoolean("episodeReady")) episodeExpansionActive = false
                                        if (!seenVipControl && (request.type == "movie" || !episodeLocked) && !episodeExpansionActive &&
                                            now - pageSince > 9_000L && pageIndex + 1 < pages.size) {
                                            pageIndex++
                                            startPage()
                                        }
                                        // A missing/unselectable episode must not fall through to episode 1.
                                        if (!ended.get() && request.type == "tv" &&
                                            !episodeConfirmed.get() && !episodeExpansionActive &&
                                            now - pageSince > 28_000L) {
                                            if (pageIndex + 1 < pages.size) {
                                                pageIndex++
                                                startPage()
                                            } else {
                                                Log.w(TAG, "Épisode VIP ${request.season}x${request.episode} introuvable ou non sélectionnable")
                                                finish(null)
                                            }
                                        }
                                        if (!ended.get()) handler.postDelayed(this, POLL_MS)
                                    }
                                }
                            }
                            poll = polling
                            startPage()
                            handler.postDelayed(polling, FIRST_POLL_MS)
                        } catch (error: Exception) {
                            Log.e(TAG, "Impossible de lancer le navigateur VIP", error)
                            finish(null)
                        }
                    }
                }
            }
        }
}
