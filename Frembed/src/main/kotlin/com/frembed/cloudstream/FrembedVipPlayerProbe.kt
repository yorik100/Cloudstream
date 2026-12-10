package com.frembed.cloudstream

import org.json.JSONObject

/** Runs in the site's own player document. Only reports media after its video starts playing. */
internal fun vipPlayerProbe(origin: String, request: FrembedPlaybackRequest): String = """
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
          prefix = prefix.trimStart();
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
            if (String(init?.method || input?.method || 'GET').toUpperCase() === 'GET') {
              const url = httpUrl(input?.url || input);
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
            !v.paused && !v.ended && v.readyState >= 2 && v.currentTime > 0);
          if (!video) return {playing:false};
          // A late installation can recover a completed manifest from the browser's
          // resource timings. Fragments such as init.mp4 are never blob playback URLs.
          const now = Date.now();
          if (!master && now - lastTimingScan >= 500 && w.performance?.getEntriesByType) {
            lastTimingScan = now;
            for (const entry of w.performance.getEntriesByType('resource')) {
              if (!(entry.responseStatus >= 400) && ['fetch', 'xmlhttprequest', 'video'].includes(entry.initiatorType))
                remember(httpUrl(entry.name), entry.contentType, null, false);
            }
          }
          const direct = httpUrl(video.currentSrc);
          const manifest = master || playlist;
          if (direct) {
            if (direct === manifest?.url) return {playing:true, ...manifest};
            const path = new URL(direct).pathname.toLowerCase();
            return {playing:true, url:direct, fromGet:true, type:path.endsWith('.m3u8') ? 'hls' :
              path.endsWith('.mpd') ? 'dash' : 'video'};
          }
          return {playing:true, ...(video.currentSrc.startsWith('blob:') ? manifest : null)};
        }
        return readPlayback();
      } catch (_) { return null; } // Includes unrelated cross-origin frames.
    })
""".trimIndent()
