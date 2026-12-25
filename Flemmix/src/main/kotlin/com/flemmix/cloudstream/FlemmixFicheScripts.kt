package com.flemmix.cloudstream

/**
 * Both scripts run in the top-level fiche. The receipt belongs to one Document.
 * A redirect, reload or replacement of its body invalidates the receipt.
 */
internal object FlemmixFicheScripts {
    // Before sending input we only check the destination, the document and the
    // hit area. A remote browser may still be showing about:blank after loadUrl.
    const val TAP = """
        function(page, check) {
            var url = new URL(page);
            if (location.origin !== url.origin ||
                location.pathname.replace(/\/+$/, '') !== url.pathname.replace(/\/+$/, ''))
                return {state:check ? 'lost' : 'navigation'};
            var s = document.__flemmixFiche71;
            if (check) {
                if (!s || s.path !== location.pathname || s.body !== document.body) return {state:'lost'};
                if (s.confirmed) return {state:'confirmed'};
                if (!s.pad || !document.documentElement.contains(s.pad)) return {state:'lost'};
                if (!s.down || !s.click) return {state:s.down ? 'down' : 'sent'};
                s.pad.remove();
                s.pad = null;
                s.confirmed = true;
                return {state:'confirmed'};
            }
            if (!document.body || document.readyState === 'loading') return {state:'loading'};
            var v = window.visualViewport;
            var w = v ? v.width : innerWidth, h = v ? v.height : innerHeight;
            var scale = (window.devicePixelRatio || 1) * (v ? v.scale : 1);
            if (!(w > 40 && h > 40 && scale > 0)) return {state:'layout'};
            if (!s || s.body !== document.body || !s.pad || !document.documentElement.contains(s.pad)) {
                if (s && s.pad) s.pad.remove();
                var el = document.createElement('div');
                el.setAttribute('aria-hidden', 'true');
                el.style.cssText = 'all:initial!important;display:block!important;position:fixed!important;' +
                    'top:0!important;left:0!important;right:0!important;bottom:0!important;' +
                    'pointer-events:auto!important;touch-action:manipulation!important;' +
                    'background:transparent!important;z-index:2147483647!important;';
                s = {body:document.body, path:location.pathname, pad:el, down:false, click:false, confirmed:false};
                document.__flemmixFiche71 = s;
                function down(e) {
                    if (s.armed && e.isTrusted && e.target === el) s.down = true;
                }
                el.addEventListener('pointerdown', down, true);
                el.addEventListener('touchstart', down, true);
                el.addEventListener('mousedown', down, true);
                el.addEventListener('click', function(e) {
                    if (s.armed && s.down && e.isTrusted && e.target === el) s.click = true;
                }, true);
                document.documentElement.appendChild(el);
            }
            var x = (v ? v.offsetLeft : 0) + w / 2, y = (v ? v.offsetTop : 0) + h / 2;
            if (document.elementFromPoint(x, y) !== s.pad) {
                s.geometry = null;
                return {state:'covered'};
            }
            var geometry = [x, y, w, h, scale].join(',');
            if (geometry !== s.geometry) {
                s.geometry = geometry;
                return {state:'layout'};
            }
            // Discard any event predating this exact, stable hit area.
            s.down = false;
            s.click = false;
            s.armed = true;
            // The input origin is the visible viewport, in physical pixels.
            return {state:'ready', x:w * scale / 2, y:h * scale / 2};
        }
    """

    // One operation per call. Waiting for an iframe never issues another click.
    // The site's episode handler can synchronously activate its first reader.
    const val READERS = """
        function(op, episode, lang, token) {
            var s = document.__flemmixFiche71;
            if (!s || !s.confirmed || s.path !== location.pathname || s.body !== document.body) return {state:'lost'};
            function names(language) {
                var prefix = 'ep' + episode;
                return language === 'vs' ? [prefix+'vs',prefix+'vostfr'] : [prefix+'vf'];
            }
            function nodes(language) {
                var selector = episode ? names(language).map(function(name) {
                    return 'div.'+name+' a[data-v], div#'+name+' a[data-v]';
                }).join(',') : '.tabs-sel a[data-v], .hostsblock a[data-v], .linkstab a[data-v], .vostfr-links a[data-v]';
                return Array.from(document.querySelectorAll(selector));
            }
            function value(a) { return (a.getAttribute('data-v') || '').trim(); }
            function frame() {
                var el = document.querySelector('iframe#x_player_wfx') ||
                    document.querySelector('iframe#x_player') ||
                    document.querySelector('.video-box iframe');
                if (!el) return '';
                var raw = (el.getAttribute('src') || '').trim();
                if (!raw || raw === 'about:blank') raw = (el.getAttribute('data-src') || '').trim();
                if (!raw || raw.charAt(0) === '#') return '';
                try {
                    var u = new URL(raw, document.baseURI);
                    return u.protocol === 'https:' && !u.username && !u.password ? u.href : '';
                } catch (_) { return ''; }
            }
            if (op === 'scan') {
                if (!s.observing) {
                    s.observing = true;
                    function silence(el) {
                        if (el && (el.tagName === 'VIDEO' || el.tagName === 'AUDIO')) {
                            el.muted = true;
                            el.volume = 0;
                        }
                    }
                    document.addEventListener('play', function(event) { silence(event.target); }, true);
                    Array.from(document.querySelectorAll('video,audio')).forEach(silence);
                    document.addEventListener('click', function(event) {
                        var a = event.target.closest && event.target.closest('a[data-v]');
                        if (a && s.watch && s.watch.indexOf(a) !== -1) s.last = value(a);
                    }, true);
                }
                var groups = [], pending = false;
                (episode ? ['vf','vs'] : ['movie']).forEach(function(language) {
                    var tokens = [];
                    nodes(language).forEach(function(a) {
                        var t = value(a);
                        if (t.indexOf('fx1_') !== 0 || t.length <= 4 || t.length > 8192 ||
                            tokens.indexOf(t) >= 0) return;
                        if (/\bplaySafe\s*\(/.test(a.getAttribute('onclick') || '') &&
                            typeof window.playSafe !== 'function') pending = true;
                        tokens.push(t);
                    });
                    if (tokens.length) groups.push({lang:language,tokens:tokens});
                });
                return {state:pending ? 'scripts' : (groups.length ? 'groups' : 'empty'), groups:groups};
            }

            var links = nodes(lang);
            var first = links[0];
            if (!first) return {state:'missing'};
            var control = null, box = null;
            if (episode) {
                var aliases = names(lang);
                for (var i=0; i<aliases.length; i++) {
                    var rel = aliases[i];
                    box = first.closest('div.'+rel+', div#'+rel);
                    if (box) {
                        control = document.querySelector('.clicbtn[rel="'+rel+'"]');
                        if (!control && aliases.length > 1)
                            control = document.querySelector('.clicbtn[rel="'+aliases[1-i]+'"]');
                        break;
                    }
                }
            }
            function selected() {
                return !episode || (!!box && getComputedStyle(box).display !== 'none' &&
                    (!control || control.matches('.current,.active,[aria-selected="true"]')));
            }
            if (op === 'select') {
                s.watch = links;
                s.last = '';
                s.before = frame();
                // Only an already-selected group can own this initial iframe.
                // Some sites highlight the new reader before updating its src.
                var initial = selected() && (!episode || control) &&
                    links.find(function(a) { return a.classList.contains('active-host'); });
                s.initialToken = initial ? value(initial) : '';
                if (!selected()) {
                    if (!control) return {state:'missing'};
                    control.click();
                }
            }
            if (op === 'select' || op === 'selected') {
                return {state:selected() ? 'selected' : 'waiting'};
            }
            if (!selected()) return {state:'changed'};
            var a = links.find(function(node) { return value(node) === token; });
            if (!a) return {state:'missing'};
            if (op === 'start') {
                var automatic = s.last === token;
                var current = frame();
                var active = s.initialToken === token && a.classList.contains('active-host');
                s.initialToken = '';
                if (!automatic && active && current && current === s.before)
                    return {state:'active',url:current};
                if (!automatic) {
                    s.before = current;
                    s.last = '';
                    s.watch = links;
                    a.click();
                }
                return {state:automatic ? 'automatic' : 'clicked'};
            }
            if (s.last && s.last !== token) return {state:'changed'};
            var address = frame();
            if (!address || address === s.before) return {state:'waiting'};
            return {state:'frame',url:address};
        }
    """
}
