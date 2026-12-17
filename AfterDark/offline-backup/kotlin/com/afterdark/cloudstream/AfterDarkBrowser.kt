package com.afterdark.cloudstream

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/** One session per plugin instance. Android's normal WebView profile holds site cookies. */
internal class AfterDarkBrowser(context: Context) : Application.ActivityLifecycleCallbacks {
    private val app = context.applicationContext as? Application
    private val lock = Mutex()
    private val home = AfterDarkHomeRequests<String, String>(ttlMs = 600_000L)
    private var foreground: WeakReference<Activity?> = WeakReference(findActivity(context))
    private var active: AfterDarkWindow? = null
    @Volatile private var disposed = false

    init {
        app?.registerActivityLifecycleCallbacks(this)
        Log.i(TAG, "AfterDark v164 · WebView Chrome 159 · gostrm.mom")
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityResumed(activity: Activity) {
        if (!disposed) foreground = WeakReference(activity)
    }
    override fun onActivityPaused(activity: Activity) {
        if (foreground.get() === activity) {
            active?.cancel("GoStrm fermé car CloudStream a quitté le premier plan.")
            foreground.clear()
        }
    }
    override fun onActivityStopped(activity: Activity) = onActivityPaused(activity)
    override fun onActivityDestroyed(activity: Activity) = onActivityPaused(activity)

    fun dispose() {
        disposed = true
        app?.unregisterActivityLifecycleCallbacks(this)
        Handler(Looper.getMainLooper()).post {
            active?.cancel("Extension AfterDark déchargée.")
            foreground.clear()
        }
    }

    private suspend fun foregroundActivity(): Activity {
        repeat(30) {
            if (disposed) throw ErrorLoadingException("Extension AfterDark déchargée.")
            val current = foreground.get()
            if (current != null && !current.isFinishing && !current.isDestroyed &&
                current.window?.decorView?.isAttachedToWindow == true) return current
            delay(100)
        }
        throw ErrorLoadingException("Ouvre AfterDark au premier plan dans CloudStream pour Android.")
    }

    private suspend fun visit(
        request: PlaybackRequest?, limitMs: Long,
        action: suspend (AfterDarkWindow) -> Unit,
    ) = lock.withLock {
        withContext(Dispatchers.Main.immediate) {
            val stopped = CompletableDeferred<String>()
            val window = AfterDarkWindow(foregroundActivity(), request) { stopped.complete(it) }
            active = window
            try {
                window.open()
                withTimeoutOrNull(limitMs) {
                    coroutineScope {
                        val work = async { action(window) }
                        try {
                            select<Unit> {
                                stopped.onAwait { throw ErrorLoadingException(it) }
                                work.onAwait { Unit }
                            }
                        } finally {
                            work.cancel()
                        }
                    }
                } ?: throw ErrorLoadingException(window.timeoutMessage())
            } catch (e: CancellationException) {
                throw e
            } catch (e: ErrorLoadingException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Échec de la session WebView (${e.javaClass.simpleName})")
                throw ErrorLoadingException("Échec de la fenêtre GoStrm (${e.javaClass.simpleName}).")
            } finally {
                active = null
                window.close()
            }
        }
    }

    suspend fun requireSite(): String = home.get(AfterDarkWebPolicy.ORIGIN) {
        visit(null, 85_000L) { window ->
            while (window.poll()?.optString("state") != "ready") delay(350)
        }
        Log.i(TAG, "Accueil GoStrm reconnu. Catalogue et recherche autorisés.")
        AfterDarkWebPolicy.ORIGIN
    }

    suspend fun play(
        request: PlaybackRequest,
        resolve: suspend (List<ParsedSource>, suspend () -> Unit) -> Unit,
    ) {
        requireSite()
        val seen = HashSet<List<String>>()
        var delivered = false
        try {
            visit(request, 210_000L) { window ->
                Log.i(TAG, "Ouverture du lecteur ${request.sessionKey}")
                while (!delivered) {
                    val page = window.poll()
                    if (page == null || page.optString("state") != "player") {
                        delay(350)
                        continue
                    }
                    val observed = window.drainObserved()
                    val batch = withContext(Dispatchers.Default) {
                        val groups = AfterDarkWebPolicy.fromStreams(page.optString("streams"), request)
                        fun candidates(name: String, fromVideo: Boolean, limit: Int): List<ParsedSource> {
                            val array = page.optJSONArray(name) ?: return emptyList()
                            return (0 until minOf(array.length(), limit)).mapNotNull { i ->
                                AfterDarkWebPolicy.observed(array.optString(i), request, fromVideo = fromVideo)
                            }
                        }
                        val direct = candidates("media", true, 4) + candidates("recent", false, 10)
                        val urls = groups.map { it.url }.toSet()
                        (groups + (observed + direct).filterNot { it.url in urls })
                            .sortedBy { AfterDarkSourcePolicy.isEmbed(it) }
                            .filter { seen.size < 96 && seen.add(AfterDarkSourcePolicy.sourceKey(it)) }
                    }
                    if (batch.isEmpty()) {
                        delay(350)
                        continue
                    }
                    Log.i(TAG, "Sources candidates ${batch.size} · ${request.sessionKey}")
                    window.status("Vérification des sources de lecture…")
                    withContext(Dispatchers.IO) {
                        resolve(batch) {
                            withContext(Dispatchers.Main.immediate) {
                                if (!window.stillOnTarget()) {
                                    throw ErrorLoadingException("La page a changé pendant la vérification du flux.")
                                }
                                delivered = true
                                window.close()
                                Log.i(TAG, "Flux validé. Fenêtres GoStrm fermées.")
                            }
                        }
                    }
                    if (!delivered) window.status("Aucun flux vérifié. Sélectionne un autre lecteur sur le site.")
                }
            }
        } catch (e: ErrorLoadingException) {
            if (!delivered) {
                home.invalidate(AfterDarkWebPolicy.ORIGIN)
                throw e
            }
            Log.w(TAG, "Fin de la recherche après publication d’un flux.")
        }
    }

    private companion object {
        const val TAG = "AfterDarkWeb"
        fun findActivity(context: Context): Activity? {
            var c = context
            repeat(12) {
                val current = c
                if (current is Activity) return current
                c = (current as? ContextWrapper)?.baseContext ?: return null
            }
            return null
        }
    }
}
