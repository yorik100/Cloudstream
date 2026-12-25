package com.flemmix.cloudstream

/**
 * Best-effort positioning after the initial click. The collector runs this
 * during discovery, including while a lazy iframe has yet to be inserted.
 * A missing or hidden iframe must not prevent the button that creates it.
 */
internal object FlemmixKeepPlayerVisible {
    val script = """
        (function() {
          try {
            var gate = document.__flemmixFiche71;
            if (!gate || !gate.confirmed || gate.path !== location.pathname || gate.body !== document.body) return 'locked';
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
              var desired = Math.min(1, Math.max(0.14,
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
            var list = document.querySelectorAll('#x_player_wfx, #x_player, .video-box iframe, .video-box');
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
