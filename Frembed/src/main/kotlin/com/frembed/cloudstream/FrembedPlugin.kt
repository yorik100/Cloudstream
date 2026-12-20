package com.frembed.cloudstream

import android.content.Context
import android.content.ContextWrapper
import android.app.Activity
import android.app.AlertDialog
import android.widget.CheckBox
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@CloudstreamPlugin
class FrembedPlugin : Plugin() {
    private val discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun load(context: Context) {
        FrembedVipWebView.init(context)
        FrembedWebViewSettings.init(context)
        val provider = FrembedProvider()
        registerMainAPI(provider)
        openSettings = { screen ->
            // Same CloudStream settings entry point used by Flemmix.
            fun activityFrom(context: Context?): Activity? {
                var current = context
                val seen = HashSet<Context>()
                while (current != null && seen.add(current)) {
                    when (current) {
                        is Activity -> return current
                        is ContextWrapper -> current = current.baseContext
                        else -> return null
                    }
                }
                return null
            }
            val activity = activityFrom(screen) ?: FrembedVipWebView.settingsActivity()
            activity?.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    val checkbox = CheckBox(activity).apply {
                        text = "Afficher la WebView VIP (diagnostic)"
                        isChecked = FrembedWebViewSettings.isVisible()
                        val padding = (16 * resources.displayMetrics.density).toInt()
                        setPadding(padding, padding / 2, padding, padding / 2)
                        setOnCheckedChangeListener { _, checked ->
                            FrembedWebViewSettings.setVisible(activity, checked)
                        }
                    }
                    AlertDialog.Builder(activity)
                        .setTitle("Frembed · WebView VIP")
                        .setMessage("Le réglage s'applique à la prochaine récupération VIP. " +
                            "Désactivé : WebView à opacité 0.00, non interactive. " +
                            "Activé : WebView visible avec bouton Masquer.")
                        .setView(checkbox)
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
