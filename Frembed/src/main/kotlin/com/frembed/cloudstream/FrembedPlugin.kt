package com.frembed.cloudstream

import android.app.AlertDialog
import android.content.Context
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
        FrembedWebViewSettings.init(context)
        FrembedVipWebView.init(context)
        val provider = FrembedProvider()
        registerMainAPI(provider)

        openSettings = { screen ->
            val activity = FrembedWebViewSettings.currentActivity(screen)
                ?: FrembedWebViewSettings.currentActivity()
            activity?.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    val checked = booleanArrayOf(
                        FrembedWebViewSettings.isVipEnabled(),
                        FrembedWebViewSettings.isVisible(),
                    )
                    AlertDialog.Builder(activity)
                        .setTitle("Frembed")
                        .setMultiChoiceItems(
                            arrayOf(
                                "Activer le lecteur VIP",
                                "Afficher la WebView VIP pendant la résolution",
                            ),
                            checked,
                        ) { _, which, enabled ->
                            checked[which] = enabled
                            when (which) {
                                0 -> FrembedWebViewSettings.setVipEnabled(enabled)
                                1 -> FrembedWebViewSettings.setVisible(enabled)
                            }
                        }
                        .setNeutralButton("Copier les logs VIP") { _, _ ->
                            val logs = FrembedVipDiagnostics.report()
                            val copied = FrembedVipLogClipboard.copy(activity, logs)
                            android.widget.Toast.makeText(
                                activity,
                                if (copied) "Logs VIP copiés : coller ici" else "Copie impossible dans CS3D",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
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
