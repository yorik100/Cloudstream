package com.afterdark.cloudstream

import org.json.JSONObject

/** Only the GoStrm top document. No native JS interface or additional API requests. */
internal object AfterDarkWebScript {
    fun build(
        request: PlaybackRequest?,
        autoPlay: Boolean,
        installOnly: Boolean = false,
        clickAd: Boolean = false,
    ): String {
        val url = request?.watchUrl(AfterDarkWebPolicy.ORIGIN) ?: "${AfterDarkWebPolicy.ORIGIN}/"
        return "$probe(${JSONObject.quote(url)},${JSONObject.quote(AfterDarkWebPolicy.USER_AGENT)},$autoPlay,$installOnly,$clickAd)"
    }

    private val probe = """
        (function(target, expectedAgent, autoPlay, installOnly, clickAd) {
          'use strict';
          const wait = {state:'wait'};
          if (window !== window.top) return wait;
          const wanted = new URL(target);
          const here = new URL(location.href);
          if (here.origin !== wanted.origin || here.username || here.password) return wait;
          if (navigator.userAgent !== expectedAgent) return {state:'agent'};
          const visible = el => {
            if (!el || !el.getClientRects().length || el.closest('[hidden],[inert],[aria-hidden="true"]')) return false;
            for (let p = el; p; p = p.parentElement) {
              const css = getComputedStyle(p);
              if (css.display === 'none' || css.visibility !== 'visible' || Number(css.opacity) === 0) return false;
            }
            return true;
          };
          const challenge = () =>
            /^\/cdn-cgi\//.test(here.pathname) ||
            /just a moment|un instant|access denied|attention required|accès refusé|^\s*(403|429|503)\b/i.test(document.title) ||
            !!document.querySelector('#challenge-form,#challenge-running,#cf-challenge-running') ||
            /verify you are human|vérifiez que vous êtes humain|checking your browser|vérification de votre navigateur/i
              .test((document.body && document.body.innerText || '').slice(0,600));
          if (wanted.pathname === '/') {
            if (!document.body || document.readyState === 'loading') return wait;
            if (challenge()) return {state:'challenge'};
            const meta = document.querySelector('meta[property="og:site_name"]');
            const branded = /\b(go\s*strm|after\s*dark)\b/i.test(document.title + ' ' + (meta && meta.content || ''));
            const paths = Array.from(document.querySelectorAll('a[href]')).map(a => {
              try {
                const u = new URL(a.href,here);
                if (u.origin === here.origin && visible(a)) return u.pathname;
              } catch (_) {}
              return '';
            });
            const card = paths.some(path => /^\/(watch|title)\/(movie|tv)-\d+\/?$/.test(path));
            const loaded = ['/movies', '/shows', '/search'].every(path => paths.includes(path)) &&
              visible(document.querySelector('h1')) && visible(document.querySelector('h2'));
            return {state:branded && (card || loaded) ? 'ready' : 'wait'};
          }

          const sameParam = (url, name, value) => {
            const values = url.searchParams.getAll(name);
            return value === null ? !values.length : values.length === 1 && values[0] === value;
          };
          const correctPage = () => {
            const u = new URL(location.href);
            return u.origin === wanted.origin && u.pathname.replace(/\/$/,'') === wanted.pathname &&
              ['s','e'].every(k => sameParam(u,k,wanted.searchParams.get(k)));
          };
          if (!correctPage()) return {state:'other'};
          const key = '__afterDarkWatch164';
          let state = window[key];
          const label = el => (el.innerText || el.getAttribute('aria-label') || '').replace(/\s+/g,' ').trim();
          const isPlay = el => el && el.matches('button,[role="button"]') &&
            !el.closest('a,form[action],[disabled],[aria-disabled="true"],[aria-busy="true"],[data-ad],[data-sponsor]') &&
            /^lancer la lecture$/i.test(label(el)) && visible(el);
          if (!state) {
            state = {target, started:false, attempted:false, data:[], size:0, since:Infinity, ads:{}};
            window[key] = state;
            document.addEventListener('click', event => {
              if (event.isTrusted && event.target.closest && correctPage() && isPlay(event.target.closest('button,[role="button"]'))) {
                state.since = performance.now();
                state.started = true;
                state.attempted = true;
              }
            },true);

            const parts = wanted.pathname.slice('/watch/'.length).split('-');
            const matches = value => {
              try {
                const url = new URL(value,location.href);
                return correctPage() && url.origin === wanted.origin && url.pathname === '/api/streams' &&
                  sameParam(url,'type',parts[0]) && sameParam(url,'tmdb',parts[1]) &&
                  sameParam(url,'season',wanted.searchParams.get('s')) &&
                  sameParam(url,'episode',wanted.searchParams.get('e'));
              } catch (_) { return false; }
            };
            const save = text => {
              if (!correctPage() || !text || text.length + state.size > 524288 || state.data.length >= 100) return;
              state.data.push(text);
              state.size += text.length;
            };
            // Only observe successful first-party responses for the requested title.
            async function copy(response) {
              if (!response.ok || !matches(response.url) || !response.body ||
                  Number(response.headers.get('content-length')) > 524288) return;
              const reader = response.clone().body.getReader();
              const decoder = new TextDecoder();
              let pending = '', bytes = 0;
              try {
                for (;;) {
                  const part = await reader.read();
                  if (part.done) { save(pending + decoder.decode()); break; }
                  bytes += part.value.byteLength;
                  if (bytes > 524288 || !correctPage()) { reader.cancel().catch(() => {}); break; }
                  pending += decoder.decode(part.value,{stream:true});
                  const end = pending.lastIndexOf('\n');
                  if (end >= 0) { save(pending.slice(0,end+1)); pending = pending.slice(end+1); }
                }
              } finally { reader.releaseLock(); }
            }
            if (window.fetch) {
              const fetchPage = window.fetch;
              window.fetch = function() {
                const pending = fetchPage.apply(this,arguments);
                pending.then(copy).catch(() => {});
                return pending;
              };
            }
            if (window.XMLHttpRequest) {
              const send = XMLHttpRequest.prototype.send;
              XMLHttpRequest.prototype.send = function() {
                this.addEventListener('load',function() {
                  if (this.status === 200 && matches(this.responseURL)) {
                    if (this.responseType === 'json') save(JSON.stringify(this.response));
                    else if (!this.responseType || this.responseType === 'text') save(this.responseText);
                  }
                },{once:true});
                return send.apply(this,arguments);
              };
            }
          }
          if (installOnly || !document.body || document.readyState === 'loading') return wait;
          if (challenge()) return {state:'challenge'};
          if (state.target !== target || document.visibilityState === 'hidden') return wait;
          if (!state.ads || typeof state.ads !== 'object') state.ads = {};
          const buttons = Array.from(document.querySelectorAll('button,[role="button"]'));
          const canPress = el => {
            const r = el.getBoundingClientRect();
            const centre = document.elementFromPoint(r.left+r.width/2,r.top+r.height/2);
            return centre && el.contains(centre) && getComputedStyle(el).pointerEvents !== 'none';
          };
          const adLabel = el => /^(?:ouvrir\s+)?(?:pub|publicité)\s*\d+\b/i.test(label(el));
          const adCandidates = buttons.concat(Array.from(document.querySelectorAll('a[href]'))).filter(el =>
            adLabel(el) && visible(el) && !el.closest('[disabled],[aria-disabled="true"],[aria-busy="true"]') && canPress(el));
          const now = performance.now();
          const ad = adCandidates.find(el => {
            const previous = Number(state.ads[label(el)]);
            return !Number.isFinite(previous) || now - previous >= 5000;
          });
          if (ad) {
            if (clickAd) {
              const name = label(ad);
              state.ads[name] = now;
              ad.click();
              return {state:'ad-clicked', ad:name};
            }
            return {state:'ad', ad:label(ad)};
          }
          if (buttons.some(b => visible(b) && /^encore\s+\d+\s+pubs?\s+à\s+ouvrir/i.test(label(b))))
            return {state:'pending'};
          const play = buttons.filter(isPlay);
          if (autoPlay && !state.attempted && play.length === 1 && canPress(play[0])) {
            state.attempted = true;
            state.started = true;
            state.since = performance.now();
            play[0].click();
            return {state:'starting'};
          }
          const video = Array.from(document.querySelectorAll('video')).filter(v =>
            visible(v) && !v.closest('[data-ad],[data-sponsor],[class*="trailer"],[class*="preview"]') &&
            v.readyState >= 1 && v.currentSrc && (v.duration > 60 || !Number.isFinite(v.duration)));
          const gate = buttons.some(b => visible(b) && /^lancer la lecture$/i.test(label(b)));
          if (gate) return state.attempted ? {state:'manual'} : wait;
          if (!state.started && !video.some(v => !v.paused && !v.ended)) return wait;
          // A manifest may be requested before the Android callback following play.
          const recent = state.started ? performance.getEntriesByType('resource').filter(entry =>
            entry.startTime >= state.since && entry.name.length <= 8192 &&
            /^https:\/\/[^?#]+\.(m3u8|mpd|mp4|webm|mkv)(?:[?#]|$)/i.test(entry.name)
          ).slice(0,10).map(entry => entry.name) : [];
          const result = {state:'player', media:video.slice(0,4).map(v => v.currentSrc), recent,
                          streams:state.data.join('\n')};
          state.data = [];
          state.size = 0;
          return result;
        })
    """.trimIndent()
}
