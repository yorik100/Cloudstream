package com.flemmix.cloudstream

import android.os.Handler
import android.os.Looper
import android.webkit.WebView

/**
 * Keeps a lazy-loaded video/player inside the WebView's viewport while media
 * extraction is running. Unlike a single scroll on page load, the position is
 * checked repeatedly: sites often move the document after ads or embeds load.
 * The fiche collector sends one native Android tap to a temporary neutral
 * overlay BEFORE this controller starts, just as Frembed VIP routes its
 * automation MotionEvents. It never uses DOM element.click() for this step.
 *
 * Page zoom is CSS-only, recalculated on the Android timer; the attached WebView
 * keeps its normal Android dimensions and remains opaque while hidden.
 * This scroll/zoom controller never sends Android input or media-play commands.
 * The WebView must remain attached and View.VISIBLE, including in quiet mode.
 */
internal class FlemmixKeepPlayerVisible(
    private val webView: WebView,
    private val mode: Mode,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {
    enum class Mode { FICHE, EMBED }

    companion object {
        // Driven from Android rather than setInterval, because Chromium may
        // throttle page timers when the attached WebView is covered by the UI.
        private const val INTERVAL_MS = 260L
        private const val MIN_SCALE = 0.14 // keep embeds large enough to initialize

        private val FICHE_SCRIPT = keepVisibleScript(
            "#x_player_wfx, #x_player, iframe[src], video"
        )
        private val EMBED_SCRIPT = keepVisibleScript(
            "video, .jwplayer, .video-js, #player, #video, iframe[src], [id*=player]"
        )

        private fun keepVisibleScript(selector: String): String = """
            (function() {
              try {
                var body = document.body;
                var root = document.documentElement;
                if (!body || !root) return 'waiting';
                var height = window.innerHeight || root.clientHeight;
                if (body && height > 100 && document.readyState !== 'loading') {
                  // Page overview: fit the document, not the Android WebView.
                  // Avoid scaling the WebView itself, which can suppress media
                  // rendering/intersection observers in the hidden mode.
                  var fit = window.__flemmixPageFitV59;
                  if (!fit || fit.body !== body) {
                    fit = {body:body, unscaled:0, scale:1, smaller:0};
                    window.__flemmixPageFitV59 = fit;
                  }
                  var old = parseFloat(body.style.zoom);
                  if (!(old > 0) || old > 1) old = 1;
                  var measured = Math.max(
                    body.scrollHeight || 0,
                    body.getBoundingClientRect().height || 0,
                    root.scrollHeight || 0
                  ) / old;
                  // An element's default min-height can equal the viewport
                  // at low zoom. Remember the first unscaled document height.
                  if (measured > fit.unscaled) {
                    fit.unscaled = measured;
                    fit.smaller = 0;
                  } else if (measured < fit.unscaled * 0.75) {
                    // A long episode list may be replaced by a shorter one.
                    // Re-fit only after repeated measurements, not on one
                    // transient layout frame or an advertisement disappearing.
                    if (++fit.smaller >= 8) {
                      fit.unscaled = measured;
                      fit.smaller = 0;
                    }
                  } else {
                    fit.smaller = 0;
                  }
                  var desired = Math.min(1, Math.max($MIN_SCALE,
                    (height - 16) / Math.max(height, fit.unscaled)));
                  if (Math.abs(desired - old) >= 0.012) {
                    body.style.zoom = desired.toFixed(3);
                    // Keep the original body width: overriding it with an
                    // inverse percent expands the *layout viewport* itself.
                    body.style.transformOrigin = 'top left';
                    fit.scale = desired;
                  }
                  if (root.scrollHeight <= height + 12 && window.scrollY > 0) {
                    // The entire page now fits; undo site-initiated scrolling.
                    window.scrollTo(0, 0);
                  }
                }
                var list = document.querySelectorAll('$selector');
                var node = null;
                for (var i = 0; i < list.length; i++) {
                  var candidate = list[i];
                  var r = candidate.getBoundingClientRect();
                  var css = window.getComputedStyle(candidate);
                  if (r.width > 8 && r.height > 8 &&
                      css.display !== 'none' && css.visibility !== 'hidden') {
                    node = candidate;
                    break;
                  }
                }
                if (!node) return 'waiting';
                var rect = node.getBoundingClientRect();
                var height = window.innerHeight || root.clientHeight;
                if (!(height > 0)) return 'no-viewport';
                var margin = Math.min(20, height * 0.045);
                var available = Math.max(1, height - 2 * margin);
                var visible = Math.max(0, Math.min(rect.bottom, height - margin) -
                                         Math.max(rect.top, margin));
                var enough = Math.min(rect.height, available) * 0.85;
                var oversized = rect.height > available;
                // When overview cannot fit a very long page, retain the v58
                // continuous scroll fallback rather than silently losing media.
                var lost = (visible < enough) ||
                           (oversized && (rect.top < -6 || rect.top > margin + 18));
                if (!lost) return 'in-view';
                node.scrollIntoView({behavior: 'auto', block: oversized ? 'start' : 'center', inline: 'nearest'});
                return 'scrolled';
              } catch (e) {
                return 'scroll-error';
              }
            })()
        """.trimIndent()
    }

    private var running = false
    private var pendingEvaluation = false
    private var lastEvaluationAt = 0L
    private val keepVisible = object : Runnable {
        override fun run() {
            if (!running) return
            // Reschedule from Android independently of JS callback delivery.
            // Some pages suspend callbacks when another view covers Chromium.
            handler.postDelayed(this, INTERVAL_MS)
            if (!FlemmixDesktopWebView.isUsable(webView)) return
            val now = android.os.SystemClock.elapsedRealtime()
            // Avoid piling up JS evaluations. If a callback is lost, the
            // watchdog permits a new evaluation after 1.5 seconds.
            if (pendingEvaluation && now - lastEvaluationAt < 1_500L) return
            pendingEvaluation = true
            lastEvaluationAt = now
            try {
                webView.evaluateJavascript(
                    if (mode == Mode.FICHE) FICHE_SCRIPT else EMBED_SCRIPT
                ) {
                    pendingEvaluation = false
                }
            } catch (_: IllegalStateException) {
                stop()
            } catch (_: RuntimeException) {
                pendingEvaluation = false
            }
        }
    }

    /**
     * Before the collector reads any iframe address, make sure that the player
     * has actually entered the WebView viewport. Two consecutive in-viewport
     * measurements let the layout and lazy-loaded iframe settle after scrolling.
     *
     * The fiche's native neutral tap has completed before this object starts,
     * so zoom and scrolling cannot run earlier than the tap.
     * A false result means no player became visible before the deadline.
     */
    fun beforeCapture(maxWaitMs: Long = 1_100L, onReady: (Boolean) -> Unit) {
        val started = android.os.SystemClock.elapsedRealtime()
        var stable = 0
        var completed = false
        val script = if (mode == Mode.FICHE) FICHE_SCRIPT else EMBED_SCRIPT
        lateinit var watchdog: Runnable
        fun complete(ready: Boolean) {
            if (completed) return
            completed = true
            handler.removeCallbacks(watchdog)
            onReady(ready)
        }
        // WebView can occasionally suppress evaluateJavascript callbacks
        // while covered by the native UI: enforce a deadline from Android.
        watchdog = Runnable { complete(false) }
        handler.postDelayed(watchdog, maxWaitMs + 250L)

        fun schedule(delay: Long, runnable: Runnable) {
            handler.postDelayed(runnable, delay)
        }

        lateinit var attempt: Runnable
        attempt = Runnable {
            if (completed) return@Runnable
            if (!running || !FlemmixDesktopWebView.isUsable(webView)) {
                complete(false)
                return@Runnable
            }
            try {
                webView.evaluateJavascript(script) { result ->
                    if (!running || completed) return@evaluateJavascript
                    // Android WebView JSON-encodes the string returned by JS.
                    val status = result?.trim()?.trim('"').orEmpty()
                    if (status == "in-view") {
                        stable++
                        if (stable >= 2) {
                            complete(true)
                            return@evaluateJavascript
                        }
                    } else {
                        stable = 0
                    }
                    if (android.os.SystemClock.elapsedRealtime() - started >= maxWaitMs) {
                        complete(false)
                    } else {
                        // A scroll needs a rendered frame before we can read
                        // the iframe. The background keeper continues running.
                        schedule(if (status == "scrolled") 220L else 140L, attempt)
                    }
                }
            } catch (_: RuntimeException) {
                complete(false)
            }
        }
        handler.post(attempt)
    }

    fun start() {
        if (running) return
        running = true
        pendingEvaluation = false
        handler.post(keepVisible)
    }

    fun stop() {
        running = false
        pendingEvaluation = false
        handler.removeCallbacks(keepVisible)
    }
}
