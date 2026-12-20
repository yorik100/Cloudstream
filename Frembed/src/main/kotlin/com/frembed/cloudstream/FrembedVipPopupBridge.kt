package com.frembed.cloudstream

/**
 * CS3D WebView2 routes a rejected NewWindowRequested back into the original
 * browser (WebView2Engine.handlePopup). For the VIP flow, capture the intended
 * same-host unlock URL before the browser sees window.open, then create our own
 * second WebView. Block child popups in JavaScript before the site clicks ads.
 *
 * Raw URLs only live in the source WebView's short in-memory queue, and are
 * never written to diagnostic logs.
 */
internal object FrembedVipPopupBridge {
    val mainJs = """
      (() => {
        if (window.__frembedVipMainPopupHook) return true;
        window.__frembedVipMainPopupHook = true;
        window.__frembedVipPopupRequests = [];
        window.__frembedVipPopupRejected = 0;
        window.__frembedVipOpenEnabled = false;
        const allowedHost = location.hostname.toLowerCase();
        const capture = value => {
          try {
            if (!window.__frembedVipOpenEnabled) return false;
            const parsed = new URL(String(value || ''), location.href);
            if (parsed.protocol !== 'https:' || parsed.hostname.toLowerCase() !== allowedHost ||
                (parsed.port && parsed.port !== '443') || parsed.username || parsed.password) {
              window.__frembedVipPopupRejected++;
              return false;
            }
            const queue = window.__frembedVipPopupRequests;
            if (queue.length < 5 && !queue.includes(parsed.href)) queue.push(parsed.href);
            return true;
          } catch (_) {
            window.__frembedVipPopupRejected++;
            return false;
          }
        };
        const newStub = () => {
          const locationStub = {};
          Object.defineProperty(locationStub, 'href', {
            get: () => 'about:blank',
            set: value => capture(value),
            configurable: true
          });
          const stub = {closed:false, focus(){}, blur(){}, close(){this.closed=true;}};
          Object.defineProperty(stub, 'location', {
            get: () => locationStub,
            set: value => capture(value),
            configurable: true
          });
          return stub;
        };
        window.open = function(url, target, features) {
          // Some sites first open about:blank and later set popup.location.
          if (url == null || String(url).trim() === '' || String(url) === 'about:blank') {
            return window.__frembedVipOpenEnabled ? newStub() : null;
          }
          return capture(url) ? newStub() : null;
        };
        document.addEventListener('click', e => {
          const node = e.target?.closest?.('a[target="_blank"]');
          if (!node) return;
          e.preventDefault();
          if (capture(node.href)) e.stopImmediatePropagation();
        }, true);
        return true;
      })()
    """.trimIndent()

    /** Evaluate before every child click, not only after page load. */
    val childJs = """
      (() => {
        if (window.__frembedVipChildPopupHook) return true;
        window.__frembedVipChildPopupHook = true;
        window.__frembedVipBlockedPopups = 0;
        window.open = function() {
          window.__frembedVipBlockedPopups++;
          // Must not return a real window: it would replace this page in CS3D.
          return null;
        };
        document.addEventListener('click', e => {
          const node = e.target?.closest?.('a[target="_blank"]');
          if (node) { e.preventDefault(); e.stopImmediatePropagation(); window.__frembedVipBlockedPopups++; }
        }, true);
        return true;
      })()
    """.trimIndent()
}
