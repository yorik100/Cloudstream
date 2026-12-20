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
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * An attached, always-invisible WebView using the verified VIP DOM click flow.
 * It remains beneath CloudStream's native player, never opens a Dialog or
 * overlays playback controls, and observes media requests from the player.
 * It does not construct signed URLs or skip timers. When Frembed requires its
 * own VIP unlock window, it follows the site's real buttons in one secondary
 * same-site WebView while keeping the original title WebView alive. Any further
 * window.open() from that unlock page is refused.
 */
internal object FrembedVipWebView {
    private const val TAG = "FrembedVIP"
    private const val TIMEOUT_MS = 150_000L
    // A temporary missing Activity or a transient React page is not proof
    // that the selected episode has no VIP source. Keep a bounded, real retry
    // budget instead of returning "no links" after 2-3 immediate failures.
    private const val MAX_ATTEMPTS = 5
    private const val FIRST_RETRY_DELAY_MS = 1_000L
    private const val MAX_RETRY_DELAY_MS = 4_000L
    private const val ACTIVITY_READY_WAIT_MS = 12_000L
    // Check promptly after an action, then give an idle renderer time to work.
    private const val MIN_POLL_MS = 50L
    private const val IDLE_POLL_MS = 150L
    private const val MAX_POLL_MS = 750L
    // The site often renders its next VIP screen asynchronously. Retries must
    // not repeatedly re-click a React control before it has settled.
    private const val NEW_CONTROL_DELAY_MS = 100L
    private const val RETRY_EPISODE_MS = 500L
    private const val RETRY_VIP_MS = 1_000L
    private const val RETRY_FINAL_MS = 2_000L
    private const val MANIFEST_CONFIRM_MS = 2_000L
    private const val SCAN_TIMEOUT_MS = 15_000L

    private enum class Stage(val waitMs: Long) {
        OPENING(25_000), EPISODE_LIST(30_000), EPISODE_SELECTED(25_000),
        VIP(25_000), LINK(55_000), PLAY(40_000), PLAYER(35_000), PLAYING(45_000)
    }

    /** Main-thread timing state for one page, using SystemClock.uptimeMillis(). */
    private class VipDeadline(now: Long) {
        private var stage = Stage.OPENING
        private var stageDeadline = now + stage.waitMs
        private var scanDeadline = Long.MAX_VALUE

        fun advance(next: Stage, now: Long) {
            if (next > stage) {
                stage = next
                stageDeadline = now + next.waitMs
            }
        }

        fun beginScan(now: Long): Boolean {
            if (scanDeadline != Long.MAX_VALUE) return false
            scanDeadline = now + SCAN_TIMEOUT_MS
            return true
        }

        fun endScan() {
            scanDeadline = Long.MAX_VALUE
        }

        fun remainingMs(now: Long): Long = minOf(stageDeadline, scanDeadline) - now

        fun waitingFor(now: Long): String = if (now >= scanDeadline) "réponse JavaScript" else stage.name
    }

    // Defense in depth: document-start HTML media muting on all frames,
    // in addition to the native per-WebView audio mute where supported.
    // Never adjust the device stream volume or CloudStream player's audio.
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
              else if (root.firstElementChild && root.querySelectorAll)
                root.querySelectorAll('video,audio').forEach(mute);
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
                if (change.type === 'attributes' && change.target instanceof HTMLMediaElement)
                  mute(change.target);
                for (const node of change.addedNodes) scan(node);
              }
            }).observe(document.documentElement, {
              subtree: true, childList: true, attributes: true,
              attributeFilter: ['src', 'autoplay', 'muted']
            });
            // Some embedded players unmute themselves after the first play
            // event. Keep this isolated WebView muted throughout navigation.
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

    /** CS3D runs the extension in a sandbox with a headless Android Activity.
     * Its browser is a RemoteBrowser in the host app (Edge WebView2), and does
     * NOT require android.R.id.content or an attached Android window.
     */
    private val isCs3dRuntime: Boolean by lazy {
        runCatching {
            Class.forName("android.webkit.RemoteBrowsers", false, WebView::class.java.classLoader)
        }.isSuccess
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

    /** Runs in the site's own player document. Only reports media after its video starts playing. */
    private fun vipPlayerProbe(origin: String, request: FrembedPlaybackRequest): String = """
        (function inspectPlayer(w) {
          try {
            const page = new URL(w.location.href);
            const params = page.searchParams;
            if (page.origin !== ${JSONObject.quote(origin)} || page.pathname !== '/streaming/player' ||
                params.get('tmdb') !== '${request.tmdbId}')
              return null;
            const movie = ${request.type == "movie"};
            if (movie ? params.get('type') !== 'movie' :
                params.get('sa') !== '${request.season}' || params.get('ep') !== '${request.episode}')
              return null;
            if (w.__frembedReadPlayback) return w.__frembedReadPlayback();

            const httpUrl = raw => {
              if (!raw) return null;
              try {
                const u = new URL(raw, w.document.baseURI);
                if (!/^https?:$/.test(u.protocol) || u.username || u.password ||
                    /test[-_]video/i.test(u.href)) return null;
                u.hash = '';
                return u.href;
              } catch (_) { return null; }
            };
            let playlist = null, master = null;
            const remember = (url, mime, body, fromGet = true) => {
              if (!url) return;
              let prefix = '';
              if (typeof body === 'string') prefix = body.slice(0, 16384);
              else if (body instanceof w.ArrayBuffer && body.byteLength) {
                const bytes = new w.Uint8Array(body, 0, Math.min(body.byteLength, 16384));
                // Text playlist signatures begin with #, <, a BOM or whitespace.
                if ([35, 60, 239, 32, 9, 10, 13].includes(bytes[0]))
                  prefix = new w.TextDecoder().decode(bytes);
              }
              prefix = prefix.replace(/^\s+/, '');
              const path = new URL(url).pathname.toLowerCase();
              const contentType = (mime || '').split(';')[0].trim().toLowerCase();
              const hls = /^#EXTM3U(?:\r?\n|$)/.test(prefix);
              const dash = /^(?:<\?xml[^>]*>\s*)?(?:<!--[\s\S]*?-->\s*)*<MPD(?:\s|>)/.test(prefix);
              let type;
              if (hls) type = 'hls';
              else if (dash) type = 'dash';
              else if (prefix || /^(text\/html|application\/json)$/.test(contentType)) return;
              else if (/^(audio|application)\/(?:vnd\.apple\.|x-)?mpegurl$/.test(contentType)) type = 'hls';
              else if (contentType === 'application/dash+xml') type = 'dash';
              else if (path.endsWith('.m3u8')) type = 'hls';
              else if (path.endsWith('.mpd')) type = 'dash';
              else return;
              const media = {url, type, fromGet};
              const better = old => !old || (!old.fromGet && fromGet) || (old.url === url && (hls || dash));
              if (better(playlist)) playlist = media;
              if (better(master) && (dash || /^#EXT-X-STREAM-INF:/m.test(prefix) || path.endsWith('/master.m3u8')))
                master = media;
            };

            let lastTimingScan = -Infinity;
            w.__frembedReadPlayback = readPlayback;
            // Inspect only successful GETs and bytes the player already reads. Keep
            // the original URL (including its query), body and promise on the player path.
            const xhr = w.XMLHttpRequest.prototype;
            const open = xhr.open;
            const xhrUrls = new WeakMap();
            function xhrLoaded() {
              const url = xhrUrls.get(this);
              if (!url || this.status < 200 || this.status >= 300) return;
              if (['', 'text', 'arraybuffer'].includes(this.responseType))
                remember(url, this.getResponseHeader('Content-Type'), this.response);
            }
            xhr.open = function(method, raw) {
              const result = open.apply(this, arguments);
              if (!xhrUrls.has(this)) this.addEventListener('load', xhrLoaded);
              xhrUrls.set(this, String(method).toUpperCase() === 'GET' ? httpUrl(raw) : null);
              return result;
            };
            if (w.fetch && w.Response) {
              const fetch = w.fetch;
              const fetchUrls = new WeakMap();
              w.fetch = function(input, init) {
                const promise = fetch.apply(this, arguments);
                if (String((init && init.method) || (input && input.method) || 'GET').toUpperCase() === 'GET') {
                  const url = httpUrl((input && input.url) || input);
                  promise.then(response => {
                    if (url && response.ok) {
                      fetchUrls.set(response, url);
                      remember(url, response.headers.get('Content-Type'), null);
                    }
                  }).catch(() => {});
                }
                return promise;
              };
              for (const method of ['text', 'arrayBuffer']) {
                const read = w.Response.prototype[method];
                w.Response.prototype[method] = function() {
                  const promise = read.apply(this, arguments);
                  const url = fetchUrls.get(this);
                  if (url) promise.then(body => remember(url, '', body)).catch(() => {});
                  return promise;
                };
              }
            }

            function readPlayback() {
              const video = Array.from(w.document.querySelectorAll('video')).find(v =>
                !v.paused && !v.ended && (v.readyState >= 2 || v.currentTime > 0));
              if (!video) return {playing:false};
              // A late installation can recover a completed manifest from the browser's
              // resource timings. Fragments such as init.mp4 are never blob playback URLs.
              const now = Date.now();
              if (!master && now - lastTimingScan >= 500 && w.performance && w.performance.getEntriesByType) {
                lastTimingScan = now;
                for (const entry of w.performance.getEntriesByType('resource')) {
                  if (!(entry.responseStatus >= 400) && ['fetch', 'xmlhttprequest', 'video'].includes(entry.initiatorType))
                    remember(httpUrl(entry.name), entry.contentType, null, false);
                }
              }
              const direct = httpUrl(video.currentSrc);
              const manifest = master || playlist;
              if (direct) {
                if (manifest && direct === manifest.url) return Object.assign({playing:true}, manifest);
                const path = new URL(direct).pathname.toLowerCase();
                return {playing:true, url:direct, fromGet:true, type:path.endsWith('.m3u8') ? 'hls' :
                  path.endsWith('.mpd') ? 'dash' : 'video'};
              }
              return Object.assign({playing:true}, video.currentSrc.startsWith('blob:') ? manifest : null);
            }
            // The VIP iframe may be sandboxed WITHOUT allow-same-origin.
            // Its parent cannot read contentWindow.document, even if the URL
            // belongs to Frembed. postMessage still crosses this boundary.
            if (w.parent !== w && !w.__frembedVipPlaybackReporter) {
              w.__frembedVipPlaybackReporter = true;
              let lastPublishedAt = -Infinity;
              const publish = () => {
                try {
                  const now = Date.now();
                  if (now - lastPublishedAt < 250) return;
                  const playback = readPlayback();
                  if (playback && playback.playing) {
                    lastPublishedAt = now;
                    w.parent.postMessage({
                      __frembedVipPlaybackV60: true,
                      tmdb: String(params.get('tmdb')),
                      season: String(params.get('sa') || ''),
                      episode: String(params.get('ep') || ''),
                      playback: playback
                    }, '*');
                  }
                } catch (_) {}
              };
              w.setInterval(publish, 500);
              w.document.addEventListener('playing', publish, true);
              w.document.addEventListener('timeupdate', publish, true);
            }
            return readPlayback();
          } catch (_) { return null; } // Includes unrelated cross-origin frames.
        })
    """.trimIndent()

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

    private data class AttemptResult(val media: Media?, val retryPage: String?)

    suspend fun resolve(
        mainUrl: String,
        request: FrembedPlaybackRequest,
    ): Media? =
        withTimeoutOrNull(TIMEOUT_MS) {
            sessionMutex.withLock {
                withContext(Dispatchers.Main) {
                    FrembedVipDiagnostics.begin(isCs3dRuntime, request.type)
                    val pages = playbackPages(mainUrl, request)
                    val firstPage = pages.firstOrNull() ?: return@withContext null
                    // loadLinks can start while CloudStream is still creating its
                    // player Activity. In v60 this returned null immediately, and
                    // three short retries could trigger "Aucun lien trouvé".
                    // On cs3d, the browser lives in a separate desktop host.
                    // The sandbox Activity is deliberately not attached to any
                    // Android View hierarchy; waiting for its content view can
                    // never succeed. Remote WebView does work without a parent.
                    val desktopBrowser = isCs3dRuntime
                    val activityReady = desktopBrowser || withTimeoutOrNull(ACTIVITY_READY_WAIT_MS) {
                        var ready = false
                        while (!ready) {
                            val host = activity()?.takeUnless { it.isFinishing || it.isDestroyed }
                            ready = host?.findViewById<FrameLayout>(android.R.id.content)
                                ?.isAttachedToWindow == true
                            if (!ready) delay(150L)
                        }
                        true
                    } == true
                    if (desktopBrowser) {
                        Log.i(TAG, "cs3d détecté : navigateur WebView2 distant, sans Activity attachée")
                    }
                    if (!activityReady) {
                        Log.w(TAG, "Impossible de trouver une Activity attachée après attente")
                        return@withContext null
                    }
                    suspend fun attempt(pageUrl: String, alternate: String?): AttemptResult = suspendCancellableCoroutine { continuation ->
                        val handler = Handler(Looper.getMainLooper())
                        val ended = AtomicBoolean(false)
                        var browser: WebView? = null
                        var poll: Runnable? = null
                        var unlockBrowser: WebView? = null
                        var unlockPoll: Runnable? = null
                        var hideButton: Button? = null
                        var unlockCompleted = false
                        var unlockClickAttempts = 0
                        var lastUnlockClickAt = 0L
                        var lastUnlockScanState = ""
                        var lastMainScanState = ""
                        val attemptStartMs = SystemClock.uptimeMillis()
                        var diagnosticCaptured = false
                        var diagnosticWatchdog: Runnable? = null
                        FrembedVipDiagnostics.stage("PAGE_PRINCIPALE", "tentative ouverte")
                        FrembedVipDiagnostics.event("URL_PAGE", "host=${Uri.parse(pageUrl).host}")

                        fun destroyChild(child: WebView?) {
                            if (child == null) return
                            runCatching {
                                child.stopLoading()
                                child.onPause()
                            }
                            runCatching { (child.parent as? ViewGroup)?.removeView(child) }
                            runCatching { child.destroy() }
                            if (unlockBrowser === child) unlockBrowser = null
                        }
                        // The WebView is always attached behind CloudStream, including
                        // VIP-only resolutions. Never move it above the native player.
                        fun disposeBrowser() {
                            poll?.let(handler::removeCallbacks)
                            unlockPoll?.let(handler::removeCallbacks)
                            unlockPoll = null
                            diagnosticWatchdog?.let(handler::removeCallbacks)
                            diagnosticWatchdog = null
                            hideButton?.let { button ->
                                runCatching { (button.parent as? ViewGroup)?.removeView(button) }
                            }
                            hideButton = null
                            val unlock = unlockBrowser
                            unlockBrowser = null
                            destroyChild(unlock)
                            val oldView = browser ?: return
                            browser = null
                            runCatching {
                                oldView.stopLoading()
                                oldView.onPause() // Release the invisible browser's media session.
                            }.onFailure { Log.w(TAG, "Arrêt du chargement VIP", it) }
                            runCatching {
                                (oldView.parent as? ViewGroup)?.removeView(oldView)
                            }.onFailure { Log.w(TAG, "Détachement de la WebView VIP", it) }
                            runCatching { oldView.destroy() }.onFailure { Log.w(TAG, "Destruction de la WebView VIP", it) }
                        }

                        fun finish(media: Media?, retryPage: String? = null) {
                            if (!ended.compareAndSet(false, true)) return
                            if (media == null) {
                                FrembedVipDiagnostics.event("TENTATIVE_SANS_MEDIA", "fin de tentative")
                                FrembedVipDiagnostics.capture("PRINCIPALE_FIN_TENTATIVE", browser)
                                FrembedVipDiagnostics.capture("SECONDAIRE_FIN_TENTATIVE", unlockBrowser)
                            }
                            else FrembedVipDiagnostics.stage("MEDIA_TROUVE")
                            handler.post {
                                disposeBrowser()
                                if (continuation.isActive) continuation.resume(AttemptResult(media, retryPage))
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
                            val browserContext: Context? = if (desktopBrowser) {
                                // The plugin's own context is already registered by
                                // Plugin.load(context). In CS3D it is a headless
                                // Activity, valid for a remote WebView constructor.
                                contextRef?.get() ?: activity
                            } else activity
                            if (browserContext == null) {
                                Log.w(TAG, "Context indisponible pour le navigateur VIP")
                                finish(null, alternate)
                                return@suspendCancellableCoroutine
                            }

                            val parent = if (desktopBrowser) null else
                                activity?.findViewById<FrameLayout>(android.R.id.content)
                            if (!desktopBrowser && (parent == null || !parent.isAttachedToWindow)) {
                                Log.w(TAG, "Conteneur CloudStream non disponible pour le VIP invisible")
                                finish(null, alternate)
                                return@suspendCancellableCoroutine
                            }
                            val view = InputIsolatedWebView(browserContext)
                            browser = view
                            val showWebView = FrembedWebViewSettings.isVisible()
                            view.apply {
                                alpha = if (showWebView) 1.0f else 0.0f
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
                            if (!desktopBrowser) runCatching {
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                    WebViewCompat.addDocumentStartJavaScript(
                                        view, "$playerProbe(window);", setOf("*"),
                                    )
                                }
                            }.onFailure { Log.w(TAG, "Observation du lecteur VIP après chargement", it) }
                            // Native audio muting is scoped to THIS WebView and covers
                            // subframes / WebAudio too. Apply it before any title loads.
                            // Falling back to JS does not alter STREAM_MUSIC volume or
                            // the CloudStream player's sound.
                            val nativeAudioMuted = if (desktopBrowser) false else runCatching {
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                                    WebViewCompat.setAudioMuted(view, true)
                                    WebViewCompat.isAudioMuted(view)
                                } else false
                            }.onFailure { Log.w(TAG, "Coupure audio native VIP indisponible", it) }
                                .getOrDefault(false)
                            // Install the HTML mute IN ADDITION to native muting. In
                            // practice some Chromium versions still play audio from
                            // sandboxed frames despite reporting native mute enabled.
                            val silentDocumentStart = if (desktopBrowser) false else runCatching {
                                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                    WebViewCompat.addDocumentStartJavaScript(view, muteMediaScript, setOf("*"))
                                    true
                                } else false
                            }.onFailure { Log.w(TAG, "Injection audio silencieux précoce impossible", it) }
                                .getOrDefault(false)
                            Log.i(TAG, "VIP mute natif=$nativeAudioMuted, document-start=$silentDocumentStart")
                            CookieManager.getInstance().apply {
                                setAcceptCookie(true)
                                setAcceptThirdPartyCookies(view, true)
                            }
                            val userAgent = view.settings.userAgentString.orEmpty()
                            val deadline = VipDeadline(SystemClock.uptimeMillis())
                            var pageReadySince: Long? = null
                            var seenControl = false
                            var expanding = false
                            var lastTapAt = 0L
                            var lastMainRejectedPopups = 0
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
                            var loggedUnreadableDom = false
                            fun stalled(reason: String) {
                                FrembedVipDiagnostics.failure(reason + " phase=$vipPhase attente=$awaitingPhase popup=${unlockBrowser != null}")
                                FrembedVipDiagnostics.capture("PRINCIPALE_BLOCAGE", browser)
                                FrembedVipDiagnostics.capture("SECONDAIRE_BLOCAGE", unlockBrowser)
                                val retryPage = alternate?.let { if (vipActivated.get()) pageUrl else it }
                                Log.w(TAG, "VIP bloqué ($reason), tmdb=${request.tmdbId}, relance=${retryPage != null}")
                                finish(null, retryPage)
                            }
                            // shouldInterceptRequest runs off the UI thread. Keep only the
                            // header values needed for a URL identified by the playing frame.
                            val observedGets = Collections.synchronizedMap(
                                object : LinkedHashMap<String, Map<String, String>>() {
                                    override fun removeEldestEntry(
                                        eldest: MutableMap.MutableEntry<String, Map<String, String>>,
                                    ): Boolean = size > 160
                                }
                            )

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
                                    val uri = request?.url ?: return false
                                    val scheme = uri.scheme?.lowercase()
                                    // Never let an ad click open an external site in the
                                    // main WebView. Subframe HTTP(S) navigation is needed by
                                    // embedded video players and is NOT the top-level page.
                                    if (scheme != "https" && scheme != "http") {
                                        Log.i(TAG, "Navigation externe bloquée (schéma=$scheme)")
                                        return true
                                    }
                                    if (request.isForMainFrame) {
                                        val domain = Uri.parse(pageUrl).host.orEmpty()
                                        val host = uri.host.orEmpty()
                                        val originalPath = Uri.parse(pageUrl).path.orEmpty()
                                        val path = uri.path.orEmpty()
                                        // A button must not navigate the main WebView to a
                                        // different page, even on the same host. The site may
                                        // use internal ad/redirect routes as well as external
                                        // domains. The actual player remains in an iframe.
                                        if (!host.equals(domain, ignoreCase = true) ||
                                            (path != originalPath && path != "/streaming/player")) {
                                            Log.i(TAG, "Navigation du navigateur VIP bloquée host=$host path=$path")
                                            return true
                                        }
                                    }
                                    return false
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?, request: WebResourceRequest?,
                                ): WebResourceResponse? {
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

                                override fun onReceivedHttpError(
                                    view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse,
                                ) {
                                    if (!ended.get() && request.isForMainFrame &&
                                        (errorResponse.statusCode == 404 || errorResponse.statusCode == 410)) {
                                        stalled("page HTTP ${errorResponse.statusCode}")
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    if (ended.get()) return
                                    // Re-apply the silent HTML media hook after each load,
                                    // including on devices with native per-WebView muting.
                                    view?.evaluateJavascript(FrembedVipPopupBridge.mainJs + ";\n" + muteMediaScript, null)
                                    Log.i(TAG, "Page VIP chargée host=${runCatching { Uri.parse(url).host }.getOrNull()}")
                                    FrembedVipDiagnostics.event("PAGE_CHARGEE", "host=${runCatching { Uri.parse(url).host }.getOrNull()}")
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
                            // In CS3D the extension's WebView is a RemoteEngine proxy.
                            // CS3D exposes addDocumentStartScript on its WebView shim,
                            // but not through the standard Android WebView API. Reflection
                            // registers the hook before React/Next.js can cache window.open.
                            fun installPopupScript(target: WebView, script: String, role: String) {
                                runCatching {
                                    if (!desktopBrowser) {
                                        check(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
                                        WebViewCompat.addDocumentStartJavaScript(target, script, setOf("https://${Uri.parse(pageUrl).host}"))
                                    } else {
                                    val method = target.javaClass.getMethod(
                                        "addDocumentStartScript", String::class.java, Set::class.java,
                                    )
                                    method.invoke(target, script, setOf("https://${Uri.parse(pageUrl).host}"))
                                    }
                                }.onSuccess {
                                    FrembedVipDiagnostics.event("DOCUMENT_START_OK", "page=$role")
                                }.onFailure {
                                    FrembedVipDiagnostics.event("DOCUMENT_START_ECHEC", "page=$role cause=${it.javaClass.simpleName}")
                                }
                            }

                            fun attachHiddenWindow(child: WebView) {
                                if (desktopBrowser) {
                                    child.layout(0, 0, 1280, 720)
                                } else {
                                    val layout = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                    val button = hideButton
                                    if (FrembedWebViewSettings.isVisible() && button?.parent === parent) {
                                        parent!!.addView(child, parent!!.indexOfChild(button).coerceAtLeast(0), layout)
                                    } else {
                                        parent!!.addView(child, 0, layout)
                                    }
                                }
                            }

                            fun configureChildWindow(child: WebView) {
                                installPopupScript(child, FrembedVipPopupBridge.childJs, "secondaire")
                                child.apply {
                                    alpha = if (FrembedWebViewSettings.isVisible()) 1.0f else 0.0f
                                    visibility = View.VISIBLE
                                    isFocusable = false
                                    isFocusableInTouchMode = false
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                                }
                                child.settings.apply {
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
                                    setAcceptThirdPartyCookies(child, true)
                                }
                                if (!desktopBrowser) runCatching {
                                    if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) {
                                        WebViewCompat.setAudioMuted(child, true)
                                    }
                                    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                                        WebViewCompat.addDocumentStartJavaScript(child, muteMediaScript, setOf("*"))
                                    }
                                }
                            }

                            fun finishUnlockFlow(popup: WebView) {
                                if (unlockCompleted || unlockBrowser !== popup) return
                                unlockCompleted = true
                                FrembedVipDiagnostics.stage("FERMER_CET_ONGLET", "bouton détecté dans la page secondaire")
                                FrembedVipDiagnostics.capture("SECONDAIRE_AVANT_FERMETURE", popup)
                                unlockPoll?.let(handler::removeCallbacks)
                                unlockPoll = null
                                Log.i(TAG, "VIP pubs terminées, fermeture de l'onglet secondaire")
                                handler.postDelayed({
                                    destroyChild(popup)
                                    vipPhase = 2
                                    awaitingPhase = -1
                                    phaseAttemptCount = 0
                                    pendingNextSignature = ""
                                    deadline.advance(Stage.PLAY, SystemClock.uptimeMillis())
                                    view.evaluateJavascript(
                                        "window.dispatchEvent(new Event('focus'));" +
                                            "document.dispatchEvent(new Event('visibilitychange'));",
                                        null,
                                    )
                                    poll?.let { current ->
                                        handler.removeCallbacks(current)
                                        handler.post(current)
                                    }
                                }, 250L)
                            }

                            fun startUnlockScanner(popup: WebView) {
                                unlockPoll?.let(handler::removeCallbacks)
                                val scanner = object : Runnable {
                                    override fun run() {
                                        if (ended.get() || unlockBrowser !== popup || unlockCompleted) return
                                        val now = SystemClock.uptimeMillis()
                                        val allowClick = unlockClickAttempts < 8 && now - lastUnlockClickAt >= 1_500L
                                        val script = """
                                            (() => {
                                              ${FrembedVipPopupBridge.childJs}
                                              ${FrembedVipUnlockControls.selectorJs}
                                              const match = frembedVipFindUnlock();
                                              const summary = {
                                                state:match.state,
                                                blockedPopups:window.__frembedVipBlockedPopups || 0,
                                                reason:match.reason,
                                                candidateCount:match.candidateCount || 0,
                                                progressFound:!!match.progressFound,
                                                label:String(match.element?.textContent || '').replace(/\s+/g,' ').slice(0,100)
                                              };
                                              if(match.state === 'done') return JSON.stringify(summary);
                                              if(match.state !== 'ready') return JSON.stringify(summary);
                                              if(${allowClick}) {
                                                try {match.element.click();summary.state='clicked';}
                                                catch(_) {summary.state='click_error';}
                                              }
                                              return JSON.stringify(summary);
                                            })()
                                        """.trimIndent()
                                        popup.evaluateJavascript(script) { raw ->
                                            if (ended.get() || unlockBrowser !== popup || unlockCompleted) return@evaluateJavascript
                                            val result = runCatching {
                                                val decoded = JSONTokener(raw).nextValue() as? String ?: raw
                                                JSONTokener(decoded).nextValue() as? JSONObject
                                            }.getOrNull()
                                            val popupState = result?.optString("state") ?: "unreadable"
                                            val scanSignature = "$popupState:${result?.optString("reason")}:${result?.optString("candidateCount")}:${result?.optString("progressFound")}:${result?.optInt("blockedPopups")}"
                                            if (scanSignature != lastUnlockScanState) {
                                                lastUnlockScanState = scanSignature
                                                FrembedVipDiagnostics.event("SCAN_SECONDAIRE", "etat=$popupState cause=${result?.optString("reason")} candidats=${result?.optInt("candidateCount")} progression=${result?.optBoolean("progressFound")} popupsBloquees=${result?.optInt("blockedPopups")} bouton=${result?.optString("label")?.take(85)}")
                                                if (FrembedVipDiagnostics.elapsedMs() >= 10_000L) {
                                                    FrembedVipDiagnostics.capture("SECONDAIRE_DERNIER_ETAT", popup)
                                                }
                                            }
                                            when (popupState) {
                                                "done" -> finishUnlockFlow(popup)
                                                "clicked" -> {
                                                    unlockClickAttempts++
                                                    lastUnlockClickAt = SystemClock.uptimeMillis()
                                                    FrembedVipDiagnostics.stage("DEVERROUILLAGE", "clic=$unlockClickAttempts")
                                                    Log.i(TAG, "VIP déverrouillage clic n°$unlockClickAttempts sur un bouton reconnu")
                                                }
                                            }
                                        }
                                        if (!unlockCompleted && unlockBrowser === popup) {
                                            handler.postDelayed(this, 350L)
                                        }
                                    }
                                }
                                unlockPoll = scanner
                                handler.post(scanner)
                            }

                            fun openUnlockWindow(manualUrl: String): Boolean {
                                if (ended.get() || unlockCompleted) return false
                                if (unlockBrowser != null) {
                                    FrembedVipDiagnostics.event("FENETRE_EXISTANTE", "deuxième fenêtre déjà active")
                                    return false
                                }
                                val mainSiteHost = Uri.parse(pageUrl).host.orEmpty()
                                run {
                                    val uri = runCatching { Uri.parse(manualUrl) }.getOrNull()
                                    if (uri == null || uri.scheme != "https" ||
                                        !uri.host.orEmpty().equals(mainSiteHost, ignoreCase = true) ||
                                        (uri.port != -1 && uri.port != 443) ||
                                        uri.encodedAuthority.orEmpty().contains('@')) {
                                        FrembedVipDiagnostics.event("OUVERTURE_REFUSEE", "URL non HTTPS ou host différent")
                                        return false
                                    }
                                }
                                val popup = InputIsolatedWebView(browserContext)
                                unlockBrowser = popup
                                FrembedVipDiagnostics.stage("FENETRE_SECONDAIRE_CREEE", "CS3D=$desktopBrowser")
                                unlockCompleted = false
                                unlockClickAttempts = 0
                                lastUnlockClickAt = 0L
                                lastUnlockScanState = ""
                                try {
                                configureChildWindow(popup)
                                popup.webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        child: WebView?, childRequest: WebResourceRequest?,
                                    ): Boolean {
                                        val uri = childRequest?.url ?: return false
                                        val scheme = uri.scheme?.lowercase().orEmpty()
                                        if (scheme == "about" || scheme == "javascript") return false
                                        if (scheme != "https") {
                                            Log.i(TAG, "Navigation onglet VIP bloquée schéma=$scheme")
                                            return true
                                        }
                                        if (childRequest.isForMainFrame &&
                                            !uri.host.orEmpty().equals(mainSiteHost, ignoreCase = true)) {
                                            FrembedVipDiagnostics.event("NAVIGATION_BLOQUEE", "source=secondaire host=${uri.host} attendu=$mainSiteHost")
                                            Log.i(TAG, "Navigation onglet VIP hors site bloquée host=${uri.host} attendu=$mainSiteHost")
                                            return true
                                        }
                                        return false
                                    }

                                    override fun onPageStarted(child: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        super.onPageStarted(child, url, favicon)
                                        val uri = runCatching { Uri.parse(url) }.getOrNull()
                                        if (uri != null && uri.scheme != "about" &&
                                            (uri.scheme != "https" || !uri.host.orEmpty().equals(mainSiteHost, ignoreCase = true))) {
                                            FrembedVipDiagnostics.event("FENETRE_URL_REFUSEE", "source=secondaire host=${uri.host}")
                                            child?.stopLoading()
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        view?.evaluateJavascript(FrembedVipPopupBridge.childJs + ";\n" + muteMediaScript, null)
                                        FrembedVipDiagnostics.event("SECONDAIRE_CHARGEE", "host=${runCatching { Uri.parse(url).host }.getOrNull()}")
                                        Log.i(TAG, "Onglet VIP secondaire chargé host=${runCatching { Uri.parse(url).host }.getOrNull()}")
                                        if (view != null && FrembedVipDiagnostics.elapsedMs() >= 10_000L) {
                                            FrembedVipDiagnostics.capture("SECONDAIRE_CHARGEE_APRES_10S", view)
                                        }
                                        if (view != null) startUnlockScanner(view)
                                    }
                                }
                                popup.webChromeClient = object : WebChromeClient() {
                                    override fun onCreateWindow(
                                        view: WebView?, isDialog: Boolean, isUserGesture: Boolean, childMsg: Message?,
                                    ): Boolean {
                                        FrembedVipDiagnostics.event("POPUP_REFUSEE", "une ouverture a échappé au pont JS secondaire")
                                        Log.i(TAG, "Nouvelle fenêtre refusée depuis l'onglet de déverrouillage VIP")
                                        return false
                                    }

                                    override fun onCloseWindow(window: WebView?) {
                                        handler.post { destroyChild(window ?: popup) }
                                    }
                                }
                                attachHiddenWindow(popup)
                                popup.loadUrl(manualUrl)
                                FrembedVipDiagnostics.event("FENETRE_DIRECTE", "ouverture manuelle host=$mainSiteHost")
                                Log.i(TAG, "Nouvel onglet VIP ouvert sans fermer la WebView du film")
                                startUnlockScanner(popup)
                                return true
                                } catch (error: Exception) {
                                    destroyChild(popup)
                                    throw error
                                }
                            }

                            installPopupScript(view, FrembedVipPopupBridge.mainJs, "principale")
                            view.webChromeClient = object : WebChromeClient() {
                                override fun onCreateWindow(
                                    source: WebView?, isDialog: Boolean,
                                    isUserGesture: Boolean, resultMsg: Message?,
                                ): Boolean {
                                    FrembedVipDiagnostics.event("WINDOW_OPEN_NATIVE_REFUSE", "CS3D=$desktopBrowser phase=$vipPhase")
                                    return false
                                }
                            }
                            // Native popup creation is refused on all platforms.
                            // A real full-size viewport keeps the website's DOM, video
                            // loading and scripted clicks functional. alpha=0 does not
                            // stop the WebView from running, and index 0 guarantees that
                            // the CloudStream player and its controls stay above it.
                            // No toolbar, foreground promotion or visibility ticker.
                            if (desktopBrowser) {
                                // CS3D's RemoteBrowserHost supplies a hidden 1280x720
                                // WebView2 page. No dialog and no Android view window.
                                // Layout gives DOM controls a usable viewport while
                                // their click() remains an exact JavaScript action.
                                view.layout(0, 0, 1280, 720)
                                Log.i(TAG, "WebView VIP WebView2 distante lancée sans fenêtre")
                            } else {
                                val layout = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                if (showWebView) {
                                    parent!!.addView(view, layout)
                                    val button = Button(browserContext).apply {
                                        text = "Masquer"
                                        setOnClickListener {
                                            FrembedWebViewSettings.setVisible(false)
                                            view.alpha = 0.0f
                                            unlockBrowser?.alpha = 0.0f
                                            runCatching { (parent as? ViewGroup)?.removeView(this) }
                                            hideButton = null
                                            Log.i(TAG, "WebView VIP masquée par l'utilisateur")
                                        }
                                    }
                                    hideButton = button
                                    parent!!.addView(button, FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT,
                                        Gravity.TOP or Gravity.END,
                                    ))
                                    Log.i(TAG, "WebView VIP visible pour diagnostic, toucher désactivé")
                                } else {
                                    parent!!.addView(view, 0, layout)
                                    Log.i(TAG, "WebView VIP toujours invisible en arrière-plan, audio isolé")
                                }
                            }

                            val installScan = """
                                window.__frembedVipScan = function(phase, awaiting, previouslyVerified, previousLinkId, previousNextSignature, allowVipClick, nativeFallback) {
                                  const normalize = s => String(s || '').normalize('NFD')
                                    .replace(/[\u0300-\u036f]/g,'').toLowerCase().trim().replace(/\s+/g,' ');
                                  ${FrembedVipUnlockControls.selectorJs}
                                  const label = e => {
                                    // Plain text controls don't need a rendered-text/layout read.
                                    const text = e.childElementCount ? e.innerText : e.textContent;
                                    return normalize(text || e.textContent || e.value || e.getAttribute('aria-label') || '');
                                  };
                                  const visible = e => {
                                    const r=e.getBoundingClientRect();
                                    if(r.width<=4 || r.height<=4 || e.disabled || e.getAttribute('aria-disabled')==='true') return false;
                                    const st=getComputedStyle(e);
                                    return st.display!=='none' && st.visibility!=='hidden';
                                  };
                                  const active = e => e.getAttribute('aria-current')==='true' ||
                                    e.getAttribute('aria-selected')==='true' || e.getAttribute('aria-pressed')==='true' ||
                                    e.getAttribute('data-state')==='active' || e.getAttribute('data-state')==='checked' ||
                                    e.getAttribute('data-selected')==='true' ||
                                    e.classList.contains('active') || e.classList.contains('selected');
                                  const expectedSeason = ${request.season ?: 0}, expectedEpisode = ${request.episode ?: 0}, expectedTmdb = ${request.tmdbId};
                                  const candidates = Array.from(document.querySelectorAll(
                                    'button,[role="button"],[role="tab"],[role="option"],a,input[type="button"],input[type="submit"],[role="combobox"]'),
                                    e=>({e,t:label(e)}));
                                  const findControl = predicate => candidates.find(x=>predicate(x) && visible(x.e));
                                  const ids = window.__frembedVipIds || (window.__frembedVipIds = new WeakMap());
                                  const controlId = e => {
                                    if (!ids.has(e)) {
                                      window.__frembedVipNextId = (window.__frembedVipNextId || 0)+1;
                                      ids.set(e,String(window.__frembedVipNextId));
                                    }
                                    return ids.get(e);
                                  };
                                  const frames = expectedEpisode>0 || phase>0 ? Array.from(document.querySelectorAll('iframe[src]')) : [];
                                  const iframeStates = expectedEpisode>0 ? frames.map(e=>{
                                    try {
                                      const u = new URL(e.getAttribute('src'),location.href);
                                      if(!u.searchParams.has('sa') || !u.searchParams.has('ep'))return null;
                                      return {season:Number(u.searchParams.get('sa')),episode:Number(u.searchParams.get('ep')),
                                        tmdb:Number(u.searchParams.get('tmdb'))};
                                    } catch(_) { return null; }
                                  }).filter(Boolean) : [];
                                  const iframeState = expectedEpisode<=0 ? 'movie' :
                                    iframeStates.length && iframeStates.every(s=>s.season===expectedSeason &&
                                      s.episode===expectedEpisode && s.tmdb===expectedTmdb) ? 'match' :
                                    iframeStates.length ? 'mismatch' : 'none';
                                  // The actual player title (S01 · E03) is stronger evidence than a previously
                                  // selected card. Never allow a stale "episodeLocked" flag to hide a mismatch.
                                  const findPlayerBadge=()=>{
                                    const badges=document.querySelectorAll('span,small,strong,p,div');
                                    // The last visible matching badge is the one used by the player.
                                    for(let i=badges.length-1;i>=0;i--){
                                      const m=/^\s*s\s*0*(\d+)\s*[·:|\/\-]\s*e\s*0*(\d+)\s*$/i.exec(badges[i].textContent);
                                      if(m && visible(badges[i])) return {season:Number(m[1]),episode:Number(m[2])};
                                    }
                                    return null;
                                  };
                                  const playerBadge=expectedEpisode>0 ? findPlayerBadge() : null;
                                  const seasonNumber=t=>{const m=t.match(/^saison\s*0*(\d+)(?:\b|$)/);return m?Number(m[1]):null;};
                                  const seasonControls=expectedEpisode>0 ? candidates.filter(x=>
                                    x.t.length<65 && seasonNumber(x.t)!==null && visible(x.e)) : [];
                                  const selectedSeason=seasonControls.find(x=>active(x.e));
                                  const selectedSeasonNum=selectedSeason ? seasonNumber(selectedSeason.t) : null;
                                  const episodeControls=[];
                                  if(expectedEpisode>0) {
                                    for(const x of candidates){
                                      const m=/^e\s*0*(\d+)(?=\s|$)/.exec(x.t);
                                      if(m && visible(x.e)) episodeControls.push({e:x.e,t:x.t,number:Number(m[1])});
                                    }
                                  }
                                  const selectedEpisodes=episodeControls.filter(x=>/\ben lecture\b/.test(x.t)||active(x.e));
                                  const selectedEpisodeNum=selectedEpisodes.length ? selectedEpisodes[0].number : null;
                                  const targetEpisode=episodeControls.find(x=>x.number===expectedEpisode);
                                  const mismatch = expectedEpisode>0 && (
                                    (playerBadge && (playerBadge.season!==expectedSeason || playerBadge.episode!==expectedEpisode)) ||
                                    (selectedEpisodeNum!==null && selectedEpisodeNum!==expectedEpisode) ||
                                    (selectedSeasonNum!==null && selectedSeasonNum!==expectedSeason) ||
                                    iframeState==='mismatch');
                                  let selectionConfirmed=expectedEpisode<=0;
                                  const details = {pageReady:document.readyState==='complete',iframeState,playingEpisode:playerBadge ? playerBadge.episode : selectedEpisodeNum,
                                    playingSeason:playerBadge ? playerBadge.season : selectedSeasonNum,mismatched:Boolean(mismatch)};
                                  const inspect = $playerProbe;
                                  if (!window.__frembedVipMessageListenerV60) {
                                    window.__frembedVipMessageListenerV60 = true;
                                    window.addEventListener('message', event => {
                                      try {
                                        const d=event.data;
                                        if (!d || d.__frembedVipPlaybackV60 !== true ||
                                            d.tmdb !== String(expectedTmdb) || !d.playback || !d.playback.playing) return;
                                        const matched=[...document.querySelectorAll('iframe[src]')].some(frame => {
                                          if (event.source !== frame.contentWindow) return false;
                                          const u=new URL(frame.getAttribute('src'),location.href);
                                          return u.pathname === '/streaming/player' &&
                                            u.searchParams.get('tmdb') === String(expectedTmdb) &&
                                            (expectedEpisode<=0 ? u.searchParams.get('type') === 'movie' :
                                              u.searchParams.get('sa') === String(expectedSeason) &&
                                              u.searchParams.get('ep') === String(expectedEpisode));
                                        });
                                        if (matched) window.__frembedVipFramePlaybackV60={
                                          at:Date.now(), state:d.playback, source:event.source
                                        };
                                      } catch (_) {}
                                    }, false);
                                  }
                                  const playback = () => {
                                    if (!((phase===1 && awaiting===1) || phase===2)) return null;
                                    const here = inspect(window);
                                    if (here) return here;
                                    for (const frame of frames) {
                                      const state = inspect(frame.contentWindow);
                                      if (state) return state;
                                    }
                                    // Opaque-origin sandboxed frames cannot be inspected from
                                    // here. Their own document-start probe sends a validated
                                    // playback report through postMessage instead.
                                    const report=window.__frembedVipFramePlaybackV60;
                                    if (report && Date.now()-report.at<2000 &&
                                        frames.some(frame =>
                                          frame.contentWindow === report.source)) return report.state;
                                    return null;
                                  };
                                  const reply=x=>JSON.stringify(Object.assign({},details,{episodeReady:selectionConfirmed,player:playback()},x));
                                  const preciseClick=(e,step,reason)=>{
                                    const key=String(step)+':'+expectedSeason+':'+expectedEpisode;
                                    const attempts=window.__frembedVipClicks||(window.__frembedVipClicks=Object.create(null));
                                    const state=attempts[key]||(attempts[key]={last:0,count:0});
                                    const now=Date.now();
                                    if(state.last && now-state.last < $RETRY_EPISODE_MS) return reply({found:false,step:-5,reason:'selection_pending',domStep:step});
                                    state.last=now;state.count++;
                                    try { e.click(); return reply({found:true,step:-3,reason,domStep:step,attempt:state.count}); }
                                    catch(_){return reply({found:false,reason:'selection_click_failed',domStep:step});}
                                  };
                                  const clickCurrent = (e,step,extra={}) => {
                                    const key=controlId(e);
                                    if (!allowVipClick) return reply(Object.assign({found:true,step,
                                      controlId:key, clicked:false, reason:'waiting_to_retry'},extra));
                                    // Primary path: DOM click targets exactly the selected button.
                                    // It works when the button is outside the viewport, scrolled,
                                    // transformed, or displayed at a different density on Android.
                                    if (!nativeFallback) {
                                      try {
                                        e.click();
                                        return reply(Object.assign({found:true,step,clicked:true,
                                          clickMethod:'dom',controlId:key,reason:'vip_dom_clicked'},extra));
                                      } catch (error) {
                                        return reply({found:false,reason:'vip_dom_click_failed',
                                          step,controlId:key});
                                      }
                                    }
                                    // Only after DOM clicks failed to advance the site do we try
                                    // a physical touch. First scroll the SAME exact control to
                                    // the viewport, then remeasure its Android touch position.
                                    const r=e.getBoundingClientRect();
                                    if(r.bottom<=0 || r.top>=window.innerHeight ||
                                       r.right<=0 || r.left>=window.innerWidth) {
                                      e.scrollIntoView({block:'center',inline:'center',behavior:'instant'});
                                      return reply({found:false,reason:'scroll_to_control',step:-1});
                                    }
                                    const x=r.left+r.width/2, y=r.top+r.height/2;
                                    if(x<0 || y<0 || x>=window.innerWidth || y>=window.innerHeight)
                                      return reply({found:false,reason:'native_control_outside_viewport',step:-1});
                                    return reply(Object.assign({found:true,step,clicked:false,
                                      requiresNativeTap:true, clickMethod:'native',controlId:key,
                                      x,y,vw:window.innerWidth,vh:window.innerHeight},extra));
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
                                        const target=seasonControls.find(x=>seasonNumber(x.t)===expectedSeason);
                                        if(target) return preciseClick(target.e,4,'select_season');
                                        const menu=findControl(x=>x.e.getAttribute('role')==='combobox' || x.e.getAttribute('aria-haspopup')==='listbox');
                                        if(menu) return preciseClick(menu.e,5,'open_season_selector');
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
                                        const opener=findControl(x=>expandPattern.test(x.t));
                                        const expander=opener && opener.e;
                                        const collapseControl=findControl(x=>collapsePattern.test(x.t));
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
                                          (!state.opened && expandPattern.test(opener.t) &&
                                            (!state.baseline || episodeControls.length<=state.baseline));
                                        // Once an open list was observed, a momentarily missing
                                        // group of cards is NOT proof it closed. Require an explicit
                                        // closed attribute before clicking a possible toggle again.
                                        if(!definitelyClosed){
                                          return reply({found:false,reason:'episode_list_state_unknown',
                                            requested:expectedEpisode,attempts:state.attempts});
                                        }
                                        // Wait for React to render. The native stage deadline
                                        // bounds repeated requests to open an unchanged list.
                                        if(state.last && now-state.last<500){
                                          return reply({found:false,reason:'episode_list_expanding',
                                            requested:expectedEpisode,attempts:state.attempts});
                                        }
                                        state.opened=false;
                                        const outcome=JSON.parse(preciseClick(expander,6,'expand_episode_list'));
                                        if(outcome.step===-3){state.last=now;state.attempts++;state.requested=true;}
                                        return JSON.stringify(Object.assign(outcome,{expandAttempts:state.attempts}));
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
                                  const findVip=()=>findControl(x=>/^(lecteur vip|vip)$/.test(x.t)) ||
                                    findControl(x=>x.t==='lancer le lecteur vip' ||
                                      normalize(x.e.getAttribute('aria-label'))==='lancer le lecteur vip');
                                  const findInter=()=>{
                                    // Prefer a uniquely identified CTA linked to the progress
                                    // card, irrespective of button text or step counter.
                                    const matched=frembedVipFindUnlock();
                                    if(matched.state==='ready') {
                                      const control=candidates.find(x=>x.e===matched.element);
                                      if(control) return control;
                                    }
                                    if(matched.reason && matched.reason.startsWith('ambiguous-progress-card')) return null;
                                    // Older main player overlays have no labelled progress bar.
                                    // Keep a semantic fallback, without enumerating whole CTA phrases.
                                    return findControl(x=>x.t!=='' &&
                                      /(?:\bpub\b|publicit|debloqu|pass vip)/.test(x.t) &&
                                      !/^(?:lancer|lecteur)\s+(?:le\s+)?(?:lecteur\s+)?vip$/.test(x.t)) ||
                                      findControl(x=>x.t==='clique pour le lien' && controlId(x.e)!==previousLinkId) ||
                                      findControl(x=>x.t==='clique pour le lien');
                                  };
                                  // Two different "Clique pour le lien" controls are a DOM
                                  // transition, not proof merely because we already clicked.
                                  const findFinal=()=>findControl(x=>/^(lancer la video|regarder la video)$/.test(x.t)) ||
                                    (phase===2 || (phase===1 && awaiting===1) ?
                                      findControl(x=>x.t==='clique pour le lien' &&
                                        controlId(x.e)!==previousLinkId) : null);
                                  // After a tap, accept a newly visible next control or the
                                  // disappearance of the current control while the next remains.
                                  const nextControl = phase===0 ? findInter() : phase===1 ? findFinal() : null;
                                  const nextVisible = Boolean(nextControl);
                                  const nextSignature = nextControl ? controlId(nextControl.e)+':'+nextControl.t : '';
                                  const element=phase===0 ? findVip() : phase===1 ? findInter() : findFinal();
                                  if(awaiting===phase && nextVisible && (nextSignature!==previousNextSignature || !element))
                                    return reply({found:false,reason:'phase_confirmed',nextConfirmed:true,
                                      nextSignature});
                                  if(phase>=3) return reply({found:false,reason:'awaiting_hls'});
                                  if(!element) return reply({found:false,reason:'awaiting_phase_control',phase,nextVisible:false});
                                  return clickCurrent(element.e,phase,{nextVisible,nextSignature});
                                };
                            """.trimIndent()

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

                            fun evaluate(code: String, onResult: (String?) -> Unit) {
                                if (ended.get()) return
                                try {
                                    view.evaluateJavascript(code) { result -> if (!ended.get()) onResult(result) }
                                } catch (error: RuntimeException) {
                                    Log.w(TAG, "Lecture DOM interrompue", error)
                                    stalled("WebView indisponible")
                                }
                            }

                            fun readControls(onResult: (String?) -> Unit) {
                                val minClickDelay = if (phaseAttemptCount == 0) NEW_CONTROL_DELAY_MS else
                                    if (vipPhase == 2) RETRY_FINAL_MS else RETRY_VIP_MS
                                val maxClickAttempts = if (vipPhase == 2) 4 else 8
                                val popupBusy = vipPhase == 1 && (unlockBrowser != null || unlockCompleted)
                                val allowVipClick = !popupBusy && phaseAttemptCount < maxClickAttempts &&
                                    SystemClock.uptimeMillis() - lastTapAt >= minClickDelay
                                // Try exact-element DOM clicks first. Only use native screen
                                // coordinates if two DOM attempts did not advance the stage.
                                // The CS3D browser is remote and offscreen: physical tap
                                // coordinates cannot be trusted as Android viewport pixels.
                                // Its exact JS e.click() works independently of geometry.
                                val nativeFallback = !desktopBrowser && phaseAttemptCount >= 2
                                val call = "window.__frembedVipScan($vipPhase,$awaitingPhase,$episodeLocked," +
                                    "${JSONObject.quote(previousLinkControlId)},${JSONObject.quote(pendingNextSignature)}," +
                                    "$allowVipClick,$nativeFallback)"
                                val captureCall = """
                                  (() => {
                                    window.__frembedVipOpenEnabled = ${vipPhase == 1 && !unlockCompleted && unlockBrowser == null};
                                    const raw = $call;
                                    try {
                                      const result = JSON.parse(raw);
                                      result.popupRequests = (window.__frembedVipPopupRequests || []).splice(0,5);
                                      result.popupRejected = window.__frembedVipPopupRejected || 0;
                                      return JSON.stringify(result);
                                    } catch(_) { return raw; }
                                  })()
                                """.trimIndent()
                                // A new document has a new window. Install on first use in that
                                // document, including after a redirect between two polls.
                                // All platforms: install the window.open hook before the main-page
                                // click, so even blocked native popups can be created by us.
                                val popupHook = FrembedVipPopupBridge.mainJs + ";\n"
                                evaluate(popupHook + "(typeof window.__frembedVipScan === 'function' ? $captureCall : false)") { value ->
                                    if (value == "false") evaluate(popupHook + "$installScan\n$captureCall", onResult)
                                    else onResult(value)
                                }
                            }

                            val polling = object : Runnable {
                                private fun scheduleNext(scanMs: Long, acted: Boolean) {
                                    val floor = if (acted) MIN_POLL_MS else IDLE_POLL_MS
                                    val pollDelayMs = (scanMs * (if (acted) 1 else 4)).coerceIn(floor, MAX_POLL_MS)
                                    val remaining = deadline.remainingMs(SystemClock.uptimeMillis()).coerceAtLeast(0L)
                                    handler.postDelayed(this, minOf(pollDelayMs, remaining))
                                }

                                override fun run() {
                                    if (ended.get()) return
                                    val startedAt = SystemClock.uptimeMillis()
                                    if (deadline.remainingMs(startedAt) <= 0L) {
                                        stalled(deadline.waitingFor(startedAt))
                                        return
                                    }
                                    val startScan = deadline.beginScan(startedAt)
                                    // This callback stays armed even if the renderer never replies.
                                    handler.removeCallbacks(this)
                                    handler.postDelayed(this, deadline.remainingMs(startedAt))
                                    if (!startScan) return
                                    readControls { result ->
                                        deadline.endScan()
                                        handler.removeCallbacks(this)
                                        val now = SystemClock.uptimeMillis()
                                        val json = runCatching {
                                            JSONObject(JSONTokener(result).nextValue() as String)
                                        }.getOrNull()
                                        if (json == null) {
                                            FrembedVipDiagnostics.event("SCAN_MAIN_ILLISIBLE", "reponse vide ou non JSON")
                                            if (!loggedUnreadableDom) {
                                                loggedUnreadableDom = true
                                                Log.w(TAG, "Réponse DOM illisible, nouvelle lecture en attente")
                                            }
                                            scheduleNext(now - startedAt, acted = false)
                                            return@readControls
                                        }
                                        run {
                                            val requested = json.optJSONArray("popupRequests")
                                            val rejected = json.optInt("popupRejected", 0)
                                            if (rejected > lastMainRejectedPopups) {
                                                FrembedVipDiagnostics.event("WINDOW_OPEN_REFUSE", "hors site ou hors phase count=$rejected")
                                                lastMainRejectedPopups = rejected
                                            }
                                            if (requested != null) {
                                                for (index in 0 until requested.length()) {
                                                    val url = requested.optString(index)
                                                    val host = runCatching { Uri.parse(url).host }.getOrNull()
                                                    FrembedVipDiagnostics.event("WINDOW_OPEN_INTERCEPTE", "host=$host phase=$vipPhase")
                                                    if (vipPhase == 1 && !unlockCompleted && unlockBrowser == null) {
                                                        val opened = runCatching { openUnlockWindow(manualUrl = url) }
                                                            .onFailure { FrembedVipDiagnostics.failure("creation fenêtre directe: ${it.javaClass.simpleName}") }
                                                            .getOrDefault(false)
                                                        FrembedVipDiagnostics.event("WINDOW_OPEN_RESULTAT", "manuel=$opened host=$host")
                                                    }
                                                }
                                            }
                                        }
                                        val mainScanState = "phase=$vipPhase attente=$awaitingPhase step=${json.optInt("step", -1)} found=${json.optBoolean("found")} reason=${json.optString("reason")} next=${json.optBoolean("nextConfirmed")} popup=${unlockBrowser != null}"
                                        if (mainScanState != lastMainScanState) {
                                            lastMainScanState = mainScanState
                                            FrembedVipDiagnostics.event("SCAN_PRINCIPALE", mainScanState)
                                            if (FrembedVipDiagnostics.elapsedMs() >= 10_000L) {
                                                FrembedVipDiagnostics.capture("PRINCIPALE_DERNIER_ETAT", browser)
                                            }
                                        }
                                        if (request.type == "tv") {
                                            when (json.optString("iframeState")) {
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
                                        if (json.optBoolean("integrityFailure")) {
                                            Log.w(TAG, "Sélection perdue après le début du VIP: demandé " +
                                                "S${request.season} E${request.episode}, observé " +
                                                "S${json.optInt("playingSeason", -1)} " +
                                                "E${json.optInt("playingEpisode", -1)}")
                                            // Wrong episode is a failed attempt, not a reason to
                                            // stop all remaining VIP attempts. The strict selection
                                            // check stays active on every retry.
                                            stalled("mauvais épisode ou saison")
                                            return@readControls
                                        }
                                        // Never latch episodeReady from a prior scan. The DOM is
                                        // explicitly verified BEFORE allowing any VIP stage.
                                        if (vipPhase == 0 && request.type == "tv") {
                                            val ready = json.optBoolean("episodeReady") &&
                                                json.optBoolean("mismatched") == false
                                            if (ready && !episodeLocked) {
                                                episodeLocked = true
                                                episodeConfirmed.set(true)
                                                deadline.advance(Stage.EPISODE_SELECTED, now)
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
                                        val domStep = json.optInt("step", -1)
                                        var acted = domStep == -2 || domStep == -3 ||
                                            json.optString("reason") == "scroll_to_control"
                                        if (json.optBoolean("found") && domStep == -3) {
                                            val target = json.optInt("domStep", -1)
                                            Log.i(TAG, "Sélection DOM demandée : étape $target " +
                                                "S${request.season} E${request.episode}, " +
                                                "actuel E${json.optInt("playingEpisode", -1)}")
                                        }
                                        val player = json.optJSONObject("player")
                                        if (player?.optBoolean("playing") == true) {
                                            deadline.advance(Stage.PLAYING, now)
                                        } else if (player != null && awaitingPhase == 2) {
                                            deadline.advance(Stage.PLAYER, now)
                                        }
                                        if (maybeFinishPlayback(player)) return@readControls
                                        val nextConfirmed = json.optBoolean("nextConfirmed")
                                        // The site often needs several seconds after a click
                                        // for its next React state/ad link to appear. Once the
                                        // retry budget is exhausted, OBSERVE until the real stage
                                        // deadline, not immediately tear down a loading WebView.
                                        // A playing video is probed above on every scan.
                                        if (nextConfirmed && awaitingPhase == vipPhase && vipPhase in 0..1 &&
                                            (vipPhase != 1 || unlockCompleted) &&
                                            episodeLocked && episodeConfirmed.get()) {
                                            val done = vipPhase
                                            deadline.advance(if (done == 0) Stage.LINK else Stage.PLAY, now)
                                            vipPhase += 1
                                            awaitingPhase = -1
                                            phaseAttemptCount = 0
                                            pendingNextSignature = ""
                                            acted = true
                                            FrembedVipDiagnostics.stage("ETAPE_CONFIRMEE_$done", "nouvelle_phase=$vipPhase")
                                            Log.i(TAG, "VIP étape $done confirmée par le DOM -> étape $vipPhase")
                                        } else if (player?.optBoolean("playing") != true &&
                                            json.optBoolean("found") && episodeLocked &&
                                            episodeConfirmed.get() && json.optInt("step", -1) == vipPhase &&
                                            vipPhase in 0..2) {
                                            val step = vipPhase
                                            val controlId = json.optString("controlId", "")
                                            val domClicked = json.optBoolean("clicked") &&
                                                json.optString("clickMethod") == "dom"
                                            val nativeRequested = json.optBoolean("requiresNativeTap")
                                            var didClick = domClicked
                                            if (nativeRequested) {
                                                val vw = json.optDouble("vw", 0.0)
                                                val vh = json.optDouble("vh", 0.0)
                                                if (vw > 0 && vh > 0 && view.width > 0 && view.height > 0) {
                                                    val x = (json.optDouble("x", Double.NaN) * view.width / vw).toFloat()
                                                    val y = (json.optDouble("y", Double.NaN) * view.height / vh).toFloat()
                                                    if (x >= 0 && y >= 0 && x < view.width && y < view.height) {
                                                        dispatchTap(x, y)
                                                        didClick = true
                                                    }
                                                }
                                            }
                                            if (didClick) {
                                                lastTapAt = now
                                                if (awaitingPhase != step) {
                                                    val stage = when (step) {
                                                        0 -> Stage.VIP
                                                        1 -> Stage.LINK
                                                        else -> Stage.PLAY
                                                    }
                                                    deadline.advance(stage, now)
                                                    pendingNextSignature = json.optString("nextSignature", "")
                                                    if (step == 1) {
                                                        // Ignore pre-intermediate media, not the
                                                        // source generated by the confirmed click.
                                                        firstManifest.set(null)
                                                        masterManifest.set(null)
                                                        firstManifestAt.set(0L)
                                                        segmentObserved.set(false)
                                                        linkStepClicked.set(true)
                                                    }
                                                }
                                                awaitingPhase = step
                                                phaseAttemptCount++
                                                vipActivated.set(true)
                                                if (step == 1) previousLinkControlId = controlId
                                                FrembedVipDiagnostics.stage("CLIC_ETAPE_$step", "phase=$vipPhase prochaine=$awaitingPhase")
                                                Log.i(TAG, "VIP clic étape=$step méthode=" +
                                                    (if (domClicked) "DOM" else "touch secours") +
                                                    " tentative=$phaseAttemptCount, confirmation attendue")
                                                acted = true
                                            }
                                        }
                                        val reason = json.optString("reason")
                                        pageReadySince = if (json.optBoolean("pageReady")) pageReadySince ?: now else null
                                        val readySince = pageReadySince
                                        if (json.optBoolean("found")) seenControl = true
                                        if (reason == "expand_episode_list" || reason.startsWith("episode_list_")) expanding = true
                                        if (json.optBoolean("episodeReady")) expanding = false
                                        if (alternate != null && !seenControl && !expanding &&
                                            (request.type == "movie" || !episodeLocked) && readySince != null && now - readySince > 9_000L) {
                                            stalled("lecteur introuvable")
                                            return@readControls
                                        }
                                        if (reason == "episode_list_open") {
                                            deadline.advance(Stage.EPISODE_LIST, now)
                                        }
                                        scheduleNext(now - startedAt, acted)
                                    }
                                }
                            }
                            poll = polling
                            // Diagnostic à 10 secondes : capture des DEUX documents,
                            // même lorsqu'une popup attend sans être chargée.
                            diagnosticWatchdog = Runnable {
                                if (!ended.get() && !diagnosticCaptured) {
                                    diagnosticCaptured = true
                                    FrembedVipDiagnostics.failure("DELAI_10S phase=$vipPhase attente=$awaitingPhase secondaire=${unlockBrowser != null} terminee=$unlockCompleted tentativesPopup=$unlockClickAttempts")
                                    FrembedVipDiagnostics.capture("PRINCIPALE_APRES_10S", browser)
                                    FrembedVipDiagnostics.capture("SECONDAIRE_APRES_10S", unlockBrowser)
                                }
                            }
                            handler.postDelayed(diagnosticWatchdog!!,
                                (10_000L - FrembedVipDiagnostics.elapsedMs()).coerceAtLeast(0L))
                            view.loadUrl(pageUrl)
                            handler.postDelayed(polling, MIN_POLL_MS)
                        } catch (error: Exception) {
                            Log.e(TAG, "Impossible de lancer le navigateur VIP", error)
                            finish(null)
                        }
                    }
                    var page = firstPage
                    var previousPage: String? = null
                    var retryDelayMs = FIRST_RETRY_DELAY_MS
                    for (number in 1..MAX_ATTEMPTS) {
                        val alternate = pages.firstOrNull { it != page } ?: page
                        val result = attempt(page, alternate.takeIf { number < MAX_ATTEMPTS })
                        result.media?.let { return@withContext it }
                        val retryPage = result.retryPage ?: return@withContext null

                        // Give a page that reached the VIP player a second chance. After
                        // two consecutive failures there, try the title's other entry.
                        val nextPage = if (page == previousPage) alternate else retryPage
                        previousPage = page
                        page = nextPage
                        Log.i(TAG, "Relance VIP ${number + 1}/$MAX_ATTEMPTS dans ${retryDelayMs} ms")
                        delay(retryDelayMs)
                        retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_DELAY_MS)
                    }
                    null
                }
            }
        }
}
