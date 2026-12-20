package com.flemmix.cloudstream

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.InputDevice
import android.view.KeyEvent
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.lagradost.api.getContext
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * One attached WebView, as with Frembed VIP: select the requested Flemmix
 * episode/language, activate its ordinary HTML buttons, and observe media
 * requests made by the resulting iframe. Playback itself remains native.
 *
 * No trusted-event impersonation, token forgery or challenge handling.
 */
internal object FlemmixFicheWebView {
    data class Result(
        val firstEmbedUrl: String?,
        val embedsByToken: Map<String, String>,
        val mediaByToken: Map<String, FlemmixMediaWebView.Media>,
        val attemptedClicks: Int,
        val resolvedClicks: Int,
        val status: String,
        // Original VF/VS group for each token, even if HTML parsing finds no player list.
        val languagesByToken: Map<String, String> = emptyMap(),
    )

    private data class Target(val token: String, val language: String)
    private data class Group(val language: String, val targets: List<Target>)

    private const val READY_WAIT_MS = 9_000L
    private const val CLICK_WAIT_MS = 2_000L
    private const val MEDIA_SETTLE_MS = 650L
    private const val POLL_MS = 140L

    // Prevent any audio created by the temporary fiche WebView itself. The
    // final playback is handled exclusively by CloudStream's native player.
    private val muteMediaScript = """
        (function() {
          if(window.__flemmixMuteInstalled)return;
          window.__flemmixMuteInstalled=true;
          function silence(root) {
            try {
              if(root instanceof HTMLMediaElement) {root.muted=true;root.volume=0;}
              if(root.querySelectorAll)root.querySelectorAll('video,audio').forEach(function(v){v.muted=true;v.volume=0;});
            }catch(e){}
          }
          silence(document);
          document.addEventListener('play',function(e){silence(e.target);},true);
          if(document.documentElement)new MutationObserver(function(records){
            records.forEach(function(r){r.addedNodes.forEach(silence);});
          }).observe(document.documentElement,{subtree:true,childList:true});
        })()
    """.trimIndent()

    /**
     * Same separation as Frembed VIP: real screen touches are ignored in quiet
     * mode, while our single explicit neutral Android tap can reach WebView.
     * Do not turn normal touch dispatch on when hidden behind CloudStream.
     */
    private class InputIsolatedWebView(context: Context) : WebView(context), FlemmixAutomationTouchTarget {
        override var acceptsUserInput: Boolean = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean =
            if (acceptsUserInput) super.dispatchTouchEvent(event) else false

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
            if (acceptsUserInput) super.dispatchGenericMotionEvent(event) else false
        override fun dispatchHoverEvent(event: MotionEvent): Boolean =
            if (acceptsUserInput) super.dispatchHoverEvent(event) else false
        override fun dispatchKeyEvent(event: KeyEvent): Boolean =
            if (acceptsUserInput) super.dispatchKeyEvent(event) else false
        override fun onCheckIsTextEditor(): Boolean =
            acceptsUserInput && super.onCheckIsTextEditor()

        override fun dispatchAutomationTouchEvent(event: MotionEvent): Boolean =
            super.dispatchTouchEvent(event)
    }

    /**
     * A native WebView touch on an inert overlay, not JavaScript element.click().
     * The overlay intercepts the hit and bubbles normally to document, so no
     * site button, link or iframe is touched. No trusted flag is set or forged.
     * Failure is reported rather than silently starting the zoom anyway.
     */
    private fun nativeNeutralTap(view: WebView, handler: Handler, done: (Boolean) -> Unit) {
        val receiver = view as? FlemmixAutomationTouchTarget ?: run { done(false); return }
        val started = SystemClock.elapsedRealtime()
        var finished = false
        val overlayId = "__flemmix_neutral_native_tap_v61"
        val prepare = """
            (function(){
              if(!document.body || document.readyState==='loading' ||
                 window.innerWidth<80 || window.innerHeight<80) return 'waiting';
              var old=document.getElementById('$overlayId');
              if(old) old.remove();
              var x=window.innerWidth*0.5, y=Math.max(36,window.innerHeight*0.13);
              var el=document.createElement('div');
              el.id='$overlayId';
              el.setAttribute('aria-hidden','true');
              el.style.cssText='position:fixed!important;left:'+(x-30)+'px!important;top:'+
                (y-30)+'px!important;width:60px!important;height:60px!important;'+
                'z-index:2147483647!important;pointer-events:auto!important;'+
                'background:transparent!important;touch-action:manipulation!important;';
              window.__flemmixNativeTapObservedV61={down:false,click:false};
              el.addEventListener('pointerdown',function(){window.__flemmixNativeTapObservedV61.down=true;});
              el.addEventListener('touchstart',function(){window.__flemmixNativeTapObservedV61.down=true;});
              el.addEventListener('click',function(){window.__flemmixNativeTapObservedV61.click=true;});
              document.body.appendChild(el);
              return JSON.stringify({x:x,y:y,w:window.innerWidth,h:window.innerHeight});
            })()
        """.trimIndent()
        val check = """
            (function(){
              var el=document.getElementById('$overlayId');
              if(!el)return 'missing';
              var r=el.getBoundingClientRect();
              return document.elementFromPoint(r.left+r.width/2,r.top+r.height/2)===el?'ready':'covered';
            })()
        """.trimIndent()
        val cleanup = """
            (function(){
              var observed=window.__flemmixNativeTapObservedV61||{};
              var el=document.getElementById('$overlayId');
              if(el)el.remove();
              return observed.down===true && observed.click===true ? 'tapped' : 'no-event';
            })()
        """.trimIndent()
        val deadline = Runnable {
            if (!finished) {
                runCatching { view.evaluateJavascript(
                    "document.getElementById('$overlayId')?.remove()", null
                ) }
                finished = true
                done(false)
            }
        }
        handler.postDelayed(deadline, 5_000L)
        fun finish(result: Boolean) {
            if (finished) return
            finished = true
            handler.removeCallbacks(deadline)
            done(result)
        }
        fun cleanAndFinish(result: Boolean) {
            try {
                view.evaluateJavascript(cleanup) { raw ->
                    finish(result && decodeJsString(raw)=="tapped")
                }
            } catch (_: RuntimeException) { finish(false) }
        }
        lateinit var attempt: Runnable
        attempt = Runnable {
            if (finished || view.parent == null) { finish(false); return@Runnable }
            if (view.width <= 40 || view.height <= 40) {
                if (SystemClock.elapsedRealtime()-started < 3_000L)
                    handler.postDelayed(attempt, 120L)
                else finish(false)
                return@Runnable
            }
            try {
                view.evaluateJavascript(prepare) { raw ->
                    if (finished) return@evaluateJavascript
                    val text = decodeJsString(raw)
                    if (text == "waiting") {
                        if (SystemClock.elapsedRealtime()-started < 3_000L)
                            handler.postDelayed(attempt, 130L)
                        else finish(false)
                        return@evaluateJavascript
                    }
                    val box = runCatching { JSONObject(text) }.getOrNull()
                    if (box == null) { finish(false); return@evaluateJavascript }
                    handler.postDelayed({
                        if (finished || view.parent == null) { cleanAndFinish(false); return@postDelayed }
                        try {
                            view.evaluateJavascript(check) { checked ->
                                if (finished) return@evaluateJavascript
                                if (decodeJsString(checked) != "ready") {
                                    cleanAndFinish(false)
                                    return@evaluateJavascript
                                }
                                val width = box.optDouble("w",0.0)
                                val height = box.optDouble("h",0.0)
                                if (width <= 0.0 || height <= 0.0) { cleanAndFinish(false); return@evaluateJavascript }
                                val x = (box.optDouble("x")/width*view.width).toFloat()
                                val y = (box.optDouble("y")/height*view.height).toFloat()
                                if (x < 0 || y < 0 || x >= view.width || y >= view.height) {
                                    cleanAndFinish(false); return@evaluateJavascript
                                }
                                val now = SystemClock.uptimeMillis()
                                val down = MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,x,y,0)
                                down.source = InputDevice.SOURCE_TOUCHSCREEN
                                try { receiver.dispatchAutomationTouchEvent(down) }
                                catch (_: RuntimeException) { down.recycle(); cleanAndFinish(false); return@evaluateJavascript }
                                down.recycle()
                                handler.postDelayed({
                                    val up = MotionEvent.obtain(now,now+90L,MotionEvent.ACTION_UP,x,y,0)
                                    up.source = InputDevice.SOURCE_TOUCHSCREEN
                                    try { receiver.dispatchAutomationTouchEvent(up) }
                                    catch (_: RuntimeException) { up.recycle(); cleanAndFinish(false); return@postDelayed }
                                    up.recycle()
                                    handler.postDelayed({ cleanAndFinish(true) }, 350L)
                                },90L)
                            }
                        } catch (_: RuntimeException) { cleanAndFinish(false) }
                    },90L)
                }
            } catch (_: RuntimeException) { finish(false) }
        }
        handler.post(attempt)
    }

    private fun decodeJsString(value: String?): String =
        runCatching { JSONTokener(value ?: "null").nextValue() as? String }
            .getOrNull().orEmpty()

    private fun currentIframeScript(): String = """
        (function() {
          var el = document.getElementById('x_player_wfx') || document.getElementById('x_player');
          if (!el) return '';
          var raw = el.getAttribute('src');
          if (!raw) return '';
          try { return new URL(raw, document.baseURI).href; }
          catch (e) { return ''; }
        })()
    """.trimIndent()

    /** Take only buttons from the chosen episode, not from the default last episode. */
    private fun targetsScript(episode: Int?): String = """
        (function() {
          var groups=[];
          var episode=${episode ?: 0};
          function collect(selector, lang) {
            var seen=Object.create(null), values=[];
            document.querySelectorAll(selector).forEach(function(e) {
              var v=e.getAttribute('data-v') || '';
              if(v.indexOf('fx1_')===0 && !seen[v]) {seen[v]=true; values.push(v);}
            });
            if(values.length) groups.push({language:lang,tokens:values});
          }
          if(episode>0) {
            collect('div.ep'+episode+'vf a[data-v]', 'vf');
            collect('div.ep'+episode+'vs a[data-v], div.ep'+episode+'vostfr a[data-v]', 'vs');
          } else {
            collect('.tabs-sel a[data-v], .hostsblock a[data-v], .linkstab a[data-v]', 'movie');
          }
          return JSON.stringify({ready:document.readyState, groups:groups, playSafe:typeof window.playSafe==='function'});
        })()
    """.trimIndent()

    private fun episodeSelectScript(episode: Int, language: String): String {
        val rel = JSONObject.quote("ep${episode}${language}")
        return """
            (function() {
              var rel=$rel;
              var buttons=document.querySelectorAll('.clicbtn[rel]');
              for(var i=0;i<buttons.length;i++) {
                if(buttons[i].getAttribute('rel')===rel) {
                  try { buttons[i].click(); return 'selected'; }
                  catch(e) { return 'error'; }
                }
              }
              return 'episode_control_missing';
            })()
        """.trimIndent()
    }

    private fun episodeSelectedScript(episode: Int, language: String): String {
        val rel = JSONObject.quote("ep${episode}${language}")
        return """
            (function() {
              var rel=$rel, nodes=document.querySelectorAll('.clicbtn[rel]');
              for(var i=0;i<nodes.length;i++) {
                if(nodes[i].getAttribute('rel')===rel) {
                  var box=document.getElementsByClassName(rel)[0];
                  var active=nodes[i].classList.contains('current') || nodes[i].classList.contains('active');
                  var shown=!!box && getComputedStyle(box).display!=='none';
                  return active && shown ? 'yes' : 'no';
                }
              }
              return 'missing';
            })()
        """.trimIndent()
    }

    private fun clickScript(target: Target, episode: Int?): String {
        val token = JSONObject.quote(target.token)
        val selector = if (episode == null) {
            JSONObject.quote(".tabs-sel a[data-v], .hostsblock a[data-v], .linkstab a[data-v]")
        } else {
            JSONObject.quote("div.ep${episode}${target.language} a[data-v]")
        }
        return """
            (function() {
              var nodes=document.querySelectorAll($selector), token=$token;
              for(var i=0;i<nodes.length;i++) {
                if(nodes[i].getAttribute('data-v')===token) {
                  try { nodes[i].click(); return 'clicked'; }
                  catch(e) { return 'error'; }
                }
              }
              return 'missing';
            })()
        """.trimIndent()
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun collect(
        pageUrl: String,
        episode: Int? = null,
        timeoutMs: Long = 30_000L,
        onGroups: ((Map<String, String>) -> Unit)? = null,
        onEmbed: ((token: String, url: String, language: String?) -> Unit)? = null,
        onMedia: ((token: String, media: FlemmixMediaWebView.Media) -> Unit)? = null,
    ): Result = suspendCancellableCoroutine { continuation ->
        val parsed = runCatching { URI(pageUrl) }.getOrNull()
        if (parsed?.scheme != "https" || parsed.host.isNullOrBlank() || parsed.userInfo != null) {
            continuation.resume(Result(null, emptyMap(), emptyMap(), 0, 0, "fiche non HTTPS"))
            return@suspendCancellableCoroutine
        }
        if (episode != null && episode !in 1..500) {
            continuation.resume(Result(null, emptyMap(), emptyMap(), 0, 0, "épisode invalide"))
            return@suspendCancellableCoroutine
        }

        val main = Handler(Looper.getMainLooper())
        val done = AtomicBoolean(false)
        val activeToken = AtomicReference<String?>(null)
        val embeds = linkedMapOf<String, String>()
        val languagesByToken = linkedMapOf<String, String>()
        val medias = linkedMapOf<String, FlemmixMediaWebView.Media>()
        val pendingMedias = linkedMapOf<String, Pair<String, Map<String, String>>>()
        var firstEmbed: String? = null
        var view: WebView? = null
        var scrollKeeper: FlemmixKeepPlayerVisible? = null
        var visiblePanel: ViewGroup? = null
        var deadline: Runnable? = null
        var attempted = 0
        var resolved = 0
        var unavailableGroups = 0
        var usedGroups = 0
        var readyChecks = 0

        fun finish(status: String) {
            if (!done.compareAndSet(false, true)) return
            deadline?.let(main::removeCallbacks)
            scrollKeeper?.stop()
            scrollKeeper = null
            activeToken.set(null)
            val result = Result(firstEmbed, embeds.toMap(), medias.toMap(), attempted, resolved,
                status, languagesByToken.toMap())
            main.post {
                runCatching {
                    view?.let { w ->
                        FlemmixWebViewPanel.remove(w, visiblePanel)
                        w.stopLoading()
                        w.onPause()
                        w.destroy()
                    }
                }
                visiblePanel = null
                view = null
                if (continuation.isActive) continuation.resume(result)
            }
        }

        // Never capture an iframe URL while its player is below/above the
        // WebView viewport. The site can defer the real iframe until scrolled.
        fun readIframe(w: WebView, callback: (String) -> Unit) {
            val keeper = scrollKeeper
            if (keeper == null) {
                callback("")
                return
            }
            keeper.beforeCapture(1_100L) { inView ->
                if (done.get()) return@beforeCapture
                if (!inView) {
                    callback("")
                } else {
                    w.evaluateJavascript(currentIframeScript()) { value ->
                        if (!done.get()) callback(decodeJsString(value))
                    }
                }
            }
        }

        fun storeMedia(token: String, raw: String, headers: Map<String, String>): Boolean {
            if (done.get() || medias.containsKey(token)) return false
            val embed = embeds[token] ?: return false
            if (!FlemmixNative.accepts(raw, embed)) return false
            val headerReferer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
            // Avoid attributing a late media request from the previous host
            // to the next reader while both iframe loads overlap.
            if (headerReferer != null && FlemmixHostFamilies.isKnownHost(headerReferer)) {
                val sourceHost = runCatching { URI(headerReferer).host }.getOrNull()
                val playerHost = runCatching { URI(embed).host }.getOrNull()
                if (sourceHost != null && playerHost != null &&
                    !sourceHost.equals(playerHost, true) &&
                    !sourceHost.endsWith(".$playerHost", true)) return false
            }
            val referer = headerReferer
                ?.takeIf { runCatching { URI(it).scheme == "https" }.getOrDefault(false) }
                ?: embed
            val agent = view?.settings?.userAgentString
            val origin = headers.entries.firstOrNull { it.key.equals("Origin", true) }?.value
                ?.takeIf { runCatching { URI(it).scheme == "https" }.getOrDefault(false) }
            val media = FlemmixMediaWebView.Media(raw, referer, agent, origin)
            medias[token] = media
            // Report the media immediately, not only after every other button
            // has been clicked. This callback must remain non-blocking.
            runCatching { onMedia?.invoke(token, media) }
            return true
        }

        fun saveEmbed(token: String, url: String) {
            val previous = embeds.put(token, url)
            if (previous == null) resolved++
            pendingMedias.remove(token)?.let { pending ->
                storeMedia(token, pending.first, pending.second)
            }
            // Non-blocking notification: native HTTP extraction begins as soon
            // as this iframe resolves, while the fiche WebView continues clicks.
            if (previous != url) runCatching {
                onEmbed?.invoke(token, url, languagesByToken[token])
            }
        }

        fun observeMedia(raw: String, headers: Map<String, String>) {
            if (done.get() || FlemmixMediaWebView.mediaType(raw) == null) return
            val token = activeToken.get() ?: return
            main.post {
                if (done.get() || medias.containsKey(token)) return@post
                if (!storeMedia(token, raw, headers) && !embeds.containsKey(token)) {
                    pendingMedias.putIfAbsent(token, raw to headers)
                }
            }
        }

        fun parseGroups(encoded: String): List<Group> {
            val root = runCatching { JSONObject(encoded) }.getOrNull() ?: return emptyList()
            if (!root.optBoolean("playSafe")) return emptyList()
            val arr = root.optJSONArray("groups") ?: return emptyList()
            val result = mutableListOf<Group>()
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val language = row.optString("language")
                if (language !in setOf("movie", "vf", "vs")) continue
                val values = row.optJSONArray("tokens") ?: continue
                val tokens = buildList {
                    val seen = hashSetOf<String>()
                    for (j in 0 until values.length()) {
                        val token = values.optString(j)
                        if (token.startsWith("fx1_") && token.length <= 8192 && seen.add(token)) {
                            add(Target(token, language))
                        }
                    }
                }
                if (tokens.isNotEmpty()) result.add(Group(language, tokens))
            }
            return result
        }

        fun collectGroups(w: WebView, groups: List<Group>) {
            for (group in groups) {
                for (target in group.targets) {
                    languagesByToken.putIfAbsent(target.token, group.language)
                }
            }
            runCatching { onGroups?.invoke(languagesByToken.toMap()) }
            fun nextGroup(groupIndex: Int) {
                if (done.get()) return
                if (groupIndex >= groups.size) {
                    finish("${resolved}/${attempted} iframe(s), ${medias.size} média(s), " +
                        "$usedGroups groupe(s), $unavailableGroups groupe(s) non sélectionné(s)")
                    return
                }
                val group = groups[groupIndex]
                fun startButtons(startIndex: Int = 0, knownIframe: String? = null) {
                    usedGroups++
                    fun clickAt(index: Int, previous: String) {
                        if (done.get()) return
                        if (index >= group.targets.size) {
                            activeToken.set(null)
                            main.postDelayed({ nextGroup(groupIndex + 1) }, 100L)
                            return
                        }
                        val target = group.targets[index]
                        attempted++
                        activeToken.set(target.token)
                        // First scroll the player into view, then perform the
                        // ordinary DOM click. No isTrusted impersonation.
                        scrollKeeper?.beforeCapture(1_100L) { inView ->
                            if (done.get()) return@beforeCapture
                            if (!inView) {
                                main.post { clickAt(index + 1, previous) }
                                return@beforeCapture
                            }
                            w.evaluateJavascript(clickScript(target, episode)) { returned ->
                                if (done.get()) return@evaluateJavascript
                                if (decodeJsString(returned) != "clicked") {
                                    main.post { clickAt(index + 1, previous) }
                                    return@evaluateJavascript
                                }
                                val start = android.os.SystemClock.elapsedRealtime()
                                fun poll() {
                                    if (done.get()) return
                                    readIframe(w) { current ->
                                        if (done.get()) return@readIframe
                                        val known = current.isNotBlank() && FlemmixHostFamilies.isKnownHost(current)
                                        val changed = current != previous
                                        // The movie first player is already active. For a series,
                                        // never reuse an iframe from the site's default episode.
                                        val firstAlreadyActive = episode == null && groupIndex == 0 && index == 0 && known
                                        val accepted = known && (changed || firstAlreadyActive)
                                        if (accepted && !embeds.containsKey(target.token)) {
                                            saveEmbed(target.token, current)
                                            if (firstAlreadyActive) firstEmbed = current
                                        }
                                        if (accepted) {
                                            // Give the embedded browser time to request its manifest.
                                            main.postDelayed({ clickAt(index + 1, current) }, MEDIA_SETTLE_MS)
                                        } else if (android.os.SystemClock.elapsedRealtime() - start >= CLICK_WAIT_MS) {
                                            main.postDelayed({ clickAt(index + 1, current.ifBlank { previous }) }, 80L)
                                        } else {
                                            main.postDelayed({ poll() }, POLL_MS)
                                        }
                                    }
                                }
                                main.postDelayed({ poll() }, 100L)
                            }
                        }
                    }
                    if (knownIframe != null) {
                        clickAt(startIndex, knownIframe)
                    } else {
                        readIframe(w) { before ->
                            // Only the film's initial iframe belongs unambiguously to the first
                            // target. A series starts on a different default episode.
                            if (episode == null && firstEmbed == null &&
                                FlemmixHostFamilies.isKnownHost(before)) firstEmbed = before
                            clickAt(0, before)
                        }
                    }
                }
                if (episode == null) {
                    startButtons()
                } else {
                    // The site's .clicbtn handler automatically clicks its first
                    // reader. Preserve that response before starting readers 2/3.
                    readIframe(w) { beforeSelection ->
                        activeToken.set(group.targets.first().token)
                        w.evaluateJavascript(episodeSelectScript(episode, group.language)) { returned ->
                            if (done.get()) return@evaluateJavascript
                            if (decodeJsString(returned) != "selected") {
                                unavailableGroups++
                                activeToken.set(null)
                                nextGroup(groupIndex + 1)
                                return@evaluateJavascript
                            }
                            val started = android.os.SystemClock.elapsedRealtime()
                            fun awaitSelected() {
                                if (done.get()) return
                                w.evaluateJavascript(episodeSelectedScript(episode, group.language)) { check ->
                                    if (done.get()) return@evaluateJavascript
                                    if (decodeJsString(check) == "yes") {
                                        // Wait for the iframe loaded for the requested
                                        // episode, not the site's previous default one.
                                        val waitStart = android.os.SystemClock.elapsedRealtime()
                                        fun waitForAutoPlayer() {
                                            if (done.get()) return
                                            readIframe(w) { current ->
                                                if (done.get()) return@readIframe
                                                if (current != beforeSelection &&
                                                    FlemmixHostFamilies.isKnownHost(current)) {
                                                    saveEmbed(group.targets.first().token, current)
                                                    attempted++
                                                    main.postDelayed({ startButtons(1, current) }, MEDIA_SETTLE_MS)
                                                } else if (android.os.SystemClock.elapsedRealtime() - waitStart >= 850L) {
                                                    // No auto-switch, click the first
                                                    // player normally inside the chosen block.
                                                    startButtons()
                                                } else {
                                                    main.postDelayed({ waitForAutoPlayer() }, POLL_MS)
                                                }
                                            }
                                        }
                                        main.postDelayed({ waitForAutoPlayer() }, 150L)
                                    } else if (android.os.SystemClock.elapsedRealtime() - started > 1_800L) {
                                        unavailableGroups++
                                        activeToken.set(null)
                                        nextGroup(groupIndex + 1)
                                    } else {
                                        main.postDelayed({ awaitSelected() }, POLL_MS)
                                    }
                                }
                            }
                            main.postDelayed({ awaitSelected() }, 130L)
                        }
                    }
                }
            }
            nextGroup(0)
        }

        continuation.invokeOnCancellation { finish("annulé") }
        main.post {
            if (done.get()) return@post
            val activity = FlemmixRuntimeV16.currentActivity()
            val context = activity ?: (getContext() as? Context)
            if (context == null || (activity != null && (activity.isFinishing || activity.isDestroyed))) {
                finish("contexte WebView indisponible")
                return@post
            }
            try {
                val visible = FlemmixWebViewSettings.isVisible() && activity != null
                // Only the hidden mode suppresses real input events. A visible
                // panel is a normal, touch-enabled WebView for diagnosis.
                // Always isolate real user touches in quiet mode, including
                // after the optional visible debug panel is closed.
                val w = InputIsolatedWebView(context).apply {
                    // Hidden mode is behind the native UI, NOT an invisible WebView.
                    setBackgroundColor(Color.WHITE)
                    alpha = 1f
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            view.evaluateJavascript(muteMediaScript, null)
                        }

                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            if (!done.get() && request.method == "GET") {
                                val uri = request.url.toString()
                                if (FlemmixMediaWebView.mediaType(uri) != null) {
                                    observeMedia(uri, request.requestHeaders)
                                }
                            }
                            return null
                        }
                    }
                }
                view = w
                // An attached, full-size, opaque WebView is essential for
                // lazy-loaded iframe requests. In quiet mode it is inserted
                // BELOW CloudStream's content, not made transparent/offscreen.
                val attached = if (activity != null && visible) {
                    visiblePanel = FlemmixWebViewPanel.attach(
                        activity, w, "Flemmix · fiche et lecteurs"
                    )
                    w.parent != null
                } else if (activity != null) {
                    FlemmixWebViewPanel.attachBehind(activity, w)
                } else false
                if (!attached) {
                    finish("impossible d'attacher la WebView de fiche à la fenêtre Android")
                    return@post
                }

                val timeout = Runnable { finish("expiration : ${resolved}/${attempted} iframe(s), ${medias.size} média(s)") }
                deadline = timeout
                main.postDelayed(timeout, timeoutMs)
                w.loadUrl(pageUrl)
                // The keeper must NOT zoom or scroll before the native tap.
                scrollKeeper = FlemmixKeepPlayerVisible(
                    w, FlemmixKeepPlayerVisible.Mode.FICHE, main
                )

                var tapStarted = false
                var tapSucceeded = false
                val start = android.os.SystemClock.elapsedRealtime()
                fun waitForPage() {
                    if (done.get()) return
                    if (!tapSucceeded) {
                        if (!tapStarted) {
                            tapStarted = true
                            nativeNeutralTap(w, main) { success ->
                                if (done.get()) return@nativeNeutralTap
                                if (!success) {
                                    finish("clic Android neutre non reçu avant dézoom")
                                } else {
                                    tapSucceeded = true
                                    scrollKeeper?.start()
                                    main.postDelayed({ waitForPage() }, 100L)
                                }
                            }
                        }
                        return
                    }
                    // This happens BEFORE even scanning the DOM for reader
                    // buttons/tokens: move the actual player into the viewport
                    // first so lazy reader URLs can populate.
                    scrollKeeper?.beforeCapture(2_400L) { aligned ->
                        if (done.get()) return@beforeCapture
                        if (!aligned) {
                            if (android.os.SystemClock.elapsedRealtime() - start >= READY_WAIT_MS) {
                                finish("lecteur non visible avant lecture des boutons")
                            } else {
                                main.postDelayed({ waitForPage() }, 200L)
                            }
                            return@beforeCapture
                        }
                        w.evaluateJavascript(targetsScript(episode)) { returned ->
                            if (done.get()) return@evaluateJavascript
                            val groups = parseGroups(decodeJsString(returned))
                            if (groups.isNotEmpty()) {
                                // First scroll the actual embedded player into
                                // view (so lazy iframes can load), THEN resolve
                                // the first and subsequent player URLs.
                                scrollKeeper?.beforeCapture(2_800L) { inView ->
                                    if (done.get()) return@beforeCapture
                                    if (inView) {
                                        collectGroups(w, groups)
                                    } else if (android.os.SystemClock.elapsedRealtime() - start >= READY_WAIT_MS) {
                                        finish("lecteur non visible après défilement de la fiche")
                                    } else {
                                        main.postDelayed({ waitForPage() }, 200L)
                                    }
                                }
                            } else if (android.os.SystemClock.elapsedRealtime() - start >= READY_WAIT_MS) {
                                finish("aucun lecteur pour ${episode?.let { "épisode $it" } ?: "le film"} dans le DOM")
                            } else {
                                readyChecks++
                                main.postDelayed({ waitForPage() }, if (readyChecks < 6) 180L else 350L)
                            }
                        }
                    }
                }
                main.postDelayed({ waitForPage() }, 300L)
            } catch (error: Exception) {
                finish("WebView de fiche indisponible : ${error.javaClass.simpleName}")
            }
        }
    }
}
