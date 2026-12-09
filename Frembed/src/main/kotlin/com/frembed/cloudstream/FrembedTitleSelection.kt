package com.frembed.cloudstream

/** Selects the public title controls. The site's advertising and playback controls stay interactive. */
internal fun titleSelectionScript(request: FrembedPlaybackRequest, player: FrembedPlayer): String = """
    (function () {
        var season = ${request.season}, episode = ${request.episode};
        var remaining = 60, timer;
        function label(node) { return node.textContent.trim(); }
        function find(nodes, test) { return Array.prototype.find.call(nodes, test); }
        function stop() {
            clearInterval(timer);
            document.removeEventListener('pointerdown', stop, true);
            document.removeEventListener('keydown', stop, true);
        }
        function select() {
            if (--remaining <= 0) { stop(); return; }
            var root = document.getElementById('regarder');
            if (!root) return;
            var buttons = root.querySelectorAll('button');
            if (season !== null) {
                var tab = find(root.querySelectorAll('[role="tablist"] [role="tab"]'), function (b) {
                    return label(b) === 'Saison ' + season;
                });
                if (tab && tab.getAttribute('aria-selected') !== 'true') { tab.click(); return; }
                if (!tab) {
                    var select = find(root.querySelectorAll('select'), function (sel) {
                        return find(sel.options, function (o) {
                            return o.value === String(season) && /^Saison\s/.test(label(o));
                        });
                    });
                    if (!select) return;
                    if (select.value !== String(season)) {
                        select.value = String(season);
                        select.dispatchEvent(new Event('change', { bubbles: true }));
                        return;
                    }
                }
                var padded = function (n) { return n < 10 ? '0' + n : String(n); };
                var episodeButton = find(buttons, function (b) {
                    return find(b.querySelectorAll('span'), function (s) { return label(s) === 'E' + padded(episode); });
                });
                if (!episodeButton) {
                    var expand = find(buttons, function (b) { return /^Voir les \d+ épisodes$/i.test(label(b)); });
                    if (expand) expand.click();
                    return;
                }
                if (Number(getComputedStyle(episodeButton.parentElement).opacity) < 1) return;
                if (episodeButton.getAttribute('aria-current') !== 'true') { episodeButton.click(); return; }
                var badge = 'S' + padded(season) + ' · E' + padded(episode);
                if (!find(root.querySelectorAll('span'), function (s) { return label(s) === badge; })) return;
            }
            var vip = find(buttons, function (b) { return label(b) === 'Lecteur VIP'; });
            var free = find(buttons, function (b) { return label(b).toLowerCase() === 'lecteur gratuit'; });
            var target = vip;
            if (${player == FrembedPlayer.SITE}) {
                if (vip && free && !vip.disabled && !free.disabled) {
                    root.scrollIntoView({block: 'start'});
                    stop();
                    return;
                }
                target = vip && !vip.disabled ? vip : free;
            }
            if (!target || target.disabled) return;
            if (target.getAttribute('aria-pressed') === 'true') { stop(); return; }
            target.click();
        }
        document.addEventListener('pointerdown', stop, true);
        document.addEventListener('keydown', stop, true);
        timer = setInterval(select, 300);
        select();
    })()
""".trimIndent()
