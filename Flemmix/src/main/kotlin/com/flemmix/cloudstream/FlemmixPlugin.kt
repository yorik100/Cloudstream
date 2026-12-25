package com.flemmix.cloudstream

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.widget.CheckBox
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@CloudstreamPlugin
class FlemmixPlugin : Plugin() {
    private val discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun load(context: Context) {
        FlemmixRuntimeV16.init(context)
        FlemmixWebViewSettings.init(context)
        val provider = FlemmixProvider()
        registerMainAPI(provider)
        openSettings = { screen ->
            val activity = FlemmixRuntimeV16.currentActivity(screen)
                ?: FlemmixRuntimeV16.currentActivity()
            activity?.let { FlemmixRuntimeV16.init(it) }
            activity?.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    val showWebView = CheckBox(activity).apply {
                        text = "Afficher la WebView de récupération (fiche et lecteurs)"
                        isChecked = FlemmixWebViewSettings.isVisible()
                        val padding = (16 * resources.displayMetrics.density).toInt()
                        setPadding(padding, padding / 2, padding, padding / 2)
                        setOnCheckedChangeListener { _, checked ->
                            FlemmixWebViewSettings.setVisible(activity, checked)
                        }
                    }
                    fun diagnostic() = FlemmixPlaybackDiagnostics.read(activity.filesDir, provider.playbackReport)
                    AlertDialog.Builder(activity)
                        .setTitle("Flemmix v71 · diagnostic de lecture")
                        .setMessage(diagnostic())
                        .setView(showWebView)
                        .setNeutralButton("Copier le diagnostic") { _, _ ->
                            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText("Flemmix diagnostic", diagnostic()),
                            )
                        }
                        .setNegativeButton("Tester les extracteurs") { _, _ -> FlemmixExtractorTest.show(activity, discoveryScope, provider) }
                        .setPositiveButton("Fermer", null)
                        .show()
                }
            }
        }

        discoveryScope.launch {
            runCatching { provider.prepareDomain() }
        }
    }
}

object FlemmixRuntimeV16 {
    @Volatile private var contextRef: WeakReference<Context>? = null
    @Volatile internal var filesDirectory: File? = null
        private set

    fun init(context: Context) {
        contextRef = WeakReference(context)
        filesDirectory = runCatching { context.filesDir }.getOrNull()
    }

    fun currentActivity(context: Context? = contextRef?.get()): Activity? {
        var current: Context? = context
        val visited = HashSet<Context>()
        while (current != null && visited.add(current)) {
            when (current) {
                is Activity -> return current
                is ContextWrapper -> current = current.baseContext
                else -> return null
            }
        }
        return null
    }
}
