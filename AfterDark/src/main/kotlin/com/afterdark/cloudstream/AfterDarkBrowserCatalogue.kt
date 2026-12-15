package com.afterdark.cloudstream

import android.app.Activity
import android.app.Dialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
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
 * The browser handles the site's Cloudflare verification on the published
 * AfterDark/GoStrm home page, then makes same-origin catalogue requests using
 * the verified session. The video player remains native.
 *
 * While Cloudflare verification is pending, the first-party WebView remains
 * attached and fully laid out but is kept transparent, non-focusable and
 * non-touchable so CloudStream stays interactive. The v110 deep Turnstile
 * locator is installed at document start in every frame, including the
 * cross-origin Cloudflare frame. It resolves the rendered checkbox geometry
 * and relays a native Android touch directly to the WebView.
 * Once a real JSON API response succeeds, the same browser session is kept
 * alive invisibly for subsequent catalogue/title requests.
 */
internal object AfterDarkBrowserCatalogue {
    private const val TAG = "AfterDarkBrowser"
    private const val TIMEOUT_MS = 240_000L
    private const val CHALLENGE_WAIT_MS = 170_000L
    private const val SECURITY_VERIFICATION_TIMEOUT_MS = 60_000L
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
    internal enum class CatalogueVerification { WAITING, VERIFIED, FAILED }
    @Volatile
    private var catalogueVerification: Pair<String, CatalogueVerification>? = null

    fun catalogueVerificationState(origin: String): CatalogueVerification =
        catalogueVerification?.takeIf { it.first == origin }?.second ?: CatalogueVerification.WAITING
    @Volatile
    private var catalogueFailure: Pair<String, String>? = null

    fun catalogueFailureMessage(origin: String): String? =
        catalogueFailure?.takeIf { it.first == origin }?.second

    suspend fun resetForRetry(origin: String) {
        val normalized = canonicalOrigin(origin) ?: return
        withContext(Dispatchers.Main) {
            if (session?.origin == normalized) session?.dispose()
            if (requestedVerificationOrigin == normalized) {
                requestedVerificationOrigin = null
                attemptedVerificationOrigin = null
            }
            if (catalogueVerification?.first == normalized) catalogueVerification = null
            if (catalogueFailure?.first == normalized) catalogueFailure = null
            Log.i(TAG, "Retry : ancienne WebView et état de vérification réinitialisés")
        }
    }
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
     * The resolver remains asynchronous; the verification WebView itself is
     * started in a transparent, input-pass-through background window.
     */
    fun startVerification(origin: String) {
        val normalized = canonicalOrigin(origin) ?: return
        handler.post {
            if (requestedVerificationOrigin != normalized) {
                requestedVerificationOrigin = normalized
                attemptedVerificationOrigin = null
                catalogueVerification = normalized to CatalogueVerification.WAITING
                catalogueFailure = null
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
            // The catalogue is now TMDB; retain this existing one-time API
            // request only as positive evidence of a valid first-party session.
            val valid = result != null && runCatching {
                AfterDarkCatalogue.parse(result, home = true).any { it.optString("title").isNotBlank() }
            }.getOrDefault(false)
            handler.post {
                if (requestedVerificationOrigin == origin) {
                    catalogueVerification = origin to if (valid) CatalogueVerification.VERIFIED else CatalogueVerification.FAILED
                }
            }
            if (valid) {
                catalogueFailure = null
                Log.i(TAG, "Vérification initiale validée : session GoStrm confirmée")
            } else {
                Log.w(TAG, "Vérification initiale non validée : accès GoStrm non confirmé, accueil TMDB bloqué")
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

    private fun cacheablePath(path: String): Boolean =
        path.startsWith("/api/explore/") || path.startsWith("/api/search?") ||
        path.startsWith("/api/titles/")

    suspend fun get(origin: String, path: String): String? {
        val normalized = canonicalOrigin(origin) ?: return null
        if (!allowedPath(path) || path.contains("..") || path.contains('\\') ||
            path.contains('#') || path.contains("//") || path.length > 2048) return null
        return withTimeoutOrNull(TIMEOUT_MS) {
            mutex.withLock {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<String?> { continuation ->
                        val owner = activity()
                        if (owner == null) {
                            Log.w(TAG, "Aucune activité CloudStream utilisable pour la WebView de vérification")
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
                            Log.w(TAG, "Création de la WebView de vérification impossible", error)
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

    private val turnstileDocumentStartScript = """
        (() => {
          // -------------------------------------------------
          // Passive Cloudflare/Turnstile error watcher.
          //
          // This is the ONLY thing that can request a verification
          // page reload. Merely seeing a checkbox never reloads.
          // -------------------------------------------------
          if (!window.__afterdarkCloudflareErrorWatcher) {
            window.__afterdarkCloudflareErrorWatcher = true;
          
            const extractCloudflareCode = value => {
              if (value == null) return null;
          
              let text;
              if (value instanceof Error) {
                text =
                  String(value.name || "") +
                  " " +
                  String(value.message || "");
              } else if (typeof value === "string") {
                text = value;
              } else {
                try {
                  text = JSON.stringify(value);
                } catch (_) {
                  text = String(value);
                }
              }
          
              const match = text.match(/\b(\d{6})\b/);
              return match ? match[1] : null;
            };
          
            const reportCloudflareError = (
              code,
              source,
              details
            ) => {
              let serialized = "";
          
              if (typeof details === "string") {
                serialized = details;
              } else {
                try {
                  serialized = JSON.stringify(details);
                } catch (_) {
                  serialized = String(details || "");
                }
              }
          
              try {
                window.AfterDarkNative.cloudflareError(
                  String(code || ""),
                  String(source || ""),
                  serialized.slice(0, 2000)
                );
              } catch (_) {}
            };
          
            window.addEventListener("error", event => {
              if (event instanceof ErrorEvent) {
                const text = [
                  event.message,
                  event.error && event.error.message,
                  event.filename
                ].filter(Boolean).join(" ");
          
                const looksLikeTurnstile =
                  /cloudflare\s*turnstile/i.test(text) ||
                  /challenges\.cloudflare\.com/i.test(text);
          
                const code = extractCloudflareCode(text);
          
                if (looksLikeTurnstile && code) {
                  reportCloudflareError(
                    code,
                    "window.error",
                    text
                  );
                }
          
                return;
              }
          
              const target = event.target;
              const src =
                (target && (target.src || target.href)) || "";
          
              if (
                typeof src === "string" &&
                src.includes("challenges.cloudflare.com")
              ) {
                reportCloudflareError(
                  "RESOURCE_LOAD_ERROR",
                  "resource-error",
                  src
                );
              }
            }, true);
          
            window.addEventListener(
              "unhandledrejection",
              event => {
                const reason = event.reason;
                const text =
                  reason instanceof Error
                    ? String(reason.name || "Error") +
                      ": " +
                      String(reason.message || "")
                    : String(reason);
          
                const code = extractCloudflareCode(text);
          
                if (
                  code &&
                  /cloudflare|turnstile/i.test(text)
                ) {
                  reportCloudflareError(
                    code,
                    "unhandledrejection",
                    text
                  );
                }
              }
            );
          
            window.addEventListener("message", event => {
              if (
                event.origin !==
                "https://challenges.cloudflare.com"
              ) {
                return;
              }
          
              const code =
                extractCloudflareCode(event.data);
          
              if (code) {
                reportCloudflareError(
                  code,
                  "cloudflare-postMessage",
                  event.data
                );
              }
            });
          }
          
          // -------------------------------------------------
          // Deep Turnstile locator + Android bridge relay.
          //
          // No cross-frame postMessage is used here.
          //
          // Flow:
          // Cloudflare frame finds control -> Android bridge ->
          // main frame resolves the Cloudflare iframe rectangle ->
          // Android dispatches the real WebView touch.
          // -------------------------------------------------
          if (!window.__afterdarkTrustedTurnstileLocator) {
            window.__afterdarkTrustedTurnstileLocator = true;
          
            const turnstileRoots = new Set();
            const turnstileLastRequest =
              new WeakMap();
          
            turnstileRoots.add(document);
          
            const turnstileDebug = message => {
              try {
                window.AfterDarkNative.turnstileDebug(
                  String(message || "")
                );
              } catch (_) {}
            };
          
            const currentTurnstileHost = () => {
              try {
                return String(
                  location.hostname || ""
                ).toLowerCase();
              } catch (_) {
                return "";
              }
            };
          
            const isCloudflareTurnstileFrame = () =>
              currentTurnstileHost() ===
                "challenges.cloudflare.com";
          
            turnstileDebug(
              "LOCATOR CHARGE frame=" +
              String(location.href || "")
            );
          
            /*
             * Log what Chromium actually generates from the
             * native WebView touch.
             */
            if (isCloudflareTurnstileFrame()) {
              for (
                const eventName of [
                  "pointerdown",
                  "pointerup",
                  "mousedown",
                  "mouseup",
                  "click"
                ]
              ) {
                window.addEventListener(
                  eventName,
                  event => {
                    if (!event) return;
          
                    const target =
                      event.target || null;
          
                    turnstileDebug(
                      "EVENT " +
                      eventName +
                      " isTrusted=" +
                      String(
                        event.isTrusted === true
                      ) +
                      " target=" +
                      String(
                        target &&
                        target.tagName || ""
                      ) +
                      " x=" +
                      String(
                        Math.round(
                          Number(
                            event.clientX || 0
                          ) * 100
                        ) / 100
                      ) +
                      " y=" +
                      String(
                        Math.round(
                          Number(
                            event.clientY || 0
                          ) * 100
                        ) / 100
                      )
                    );
                  },
                  true
                );
              }
            }
          
            /*
             * Capture CLOSED Shadow DOM roots created after
             * document-start.
             */
            try {
              const originalAttachShadow =
                Element.prototype.attachShadow;
          
              Element.prototype.attachShadow =
                function(init) {
                  const shadow =
                    originalAttachShadow.call(
                      this,
                      init
                    );
          
                  turnstileRoots.add(shadow);
          
                  turnstileDebug(
                    "SHADOW CAPTURE mode=" +
                    String(
                      init && init.mode
                        ? init.mode
                        : ""
                    ) +
                    " host=" +
                    String(this.tagName || "")
                  );
          
                  return shadow;
                };
          
              turnstileDebug(
                "Hook attachShadow installe"
              );
            } catch (error) {
              turnstileDebug(
                "attachShadow erreur " +
                String(error || "")
              );
            }
          
            const visibleTurnstileElement =
              element => {
                if (!element) return false;
          
                try {
                  const rect =
                    element.getBoundingClientRect();
                  const style =
                    getComputedStyle(element);
          
                  return (
                    rect.width > 0 &&
                    rect.height > 0 &&
                    style.display !== "none" &&
                    style.visibility !==
                      "hidden" &&
                    style.opacity !== "0"
                  );
                } catch (_) {
                  return false;
                }
              };
          
            const collectTurnstileRoots = () => {
              const queue =
                Array.from(turnstileRoots);
              const seen = new Set();
          
              while (queue.length) {
                const root = queue.shift();
          
                if (
                  !root ||
                  seen.has(root)
                ) {
                  continue;
                }
          
                seen.add(root);
                turnstileRoots.add(root);
          
                let elements = [];
          
                try {
                  elements =
                    root.querySelectorAll("*");
                } catch (_) {}
          
                for (const element of elements) {
                  try {
                    if (
                      element.shadowRoot &&
                      !seen.has(
                        element.shadowRoot
                      )
                    ) {
                      turnstileRoots.add(
                        element.shadowRoot
                      );
                      queue.push(
                        element.shadowRoot
                      );
                    }
                  } catch (_) {}
                }
              }
          
              return Array.from(
                turnstileRoots
              );
            };
          
            const turnstilePriority = element => {
              try {
                if (
                  element.matches(
                    'input[type="checkbox"]'
                  )
                ) return 0;
          
                if (
                  element.getAttribute(
                    "role"
                  ) === "checkbox"
                ) return 1;
          
                if (
                  String(
                    element.tagName || ""
                  ).toLowerCase() === "label"
                ) return 2;
          
                if (
                  String(
                    element.tagName || ""
                  ).toLowerCase() === "button"
                ) return 3;
          
                if (
                  element.getAttribute(
                    "role"
                  ) === "button"
                ) return 4;
              } catch (_) {}
          
              return 10;
            };
          
            const findTurnstileCandidates = () => {
              const result = [];
          
              for (
                const root of
                  collectTurnstileRoots()
              ) {
                let elements = [];
          
                try {
                  elements =
                    root.querySelectorAll(
                      [
                        'input[type="checkbox"]',
                        '[role="checkbox"]',
                        "label",
                        "button",
                        '[role="button"]'
                      ].join(",")
                    );
                } catch (_) {}
          
                for (const element of elements) {
                  if (
                    !visibleTurnstileElement(
                      element
                    )
                  ) {
                    continue;
                  }
          
                  const text = [
                    element.textContent,
                    element.getAttribute &&
                      element.getAttribute(
                        "aria-label"
                      ),
                    element.getAttribute &&
                      element.getAttribute(
                        "title"
                      )
                  ]
                    .filter(Boolean)
                    .join(" ")
                    .toLowerCase();
          
                  const checkbox =
                    (
                      element.matches &&
                      element.matches(
                        'input[type="checkbox"]'
                      )
                    ) ||
                    (
                      element.getAttribute &&
                      element.getAttribute(
                        "role"
                      ) === "checkbox"
                    );
          
                  const interesting =
                    checkbox ||
                    text.includes("verify") ||
                    text.includes(
                      "verification"
                    ) ||
                    text.includes(
                      "vérification"
                    ) ||
                    text.includes("human") ||
                    text.includes("humain") ||
                    text.includes(
                      "turnstile"
                    );
          
                  if (interesting) {
                    result.push(element);
                  }
                }
              }
          
              return Array.from(new Set(result))
                .sort((a, b) => {
                  const priority =
                    turnstilePriority(a) -
                    turnstilePriority(b);
          
                  if (priority !== 0) {
                    return priority;
                  }
          
                  try {
                    const aRect =
                      a.getBoundingClientRect();
                    const bRect =
                      b.getBoundingClientRect();
          
                    return (
                      aRect.width *
                        aRect.height -
                      bRect.width *
                        bRect.height
                    );
                  } catch (_) {
                    return 0;
                  }
                });
            };
          
            const describeTurnstile =
              element => {
                try {
                  const rect =
                    element.getBoundingClientRect();
          
                  return (
                    "tag=" +
                    String(
                      element.tagName || ""
                    ) +
                    " role=" +
                    String(
                      element.getAttribute &&
                      element.getAttribute(
                        "role"
                      ) || ""
                    ) +
                    " type=" +
                    String(
                      element.getAttribute &&
                      element.getAttribute(
                        "type"
                      ) || ""
                    ) +
                    " rect=" +
                    [
                      Math.round(
                        rect.x * 100
                      ) / 100,
                      Math.round(
                        rect.y * 100
                      ) / 100,
                      Math.round(
                        rect.width * 100
                      ) / 100,
                      Math.round(
                        rect.height * 100
                      ) / 100
                    ].join(",")
                  );
                } catch (_) {
                  return "description-error";
                }
              };
          
            /*
             * Runs only in the TOP frame.
             *
             * The top frame already captured its closed shadow
             * roots at document-start, so it can locate a
             * Cloudflare iframe even when that iframe is inside
             * a closed component shadow tree.
             */
            if (window === window.top) {
              window.__afterdarkResolveTurnstileCandidate =
                data => {
                  if (!data) {
                    return "NO_DATA";
                  }
          
                  const childX =
                    Number(data.x);
                  const childY =
                    Number(data.y);
                  const childW =
                    Number(
                      data.viewportWidth
                    );
                  const childH =
                    Number(
                      data.viewportHeight
                    );
          
                  if (
                    !Number.isFinite(childX) ||
                    !Number.isFinite(childY) ||
                    !Number.isFinite(childW) ||
                    !Number.isFinite(childH) ||
                    childW <= 0 ||
                    childH <= 0
                  ) {
                    return "BAD_CHILD_COORDS";
                  }
          
                  const frames = [];
          
                  for (
                    const root of
                      collectTurnstileRoots()
                  ) {
                    let values = [];
          
                    try {
                      values =
                        root.querySelectorAll(
                          "iframe,frame"
                        );
                    } catch (_) {}
          
                    for (const frame of values) {
                      if (
                        !frames.includes(frame)
                      ) {
                        frames.push(frame);
                      }
                    }
                  }
          
                  const cloudflareFrames =
                    frames
                      .map(frame => {
                        let src = "";
          
                        try {
                          src =
                            String(
                              frame.src ||
                              frame.getAttribute(
                                "src"
                              ) ||
                              ""
                            );
                        } catch (_) {}
          
                        let host = "";
          
                        try {
                          host =
                            new URL(
                              src,
                              location.href
                            ).hostname
                              .toLowerCase();
                        } catch (_) {}
          
                        let rect = null;
          
                        try {
                          rect =
                            frame
                              .getBoundingClientRect();
                        } catch (_) {}
          
                        if (
                          host !==
                            "challenges.cloudflare.com" ||
                          !rect ||
                          rect.width <= 0 ||
                          rect.height <= 0
                        ) {
                          return null;
                        }
          
                        // Prefer a frame whose rendered aspect
                        // and dimensions resemble the child
                        // viewport that reported the checkbox.
                        const widthRatio =
                          rect.width / childW;
                        const heightRatio =
                          rect.height / childH;
          
                        const score =
                          Math.abs(
                            Math.log(
                              Math.max(
                                widthRatio,
                                0.0001
                              )
                            )
                          ) +
                          Math.abs(
                            Math.log(
                              Math.max(
                                heightRatio,
                                0.0001
                              )
                            )
                          );
          
                        return {
                          frame,
                          src,
                          rect,
                          score
                        };
                      })
                      .filter(Boolean)
                      .sort(
                        (a, b) =>
                          a.score - b.score
                      );
          
                  const match =
                    cloudflareFrames[0] ||
                    null;
          
                  if (!match) {
                    turnstileDebug(
                      "TOP iframe Cloudflare introuvable " +
                      "frames=" +
                      String(frames.length)
                    );
                    return "NO_CF_IFRAME";
                  }
          
                  const rect = match.rect;
          
                  const mappedX =
                    rect.left +
                    childX *
                      rect.width /
                      childW;
          
                  const mappedY =
                    rect.top +
                    childY *
                      rect.height /
                      childH;
          
                  turnstileDebug(
                    "TOP RESOLVE child=" +
                    childX.toFixed(2) +
                    "," +
                    childY.toFixed(2) +
                    " childViewport=" +
                    childW.toFixed(2) +
                    "x" +
                    childH.toFixed(2) +
                    " iframe=" +
                    [
                      rect.left,
                      rect.top,
                      rect.width,
                      rect.height
                    ]
                      .map(value =>
                        Number(value)
                          .toFixed(2)
                      )
                      .join(",") +
                    " mapped=" +
                    mappedX.toFixed(2) +
                    "," +
                    mappedY.toFixed(2)
                  );
          
                  try {
                    window.AfterDarkNative
                      .turnstileNativeTap(
                        mappedX,
                        mappedY,
                        Number(
                          window.innerWidth
                        ),
                        Number(
                          window.innerHeight
                        ),
                        String(
                          data.sourceHref ||
                          ""
                        )
                      );
                  } catch (error) {
                    turnstileDebug(
                      "TOP native tap erreur " +
                      String(error || "")
                    );
                    return "NATIVE_TAP_ERROR";
                  }
          
                  return (
                    "OK:" +
                    mappedX.toFixed(2) +
                    "," +
                    mappedY.toFixed(2)
                  );
                };
            }
          
            const requestTurnstileNativeTap =
              element => {
                if (
                  !element ||
                  !isCloudflareTurnstileFrame()
                ) {
                  return false;
                }
          
                const now = Date.now();
                const lastRequest =
                  turnstileLastRequest.get(
                    element
                  ) || 0;
          
                if (
                  now - lastRequest < 1800
                ) {
                  return false;
                }
          
                turnstileLastRequest.set(
                  element,
                  now
                );
          
                let rect;
          
                try {
                  rect =
                    element.getBoundingClientRect();
                } catch (_) {
                  return false;
                }
          
                let x =
                  rect.left +
                  rect.width / 2;
                let y =
                  rect.top +
                  rect.height / 2;
                let tapStrategy =
                  "element-center";
                let tapOffsetX = 0.0;
                let tapOffsetY = 0.0;
          
                /*
                 * Pick a floating-point point inside the central
                 * half of a measured target rectangle.
                 *
                 * offsetX ∈ [-width/4, +width/4]
                 * offsetY ∈ [-height/4, +height/4]
                 *
                 * There is no fixed pixel coordinate here.
                 */
                const offsetPointInCentralHalf =
                  targetRect => {
                    const centerX =
                      targetRect.left +
                      targetRect.width / 2;
                    const centerY =
                      targetRect.top +
                      targetRect.height / 2;
          
                    const offsetX =
                      (
                        Math.random() * 2.0 -
                        1.0
                      ) *
                      (
                        targetRect.width /
                        4.0
                      );
          
                    const offsetY =
                      (
                        Math.random() * 2.0 -
                        1.0
                      ) *
                      (
                        targetRect.height /
                        4.0
                      );
          
                    return {
                      x: centerX + offsetX,
                      y: centerY + offsetY,
                      offsetX,
                      offsetY
                    };
                  };
          
                const elementTag =
                  String(
                    element.tagName || ""
                  ).toLowerCase();
          
                /*
                 * Fully geometry-driven checkbox targeting.
                 *
                 * No fixed X/Y coordinate and no absolute
                 * checkbox size threshold is used.
                 *
                 * We first resolve the label rectangle, then
                 * search its descendants for the visual box
                 * whose geometry best matches a checkbox:
                 * - square-ish
                 * - close to the label height
                 * - vertically centered
                 * - towards the left edge
                 *
                 * All scores are dimensionless ratios, so the
                 * result scales with CSS zoom, screen density,
                 * emulator resolution and iframe resizing.
                 */
                let labelElement = null;
          
                try {
                  if (elementTag === "label") {
                    labelElement = element;
                  } else if (element.closest) {
                    labelElement =
                      element.closest("label");
                  }
                } catch (_) {}
          
                const labelRect = (() => {
                  try {
                    if (labelElement) {
                      const value =
                        labelElement
                          .getBoundingClientRect();
          
                      if (
                        value.width > 0 &&
                        value.height > 0
                      ) {
                        return value;
                      }
                    }
                  } catch (_) {}
          
                  return rect;
                })();
          
                const labelWidth =
                  Math.max(
                    Number.EPSILON,
                    labelRect.width
                  );
                const labelHeight =
                  Math.max(
                    Number.EPSILON,
                    labelRect.height
                  );
                const labelCenterY =
                  labelRect.top +
                  labelRect.height / 2;
          
                let bestVisualBox = null;
                let bestVisualScore =
                  Number.POSITIVE_INFINITY;
          
                try {
                  const geometryCandidates = [];
          
                  if (labelElement) {
                    geometryCandidates.push(
                      labelElement
                    );
          
                    for (
                      const child of
                        labelElement
                          .querySelectorAll("*")
                    ) {
                      geometryCandidates.push(
                        child
                      );
                    }
                  } else {
                    geometryCandidates.push(
                      element
                    );
          
                    if (element.querySelectorAll) {
                      for (
                        const child of
                          element
                            .querySelectorAll("*")
                      ) {
                        geometryCandidates.push(
                          child
                        );
                      }
                    }
                  }
          
                  for (
                    const candidateBox of
                      geometryCandidates
                  ) {
                    let candidateRect;
          
                    try {
                      candidateRect =
                        candidateBox
                          .getBoundingClientRect();
                    } catch (_) {
                      continue;
                    }
          
                    if (
                      candidateRect.width <= 0 ||
                      candidateRect.height <= 0
                    ) {
                      continue;
                    }
          
                    /*
                     * Ignore anything whose box is effectively
                     * the whole label. Comparison is relative,
                     * not pixel-based.
                     */
                    const widthFraction =
                      candidateRect.width /
                      labelWidth;
                    const heightFraction =
                      candidateRect.height /
                      labelHeight;
          
                    if (
                      widthFraction > 0.8 &&
                      heightFraction > 0.8
                    ) {
                      continue;
                    }
          
                    const centerX =
                      candidateRect.left +
                      candidateRect.width / 2;
                    const centerY =
                      candidateRect.top +
                      candidateRect.height / 2;
          
                    /*
                     * Dimensionless score:
                     *
                     * squareError:
                     *   0 when width == height
                     *
                     * sizeError:
                     *   0 when box height == label height
                     *
                     * verticalError:
                     *   0 when vertically centered
                     *
                     * leftError:
                     *   0 at label's left edge
                     */
                    const squareError =
                      Math.abs(
                        Math.log(
                          candidateRect.width /
                          candidateRect.height
                        )
                      );
          
                    const sizeError =
                      Math.abs(
                        Math.log(
                          candidateRect.height /
                          labelHeight
                        )
                      );
          
                    const verticalError =
                      Math.abs(
                        centerY -
                        labelCenterY
                      ) /
                      labelHeight;
          
                    const leftError =
                      Math.max(
                        0,
                        centerX -
                        labelRect.left
                      ) /
                      labelWidth;
          
                    const score =
                      squareError * 2 +
                      sizeError +
                      verticalError +
                      leftError;
          
                    if (
                      Number.isFinite(score) &&
                      score <
                        bestVisualScore
                    ) {
                      bestVisualScore = score;
                      bestVisualBox =
                        candidateRect;
                    }
                  }
                } catch (error) {
                  turnstileDebug(
                    "Recherche geometry dynamique erreur: " +
                    String(error || "")
                  );
                }
          
                if (bestVisualBox) {
                  const point =
                    offsetPointInCentralHalf(
                      bestVisualBox
                    );
          
                  x = point.x;
                  y = point.y;
                  tapOffsetX =
                    point.offsetX;
                  tapOffsetY =
                    point.offsetY;
          
                  tapStrategy =
                    "dynamic-visual-box-offset";
          
                  turnstileDebug(
                    "Case visuelle dynamique: " +
                    [
                      bestVisualBox.x,
                      bestVisualBox.y,
                      bestVisualBox.width,
                      bestVisualBox.height
                    ]
                      .map(value =>
                        Number(value)
                          .toFixed(2)
                      )
                      .join(",") +
                    " score=" +
                    bestVisualScore.toFixed(4) +
                    " offset=" +
                    tapOffsetX.toFixed(3) +
                    "," +
                    tapOffsetY.toFixed(3)
                  );
                } else if (
                  labelRect.width > 0 &&
                  labelRect.height > 0
                ) {
                  /*
                   * Pure layout fallback.
                   *
                   * The checkbox region is inferred as a square
                   * whose side is the current label height.
                   * Its center therefore depends only on the
                   * measured layout:
                   *
                   * x = label.left + label.height / 2
                   * y = label.top  + label.height / 2
                   *
                   * No pixel coordinate is hardcoded.
                   */
                  const inferredSide =
                    Math.min(
                      labelRect.height,
                      labelRect.width
                    );
          
                  const inferredRect = {
                    left:
                      labelRect.left,
                    top:
                      labelRect.top +
                      (
                        labelRect.height -
                        inferredSide
                      ) / 2,
                    width:
                      inferredSide,
                    height:
                      inferredSide
                  };
          
                  const point =
                    offsetPointInCentralHalf(
                      inferredRect
                    );
          
                  x = point.x;
                  y = point.y;
                  tapOffsetX =
                    point.offsetX;
                  tapOffsetY =
                    point.offsetY;
          
                  tapStrategy =
                    "dynamic-label-square-offset";
          
                  turnstileDebug(
                    "Case déduite dynamiquement du label: " +
                    "label=" +
                    [
                      labelRect.x,
                      labelRect.y,
                      labelRect.width,
                      labelRect.height
                    ]
                      .map(value =>
                        Number(value)
                          .toFixed(2)
                      )
                      .join(",") +
                    " inferredSide=" +
                    inferredSide.toFixed(2) +
                    " offset=" +
                    tapOffsetX.toFixed(3) +
                    "," +
                    tapOffsetY.toFixed(3)
                  );
                }
          
                turnstileDebug(
                  "CANDIDAT " +
                  describeTurnstile(
                    element
                  ) +
                  " strategy=" +
                  tapStrategy +
                  " tap=" +
                  x.toFixed(3) +
                  "," +
                  y.toFixed(3) +
                  " offset=" +
                  tapOffsetX.toFixed(3) +
                  "," +
                  tapOffsetY.toFixed(3)
                );
          
                try {
                  window.AfterDarkNative
                    .turnstileFrameCandidate(
                      x,
                      y,
                      Number(
                        window.innerWidth
                      ),
                      Number(
                        window.innerHeight
                      ),
                      String(
                        location.href || ""
                      )
                    );
          
                  turnstileDebug(
                    "CANDIDAT envoye au bridge Android"
                  );
          
                  return true;
                } catch (error) {
                  turnstileDebug(
                    "bridge candidat erreur " +
                    String(error || "")
                  );
                  return false;
                }
              };
          
            let lastTurnstileSummary = "";
          
            const scanTurnstile = () => {
              if (
                !isCloudflareTurnstileFrame()
              ) {
                return;
              }
          
              const candidates =
                findTurnstileCandidates();
          
              let totalElements = 0;
              let buttons = 0;
              let checkboxes = 0;
          
              for (
                const root of turnstileRoots
              ) {
                try {
                  totalElements +=
                    root.querySelectorAll(
                      "*"
                    ).length;
          
                  buttons +=
                    root.querySelectorAll(
                      "button"
                    ).length;
          
                  checkboxes +=
                    root.querySelectorAll(
                      'input[type="checkbox"],' +
                      '[role="checkbox"]'
                    ).length;
                } catch (_) {}
              }
          
              const summary =
                "SCAN roots=" +
                turnstileRoots.size +
                " elements=" +
                totalElements +
                " buttons=" +
                buttons +
                " checkboxes=" +
                checkboxes +
                " candidates=" +
                candidates.length +
                " viewport=" +
                String(
                  window.innerWidth
                ) +
                "x" +
                String(
                  window.innerHeight
                );
          
              if (
                summary !==
                lastTurnstileSummary
              ) {
                lastTurnstileSummary =
                  summary;
                turnstileDebug(summary);
              }
          
              const candidate =
                candidates[0] || null;
          
              if (candidate) {
                requestTurnstileNativeTap(
                  candidate
                );
              }
            };
          
            const startTurnstileScanner = () => {
              scanTurnstile();
          
              try {
                const observer =
                  new MutationObserver(
                    scanTurnstile
                  );
          
                observer.observe(
                  document.documentElement,
                  {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: [
                      "class",
                      "style",
                      "role",
                      "type",
                      "aria-label",
                      "disabled"
                    ]
                  }
                );
          
                window
                  .__afterdarkTurnstileObserver =
                    observer;
              } catch (error) {
                turnstileDebug(
                  "MutationObserver erreur " +
                  String(error || "")
                );
              }
          
              window
                .__afterdarkTurnstilePoller =
                  setInterval(
                    scanTurnstile,
                    500
                  );
            };
          
            if (document.documentElement) {
              startTurnstileScanner();
            } else {
              document.addEventListener(
                "DOMContentLoaded",
                startTurnstileScanner,
                { once: true }
              );
            }
          }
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

    private class Session(val activity: Activity, val origin: String) {
        private val siteHost: String = Uri.parse(origin).host!!.lowercase()
        private val cookieManager = CookieManager.getInstance()
        private val web = WebView(activity)
        private var dialog: Dialog? = null
        private val cloudflareErrorReloadInProgress = AtomicBoolean(false)
        private val turnstileNativeTapInProgress = AtomicBoolean(false)
        private var pageReady = false
        private var mainFrameHttpStatus = 0
        private var mainFrameIsChallenge = false
        private var mainFrameRay: String? = null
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
            var securityVerificationAtMs = 0L
            var securityHeadingCheckInFlight = false
            var passiveRetries = 0
        }

        /**
         * Keep the verification browser rendered but permanently invisible and
         * impossible for the user to focus/touch. This is intentionally NOT
         * View.GONE: Turnstile still needs a measured viewport and active frames.
         *
         * The dialog window is transparent and input-transparent, so Android TV
         * remote / touch / keyboard events keep going to CloudStream underneath.
         * Native Turnstile taps are dispatched directly with dispatchTouchEvent().
         */
        private fun keepVerificationInBackground() {
            if (closed) return
            web.visibility = View.VISIBLE
            web.alpha = 0.0f
            web.isClickable = false
            web.isLongClickable = false
            web.isFocusable = false
            web.isFocusableInTouchMode = false
            web.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            dialog?.window?.let { window ->
                window.setDimAmount(0f)
                window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                window.addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                )
                // Keep the window itself fully attached/renderable. Only the
                // WebView pixels are transparent. A zero-alpha Window can be
                // aggressively optimized by some Android/WebView builds.
                window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val attributes = window.attributes
                attributes.alpha = 1.0f
                attributes.width = ViewGroup.LayoutParams.MATCH_PARENT
                attributes.height = ViewGroup.LayoutParams.MATCH_PARENT
                window.attributes = attributes
            }
        }

        private fun showVerificationUi() {
            keepVerificationInBackground()
            Log.i(TAG, "Vérification Cloudflare maintenue invisible en arrière-plan sur $origin")
        }

        private fun hideVerificationUi() {
            keepVerificationInBackground()
            Log.i(TAG, "Session validée : WebView invisible conservée en arrière-plan")
        }

        private fun resolveTurnstileCandidateFromFrame(
            childX: Double,
            childY: Double,
            childViewportWidth: Double,
            childViewportHeight: Double,
            sourceHref: String?,
        ) {
            if (closed || pending == null || cloudflareErrorReloadInProgress.get()) return
            val href = sourceHref.orEmpty()
            if (!href.startsWith("https://challenges.cloudflare.com/", ignoreCase = true)) {
                Log.w(TAG, "Candidat Turnstile ignoré: frame non Cloudflare: $href")
                return
            }
            if (!childX.isFinite() || !childY.isFinite() ||
                !childViewportWidth.isFinite() || !childViewportHeight.isFinite() ||
                childViewportWidth <= 0.0 || childViewportHeight <= 0.0
            ) {
                Log.w(TAG, "Candidat Turnstile invalide: point=($childX,$childY) " +
                    "viewport=($childViewportWidth,$childViewportHeight)")
                return
            }
            web.post {
                if (closed) return@post
                val hrefJson = JSONObject.quote(href)
                web.evaluateJavascript(
                    """
                    (() => {
                      const resolver = window.__afterdarkResolveTurnstileCandidate;
                      if (typeof resolver !== "function") return "NO_TOP_RESOLVER";
                      try {
                        return String(resolver({
                          x: $childX,
                          y: $childY,
                          viewportWidth: $childViewportWidth,
                          viewportHeight: $childViewportHeight,
                          sourceHref: $hrefJson
                        }));
                      } catch (error) {
                        return "TOP_RESOLVER_ERROR:" + String(error || "");
                      }
                    })();
                    """.trimIndent(),
                ) { result ->
                    Log.i(TAG, "Résolution Turnstile top-frame: ${result.orEmpty().take(1000)}")
                }
            }
        }

        private fun dispatchTurnstileNativeTap(
            cssX: Double,
            cssY: Double,
            viewportWidth: Double,
            viewportHeight: Double,
            sourceHref: String?,
        ) {
            if (closed || pending == null || cloudflareErrorReloadInProgress.get() ||
                !turnstileNativeTapInProgress.compareAndSet(false, true)
            ) return
            val href = sourceHref.orEmpty()
            if (!href.startsWith("https://challenges.cloudflare.com/", ignoreCase = true)) {
                turnstileNativeTapInProgress.set(false)
                Log.w(TAG, "Tap Turnstile ignoré: frame non Cloudflare: $href")
                return
            }
            web.post {
                if (closed || web.width <= 0 || web.height <= 0) {
                    turnstileNativeTapInProgress.set(false)
                    return@post
                }
                val viewportW = viewportWidth.takeIf { it.isFinite() && it > 0.0 }
                    ?: web.width.toDouble()
                val viewportH = viewportHeight.takeIf { it.isFinite() && it > 0.0 }
                    ?: web.height.toDouble()
                val localX = (cssX * web.width.toDouble() / viewportW).toFloat()
                val localY = (cssY * web.height.toDouble() / viewportH).toFloat()
                if (!localX.isFinite() || !localY.isFinite() || localX < 0f || localY < 0f ||
                    localX > web.width.toFloat() || localY > web.height.toFloat()
                ) {
                    turnstileNativeTapInProgress.set(false)
                    Log.w(TAG, "Coordonnées Turnstile hors WebView: css=($cssX,$cssY) " +
                        "viewport=($viewportW,$viewportH) view=${web.width}x${web.height} " +
                        "local=($localX,$localY)")
                    return@post
                }
                val downTime = SystemClock.uptimeMillis()
                val down = MotionEvent.obtain(
                    downTime, downTime, MotionEvent.ACTION_DOWN, localX, localY, 0,
                ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                val downHandled = runCatching { web.dispatchTouchEvent(down) }.getOrDefault(false)
                down.recycle()
                val pressDurationMs = kotlin.random.Random.nextLong(45L, 61L)
                web.postDelayed({
                    val upTime = SystemClock.uptimeMillis()
                    val up = MotionEvent.obtain(
                        downTime, upTime, MotionEvent.ACTION_UP, localX, localY, 0,
                    ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    val upHandled = runCatching { web.dispatchTouchEvent(up) }.getOrDefault(false)
                    up.recycle()
                    Log.i(TAG, "Tap Turnstile natif envoyé: css=($cssX,$cssY) " +
                        "viewport=($viewportW,$viewportH) local=($localX,$localY) " +
                        "DOWN=$downHandled UP=$upHandled press=${pressDurationMs}ms frame=$href")
                    web.postDelayed({ turnstileNativeTapInProgress.set(false) }, 650L)
                }, pressDurationMs)
            }
        }

        private fun reloadForCloudflareError(code: String?, source: String?, details: String?) {
            if (closed || pending == null ||
                !cloudflareErrorReloadInProgress.compareAndSet(false, true)
            ) return
            Log.w(TAG, "Erreur Cloudflare détectée, reload: code=${code.orEmpty()} " +
                "source=${source.orEmpty()} details=${details.orEmpty().take(500)}")
            web.post {
                if (!closed) {
                    showVerificationUi()
                    web.reload()
                } else {
                    cloudflareErrorReloadInProgress.set(false)
                }
            }
        }

        init {
            web.apply {
                setBackgroundColor(Color.TRANSPARENT)
                visibility = View.VISIBLE
                alpha = 0.0f
                isClickable = false
                isLongClickable = false
                isFocusable = false
                isFocusableInTouchMode = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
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

            val (nativeMuted, documentMuted) = configureAudio(web)
            Log.i(TAG, "Audio WebView: natif=$nativeMuted documentStart=$documentMuted " +
                "secoursJS=true gesteMediaRequis=${web.settings.mediaPlaybackRequiresUserGesture}")

            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(web, true)

            web.addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun turnstileDebug(message: String?) {
                        Log.i(TAG, "Turnstile JS: ${message.orEmpty().take(1000)}")
                    }

                    @JavascriptInterface
                    fun turnstileFrameCandidate(
                        childX: Double,
                        childY: Double,
                        childViewportWidth: Double,
                        childViewportHeight: Double,
                        sourceHref: String?,
                    ) {
                        handler.post {
                            resolveTurnstileCandidateFromFrame(
                                childX, childY, childViewportWidth, childViewportHeight, sourceHref,
                            )
                        }
                    }

                    @JavascriptInterface
                    fun turnstileNativeTap(
                        cssX: Double,
                        cssY: Double,
                        viewportWidth: Double,
                        viewportHeight: Double,
                        sourceHref: String?,
                    ) {
                        handler.post {
                            dispatchTurnstileNativeTap(
                                cssX, cssY, viewportWidth, viewportHeight, sourceHref,
                            )
                        }
                    }

                    @JavascriptInterface
                    fun cloudflareError(code: String?, source: String?, details: String?) {
                        handler.post { reloadForCloudflareError(code, source, details) }
                    }
                },
                "AfterDarkNative",
            )

            val frameDetectorInstalled = runCatching {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    false
                } else {
                    WebViewCompat.addDocumentStartJavaScript(
                        web,
                        turnstileDocumentStartScript,
                        setOf("*"),
                    )
                    true
                }
            }.getOrElse { error ->
                Log.e(TAG, "Impossible d'installer le détecteur Turnstile multi-frame", error)
                false
            }
            if (frameDetectorInstalled) {
                Log.i(TAG, "Locator Turnstile v110 + relay Android installé dans toutes les frames")
            } else {
                Log.w(TAG, "Locator Turnstile v110 indisponible : navigateur de vérification reste invisible")
            }

            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    if (request?.isForMainFrame != true) return false
                    val uri = request.url
                    return uri.scheme != "https" || uri.host?.lowercase() != siteHost
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    navigationEpoch++
                    pageReady = false
                    mainFrameHttpStatus = 0
                    mainFrameIsChallenge = false
                    mainFrameRay = null
                    pending?.apply {
                        launched = false
                        responseInFlight = false
                        waitingChallenge = false
                        challengeAtMs = 0L
                        securityVerificationAtMs = 0L
                        securityHeadingCheckInFlight = false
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
                    cloudflareErrorReloadInProgress.set(false)
                    if (!documentMuted) injectMute(view)
                    val uri = runCatching { Uri.parse(url) }.getOrNull()
                    pageReady = uri?.scheme == "https" && uri.host?.lowercase() == siteHost
                    if (pageReady && mainFrameHttpStatus in 400..599) {
                        val code = mainFrameHttpStatus
                        if (mainFrameIsChallenge) {
                            pending?.apply {
                                waitingChallenge = true
                                challengeAtMs = SystemClock.elapsedRealtime()
                                clearanceAtChallenge = clearance()
                            }
                            Log.w(TAG, "Page principale HTTP $code : challenge confirmé ; attente de la navigation suivante")
                        } else {
                            pageReady = false
                            val ray = mainFrameRay?.takeIf { it.isNotBlank() }?.let { " (Ray $it)" }.orEmpty()
                            catalogueFailure = origin to "GoStrm : page principale refusée HTTP $code$ray"
                            Log.w(TAG, "Page principale HTTP $code : blocage, aucune requête API supplémentaire")
                            pending?.let { finish(it, null, keepSession = false) }
                        }
                    } else if (pageReady) {
                        pending?.let(::launchFetch)
                    }
                }

                override fun onReceivedError(
                    view: WebView?, request: WebResourceRequest?, error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true) {
                        Log.w(TAG, "WebView réseau : ${error?.errorCode}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?, request: WebResourceRequest?, response: WebResourceResponse?,
                ) {
                    if (request?.isForMainFrame == true) {
                        val code = response?.statusCode ?: 0
                        val headers = response?.responseHeaders.orEmpty()
                        mainFrameHttpStatus = code
                        mainFrameIsChallenge = headers.entries.any { (key, value) ->
                            key.equals("cf-mitigated", ignoreCase = true) &&
                                value.equals("challenge", ignoreCase = true)
                        }
                        mainFrameRay = headers.entries.firstOrNull {
                            it.key.equals("cf-ray", ignoreCase = true)
                        }?.value?.take(120)
                        Log.w(TAG, "WebView navigation HTTP $code " +
                            "cf-mitigated=${if (mainFrameIsChallenge) "challenge" else "absent"} " +
                            "cf-ray=${mainFrameRay.orEmpty()}")
                    }
                }
            }

            web.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                    resultMsg: android.os.Message?,
                ): Boolean = false
            }

            // Keep a full-size, measured WebView attached to an input-transparent
            // dialog. No controls are exposed to the user and the dialog cannot
            // be cancelled through Back/remote input.
            val root = FrameLayout(activity).apply {
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = false
                isFocusable = false
                addView(
                    web,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

            dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
                setContentView(root)
                setCancelable(false)
                setCanceledOnTouchOutside(false)
                setOnDismissListener { if (!closed) dispose() }
                show()
                window?.apply {
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    setDimAmount(0f)
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    addFlags(
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    )
                    setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            }
            keepVerificationInBackground()
            web.loadUrl("$origin/")
            Log.i(TAG, "WebView de vérification invisible lancée en arrière-plan sur $origin")
        }

        private fun clearance(): String? = cookieManager.getCookie("$origin/")
            ?.split(';')?.map(String::trim)?.firstOrNull { it.startsWith("cf_clearance=") }

        fun request(path: String, continuation: kotlinx.coroutines.CancellableContinuation<String?>) {
            if (closed) {
                if (continuation.isActive) continuation.resume(null)
                return
            }
            val now = SystemClock.elapsedRealtime()
            val cached = if (cacheablePath(path)) cache[path] else null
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
                  fetch($quotedPath, {credentials:'include',cache:${if (cacheablePath(p.path)) "'default'" else "'no-store'"},headers:{Accept:'application/json,application/x-ndjson;q=0.9'}})
                    .then(async r=>({status:r.status,type:r.headers.get('content-type')||'',
                      mitigated:r.headers.get('cf-mitigated')||'',
                      ray:r.headers.get('cf-ray')||'',text:await r.text()}))
                    .then(v=>{window.__afterdarkResponses[id]=v;})
                    .catch(()=>{window.__afterdarkResponses[id]={status:0,type:'',text:''};});
                })();
            """.trimIndent()
            Log.i(TAG, "WebView fetch ${p.path.substringBefore('?')} (sans recharger la page)")
            web.evaluateJavascript(script, null)
        }

        private fun checkSecurityVerificationHeading(p: Pending) {
            if (closed || pending !== p || !p.waitingChallenge || !pageReady ||
                p.securityVerificationAtMs > 0L || p.securityHeadingCheckInFlight
            ) return
            p.securityHeadingCheckInFlight = true
            val script = """
                (() => {
                  const expected = "Vérification de sécurité en cours";
                  const normalize = value => String(value || "").replace(/\s+/g, " ").trim();
                  const visible = element => {
                    if (!element) return false;
                    try {
                      const style = getComputedStyle(element);
                      const rect = element.getBoundingClientRect();
                      return style.display !== "none" &&
                        style.visibility !== "hidden" &&
                        Number(style.opacity || "1") !== 0 &&
                        rect.width > 0 && rect.height > 0;
                    } catch (_) {
                      return false;
                    }
                  };
                  const exact = document.querySelector("h2#_d34e0dd850a37ae075b118b1");
                  if (visible(exact) && normalize(exact.textContent) === expected) return true;
                  // Keep the text as the semantic fallback in case the site's hashed id/class changes.
                  return Array.from(document.querySelectorAll("h2")).some(
                    element => visible(element) && normalize(element.textContent) === expected
                  );
                })();
            """.trimIndent()
            web.evaluateJavascript(script) { result ->
                p.securityHeadingCheckInFlight = false
                if (closed || pending !== p || !p.waitingChallenge) return@evaluateJavascript
                if (result == "true" && p.securityVerificationAtMs == 0L) {
                    p.securityVerificationAtMs = SystemClock.elapsedRealtime()
                    Log.w(
                        TAG,
                        "Écran 'Vérification de sécurité en cours' détecté : " +
                            "timeout Cloudflare fixé à 60 secondes complètes à partir de maintenant",
                    )
                }
            }
        }

        private fun startPoller() {
            if (poller != null) return
            val task = object : Runnable {
                override fun run() {
                    val p = pending ?: run { poller = null; return }
                    if (closed) { poller = null; return }
                    if (p.waitingChallenge && pageReady) {
                        checkSecurityVerificationHeading(p)
                        val currentClearance = clearance()
                        if (currentClearance != null && currentClearance != p.clearanceAtChallenge &&
                            p.passiveRetries < MAX_PASSIVE_RETRIES) {
                            p.passiveRetries++
                            p.waitingChallenge = false
                            p.launched = false
                            p.securityVerificationAtMs = 0L
                            p.securityHeadingCheckInFlight = false
                            Log.i(TAG, "Cloudflare : nouvelle session reconnue, essai passif ${p.passiveRetries}")
                            launchFetch(p)
                        } else {
                            val now = SystemClock.elapsedRealtime()
                            if (p.securityVerificationAtMs > 0L) {
                                if (now - p.securityVerificationAtMs >= SECURITY_VERIFICATION_TIMEOUT_MS) {
                                    Log.w(
                                        TAG,
                                        "Cloudflare : écran de vérification de sécurité présent depuis 60 secondes, délai dépassé",
                                    )
                                    finish(p, null, keepSession = false)
                                    return
                                }
                            } else if (p.challengeAtMs > 0L &&
                                now - p.challengeAtMs >= CHALLENGE_WAIT_MS
                            ) {
                                Log.w(TAG, "Cloudflare : délai de vérification interactive dépassé")
                                finish(p, null, keepSession = false)
                                return
                            }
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
            val ray = response.optString("ray").take(120)
            if (status in 200..299 && body.isNotEmpty() && body.length <= 2_500_000 &&
                (mime.contains("json", ignoreCase = true) || body.trimStart().startsWith("{") || body.trimStart().startsWith("["))) {
                verified = true
                if (cacheablePath(p.path)) {
                    cache[p.path] = Cached(body, SystemClock.elapsedRealtime())
                    while (cache.size > 48) cache.remove(cache.keys.first())
                }
                hideVerificationUi()
                Log.i(TAG, "JSON reçu : HTTP $status, vérification validée et session conservée")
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
                showVerificationUi()
                Log.w(TAG, "HTTP $status depuis WebView : challenge Cloudflare détecté, " +
                    "WebView invisible + locator Turnstile v110 actif")
                return
            }
            if (status != 0) {
                if (p.path == "/api/explore/films") {
                    val suffix = ray.takeIf { it.isNotBlank() }?.let { " (Ray $it)" }.orEmpty()
                    catalogueFailure = origin to "GoStrm : accès API refusé HTTP $status$suffix"
                }
                Log.w(TAG, "WebView JSON indisponible HTTP $status cf-ray=$ray " +
                    "cf-mitigated=${response.optString("mitigated")}")
                finish(p, null, keepSession = verified)
                return
            }
            // No foreground error dialog in silent/background mode.
            if (p.path == "/api/explore/films") {
                catalogueFailure = origin to "GoStrm : erreur réseau dans la WebView"
            }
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
            cloudflareErrorReloadInProgress.set(false)
            turnstileNativeTapInProgress.set(false)
            runCatching { web.stopLoading() }
            runCatching { web.onPause() }
            runCatching { dialog?.setOnDismissListener(null) }
            runCatching { dialog?.setOnCancelListener(null) }
            runCatching { dialog?.dismiss() }
            dialog = null
            runCatching { web.removeJavascriptInterface("AfterDarkNative") }
            runCatching { web.loadUrl("about:blank") }
            runCatching { web.removeAllViews() }
            runCatching { web.destroy() }
            cache.clear()
            if (session === this) session = null
            if (p != null && p.continuation.isActive) p.continuation.resume(null)
        }
    }
}
