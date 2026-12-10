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
 * A visible, disposable browser, similar to the legacy AfterDark flow.
 * It visits the normal title page, lets the website run its real click
 * handlers, and observes actual HLS requests made by the embedded player.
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
                            var lastTapControlId = ""
                            var stepAttempts = 0
                            // Progress is monotonic within a title page: VIP -> link -> play -> HLS.
                            // Once episode selection is confirmed, do not reselect it just because
                            // its button disappears when React switches into the player view.
                            var vipPhase = 0
                            var episodeLocked = request.type == "movie"
                            var previousLinkControlId = ""
                            var seenVipControl = false
                            var pollInFlight = false
                            var pollStartedAt = 0L
                            val claimed = AtomicBoolean(false)
                            val vipActivated = AtomicBoolean(false)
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

                            fun describeStep(step: Int): String = when (step) {
                                0 -> "Lecteur VIP"
                                1 -> "Voir une publicité / Clique pour le lien"
                                2 -> "Lancer la vidéo / Clique pour le lien"
                                3 -> "Sélection de l’épisode ${request.episode}"
                                4 -> "Sélection de la saison ${request.season}"
                                5 -> "Ouverture du sélecteur de saison"
                                else -> "Chargement de la saison"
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
                                            firstManifestAt.compareAndSet(0L, SystemClock.uptimeMillis())
                                            // Wait for the iframe's sa/ep to be confirmed on the UI
                                            // thread. Manifest requests can arrive before that check.
                                        } else if (firstManifest.get() != null &&
                                            (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac"))) {
                                            segmentObserved.set(true)
                                        }
                                    }
                                    // Passive observation: WebView performs the original request.
                                    return null
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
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
                                  const label = e => normalize(e.innerText || e.textContent || e.value ||
                                    e.getAttribute('aria-label') || '');
                                  const visible = e => {
                                    const r=e.getBoundingClientRect();
                                    const st=getComputedStyle(e);
                                    return r.width>4 && r.height>4 && st.display!=='none' &&
                                      st.visibility!=='hidden' && !e.disabled &&
                                      e.getAttribute('aria-disabled')!=='true';
                                  };
                                  const active = e => e.getAttribute('aria-current')==='true' ||
                                    e.getAttribute('aria-selected')==='true' ||
                                    e.getAttribute('aria-pressed')==='true' ||
                                    e.getAttribute('data-state')==='active' ||
                                    e.getAttribute('data-state')==='checked' ||
                                    e.getAttribute('data-selected')==='true' ||
                                    e.classList.contains('active') || e.classList.contains('selected');
                                  const expectedEpisode = ${request.episode ?: 0};
                                  const expectedSeason = ${request.season ?: 0};
                                  const expectedTmdb = ${request.tmdbId};
                                  const phase = Math.max(0, Number(window.__frembedVipPhase) || 0);
                                  const episodeLocked = window.__frembedVipEpisodeLocked === true;
                                  const previousLinkId = String(window.__frembedVipPreviousLinkId || '');
                                  const iframeStates = [...document.querySelectorAll('iframe[src]')].map(e=>{
                                    try {
                                      const u = new URL(e.getAttribute('src'), location.href);
                                      if (!u.searchParams.has('sa') || !u.searchParams.has('ep')) return null;
                                      return {sa:Number(u.searchParams.get('sa')),
                                        ep:Number(u.searchParams.get('ep')),
                                        tmdb:Number(u.searchParams.get('tmdb'))};
                                    } catch(_) { return null; }
                                  }).filter(Boolean);
                                  // No stale, mismatched player iframe can be accepted as a match.
                                  const iframeState = expectedEpisode<=0 ? 'movie' :
                                    iframeStates.length && iframeStates.every(s=>
                                      s.sa===expectedSeason && s.ep===expectedEpisode &&
                                      s.tmdb===expectedTmdb) ? 'match' :
                                    iframeStates.length ? 'mismatch' : 'none';
                                  let playingEpisode = null;
                                  const reply = x => JSON.stringify({...x,iframeState,playingEpisode});
                                  // A newly rendered control is distinct even if its text and step
                                  // match the previous one (both link buttons can share a label).
                                  const buttonIds = window.__frembedVipIds ||
                                    (window.__frembedVipIds = new WeakMap());
                                  const controlId = e => {
                                    if (!buttonIds.has(e)) {
                                      window.__frembedVipNextId = (window.__frembedVipNextId || 0) + 1;
                                      buttonIds.set(e, String(window.__frembedVipNextId));
                                    }
                                    return buttonIds.get(e);
                                  };
                                  const coords = (e,step,extra={}) => {
                                    const key=controlId(e);
                                    const r=e.getBoundingClientRect();
                                    if(r.bottom<0 || r.top>window.innerHeight){
                                      e.scrollIntoView({block:'center',behavior:'instant'});
                                      return reply({found:true,step:-1,reason:'scroll',controlId:key,...extra});
                                    }
                                    return reply({found:true,step,controlId:key,...extra,
                                      x:r.left+r.width/2,y:r.top+r.height/2,
                                      vw:window.innerWidth,vh:window.innerHeight});
                                  };
                                  // Unlike coordinate-based Android touches, DOM click always
                                  // targets the specific episode/season element we matched.
                                  // React's click handler receives the event directly. No
                                  // WebView-to-CSS pixel scaling, zoom or scroll race.
                                  const clickPrecise = (e,kind,step,extra={}) => {
                                    // Key retries by the requested season/episode, not by an element
                                    // reference: React can recreate a button on every render.
                                    const key=String(step)+':'+expectedSeason+':'+expectedEpisode;
                                    const attempts=window.__frembedVipPreciseAttempts ||
                                      (window.__frembedVipPreciseAttempts = Object.create(null));
                                    const state=attempts[key] || (attempts[key]={last:0,count:0});
                                    const now=Date.now();
                                    if(state.count>=3) return reply({found:false,
                                      reason:'dom_selection_attempts_exhausted',domStep:step,...extra});
                                    if(state.last && now-state.last<250){
                                      return reply({found:true,step:-5,domStep:step,
                                        reason:'dom_click_pending',...extra});
                                    }
                                    state.last=now;
                                    state.count++;
                                    try {
                                      if(step===4)window.__frembedVipSeasonTap=expectedSeason;
                                      e.click();
                                      return reply({found:true,step:-3,domStep:step,
                                        reason:'dom_click_'+kind,controlId:controlId(e),...extra});
                                    } catch(_) {
                                      return reply({found:false,reason:'dom_click_failed',domStep:step,...extra});
                                    }
                                  };
                                  const allButtons = [...document.querySelectorAll(
                                    'button,[role="button"],[role="tab"],[role="option"],a,input[type="button"],input[type="submit"],[role="combobox"]')];
                                  const buttons = allButtons.filter(visible);
                                  let seasonReady = expectedSeason<=0 || episodeLocked;
                                  if (!episodeLocked && expectedSeason>0){
                                    // Native HTML <select>: trigger its normal change handlers.
                                    const selects = [...document.querySelectorAll('select')];
                                    const seasonSelect = selects.find(e=>[...e.options].some(o=>
                                      /^saison\s*0*${request.season ?: 0}(?:\b|$)/.test(normalize(o.textContent))));
                                    if (seasonSelect){
                                      const option = [...seasonSelect.options].find(o=>
                                        /^saison\s*0*${request.season ?: 0}(?:\b|$)/.test(normalize(o.textContent)));
                                      if (seasonSelect.value!==option.value){
                                        seasonSelect.value=option.value;
                                        seasonSelect.dispatchEvent(new Event('input',{bubbles:true}));
                                        seasonSelect.dispatchEvent(new Event('change',{bubbles:true}));
                                        return reply({found:true,step:-2,reason:'season_select',season:expectedSeason});
                                      }
                                      seasonReady=true;
                                    } else {
                                      // Support tabs, regular buttons and custom listbox controls.
                                      const seasonNumber = s => {
                                        const m=s.match(/^saison\s*0*(\d+)(?:\b|$)/);
                                        return m ? Number(m[1]) : null;
                                      };
                                      const seasonControls = buttons.filter(e=>
                                        label(e).length<65 && seasonNumber(label(e))!==null);
                                      const target=seasonControls.find(e=>seasonNumber(label(e))===expectedSeason);
                                      const selected=seasonControls.find(active);
                                      const combo=buttons.find(e=>
                                        (e.getAttribute('role')==='combobox' ||
                                         e.getAttribute('aria-haspopup')==='listbox') &&
                                         seasonNumber(label(e))!==null);
                                      if (selected && seasonNumber(label(selected))===expectedSeason){
                                        seasonReady=true;
                                      } else if (combo && seasonNumber(label(combo))===expectedSeason){
                                        seasonReady=true;
                                      } else if (target){
                                        if (!window.__frembedVipSeasonTap ||
                                            window.__frembedVipSeasonTap!==expectedSeason){
                                          return clickPrecise(target,'season',4,{season:expectedSeason});
                                        }
                                        // A custom season control may not expose selected state.
                                        // Continue provisionally, but the iframe sa/ep check below
                                        // MUST succeed before the HLS can be returned.
                                        seasonReady=true;
                                      } else if(combo){
                                        return clickPrecise(combo,'season_menu',5,{season:expectedSeason});
                                      } else if(expectedSeason===1){
                                        // Only season 1 may be the implicit default.
                                        // The player iframe will still be checked before transfer.
                                        seasonReady=true;
                                      } else {
                                        return reply({found:false,reason:'season_controls_missing',
                                          requestedSeason:expectedSeason});
                                      }
                                    }
                                  }
                                  const episodeButtons = buttons.map(e=>({e,t:label(e)}))
                                    .map(x=>({...x,m:x.t.match(/^e\s*0*(\d+)(?=\s|$)/)}))
                                    .filter(x=>x.m);
                                  const currentlyPlaying=episodeButtons.find(x=>
                                    /\ben lecture\b/.test(x.t) || active(x.e));
                                  if(currentlyPlaying)playingEpisode=Number(currentlyPlaying.m[1]);
                                  let episodeReady = expectedEpisode<=0 || episodeLocked;
                                  if (!episodeLocked && expectedEpisode>0){
                                    const target=episodeButtons.find(x=>Number(x.m[1])===expectedEpisode);
                                    if (!target)return reply({found:false,reason:'episode_missing',
                                      requested:expectedEpisode,season:expectedSeason,
                                      listed:episodeButtons.slice(0,40).map(x=>Number(x.m[1]))});
                                    episodeReady = seasonReady && (/\ben lecture\b/.test(target.t) || active(target.e));
                                    if(!episodeReady){
                                      if(!seasonReady)return reply({found:false,reason:'season_not_ready',
                                        requestedSeason:expectedSeason});
                                      return clickPrecise(target.e,'episode',3,{
                                        requested:expectedEpisode,season:expectedSeason,episodeReady:false});
                                    }
                                  }
                                  // VIP stages cannot be replayed after reaching a later stage.
                                  // Avoid revisiting the persistent "Lecteur VIP" tab or the first
                                  // "Clique pour le lien" while a subsequent step is loading.
                                  if (phase>=3) return reply({found:false,reason:'awaiting_hls',
                                    episodeReady,seasonReady});
                                  // A known different episode may remain visible briefly while
                                  // React commits the selection. Never start that wrong player.
                                  if (episodeLocked && expectedEpisode>0 && playingEpisode!==null &&
                                      playingEpisode!==expectedEpisode) {
                                    return reply({found:false,reason:'wrong_selected_episode',
                                      playingEpisode,episodeReady,seasonReady});
                                  }
                                  const candidates = buttons.map(e=>({e,t:label(e)}));
                                  let found=null;
                                  let stage=-1;
                                  if (phase<=2){
                                    found=candidates.find(x=>/^(lancer la video|regarder la video)$/.test(x.t));
                                    if(found)stage=2;
                                  }
                                  if (!found && phase<=1){
                                    found=candidates.find(x=>/^(voir une publicite|continuer pour le lien)$/.test(x.t));
                                    if(found)stage=1;
                                  }
                                  if (!found && phase<=1){
                                    // The first link button may need a retry while phase 1
                                    // has not yet reached the final play button.
                                    found=candidates.find(x=>x.t==='clique pour le lien');
                                    if(found)stage=1;
                                  }
                                  if (!found && phase===2){
                                    found=candidates.find(x=>x.t==='clique pour le lien' &&
                                      controlId(x.e)!==previousLinkId);
                                    if(found)stage=2;
                                  }
                                  if (!found && phase===0){
                                    found=candidates.find(x=>/^(lecteur vip|vip)$/.test(x.t));
                                    if(found)stage=0;
                                  }
                                  if(!found)return reply({found:false,reason:'awaiting_next_vip_stage',
                                    phase,episodeReady,seasonReady});
                                  return coords(found.e,stage,{episodeReady,seasonReady,
                                    requested:expectedEpisode,requestedSeason:expectedSeason});
                                })();
                            """.trimIndent()

                            fun startPage() {
                                if (pageIndex >= pages.size || ended.get()) return
                                seenVipControl = false
                                vipActivated.set(false)
                                episodeConfirmed.set(request.type == "movie")
                                firstManifest.set(null)
                                masterManifest.set(null)
                                iframeConfirmed.set(request.type == "movie")
                                firstManifestAt.set(0L)
                                segmentObserved.set(false)
                                lastIframeMismatch = ""
                                claimed.set(false)
                                vipPhase = 0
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
                                    view.dispatchTouchEvent(down)
                                    view.dispatchTouchEvent(up)
                                } finally {
                                    down.recycle()
                                    up.recycle()
                                }
                            }

                            fun maybeFinishPlayback() {
                                if (ended.get() || claimed.get() || !vipActivated.get() ||
                                    !episodeConfirmed.get() || !iframeConfirmed.get()) return
                                val selected = masterManifest.get() ?: firstManifest.get() ?: return
                                val elapsed = SystemClock.uptimeMillis() - firstManifestAt.get()
                                if (segmentObserved.get() || elapsed >= MANIFEST_CONFIRM_MS) {
                                    if (claimed.compareAndSet(false, true)) {
                                        Log.i(TAG, "HLS VIP confirmé pour saison=${request.season} episode=${request.episode}")
                                        finish(selected)
                                    }
                                }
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
                                        "window.__frembedVipEpisodeLocked = $episodeLocked; " +
                                        "window.__frembedVipPreviousLinkId = '$previousLinkControlId';\n" + script
                                    view.evaluateJavascript(statefulScript) { result ->
                                        if (ended.get()) return@evaluateJavascript
                                        if (pollStartedAt != startedAt) return@evaluateJavascript
                                        pollInFlight = false
                                        val now = SystemClock.uptimeMillis()
                                        val json = runCatching {
                                            JSONObject(JSONTokener(result).nextValue() as String)
                                        }.getOrNull()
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
                                                }
                                            }
                                        }
                                        if (json?.optBoolean("found") == true) {
                                            val step = json.optInt("step", -1)
                                            // In v41 episodeReady was true on every VIP button,
                                            // even when the episode/season was not actually selected.
                                            if (request.type == "tv" && json.optBoolean("episodeReady") &&
                                                json.optBoolean("seasonReady")) {
                                                if (!episodeLocked) {
                                                    episodeLocked = true
                                                    episodeConfirmed.set(true)
                                                    Log.i(TAG, "Sélection verrouillée : ${request.season}x${request.episode}")
                                                }
                                            }
                                            if (!episodeLocked &&
                                                (step == -3 || step == -2 || step == 3 || step == 4 || step == 5)) {
                                                // Any episode/season change invalidates the previously
                                                // observed HLS, even when React has not rerendered yet.
                                                if (request.type == "tv") vipActivated.set(false)
                                                episodeConfirmed.set(false)
                                                iframeConfirmed.set(false)
                                                firstManifest.set(null)
                                                masterManifest.set(null)
                                                firstManifestAt.set(0L)
                                                segmentObserved.set(false)
                                            }
                                            if (step == -3) {
                                                seenVipControl = true
                                                val target = json.optInt("domStep", -1)
                                                val actual = json.optInt("playingEpisode", -1)
                                                info.text = "Frembed VIP · ${describeStep(target)}" +
                                                    if (actual > 0) " (actuel E$actual)" else ""
                                                Log.i(TAG, "Clic DOM précis étape=$target " +
                                                    "saison=${request.season} épisode=${request.episode} sélectionActuelle=$actual")
                                            }
                                            if (step >= 0) seenVipControl = true
                                            // Coordinates are exclusively used for the last VIP access
                                            // buttons. Episode and season controls are clicked in DOM.
                                            if (step in 0..2 && episodeLocked && step >= vipPhase) {
                                                // Ignore obsolete buttons, even if React still displays them.
                                                // Phase progression only moves forward on this page.
                                                if (step > vipPhase) {
                                                    Log.i(TAG, "Progression VIP : étape $vipPhase -> $step")
                                                    vipPhase = step
                                                    lastTapStep = -1
                                                    stepAttempts = 0
                                                }
                                                val controlId = json.optString("controlId", "")
                                                val sameControl = step == lastTapStep &&
                                                    controlId == lastTapControlId
                                                if (!sameControl) stepAttempts = 0
                                                val delay = if (!sameControl) NEW_CONTROL_DELAY_MS
                                                    else RETRY_VIP_MS
                                                if (stepAttempts < 2 && now - lastTapAt >= delay) {
                                                    val vw = json.optDouble("vw", 0.0)
                                                    val vh = json.optDouble("vh", 0.0)
                                                    if (vw > 0 && vh > 0 && view.width > 0 && view.height > 0) {
                                                        val x = (json.getDouble("x") * view.width / vw).toFloat()
                                                        val y = (json.getDouble("y") * view.height / vh).toFloat()
                                                        if (x >= 0 && y >= 0 && x < view.width && y < view.height) {
                                                            lastTapAt = now
                                                            lastTapStep = step
                                                            lastTapControlId = controlId
                                                            // If the web page is already at a later VIP step,
                                                            // any accepted step activates passive HLS capture.
                                                            vipActivated.set(true)
                                                            if (step == 1) previousLinkControlId = controlId
                                                            stepAttempts++
                                                            info.text = "Frembed VIP · ${describeStep(step)}"
                                                            Log.i(TAG, "Clic natif VIP étape=$step essai=$stepAttempts")
                                                            dispatchTap(x, y)
                                                        }
                                                    }
                                                }
                                            }
                                        } else if (!seenVipControl && now - pageSince > 9_000L && pageIndex + 1 < pages.size) {
                                            pageIndex++
                                            startPage()
                                        }
                                        // Once playback starts, all button clicks are permanently
                                        // disabled for this attempt; only HLS confirmation remains.
                                        if (firstManifest.get() != null && vipPhase < 3) {
                                            Log.i(TAG, "Progression VIP : attente du HLS")
                                            vipPhase = 3
                                        }
                                        maybeFinishPlayback()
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
