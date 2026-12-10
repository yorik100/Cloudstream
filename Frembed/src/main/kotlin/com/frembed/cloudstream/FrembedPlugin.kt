package com.frembed.cloudstream

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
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
        val appContext = context.applicationContext ?: context
        val mainHandler = Handler(Looper.getMainLooper())
        val provider = FrembedProvider { message ->
            mainHandler.post {
                Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
            }
        }
        registerMainAPI(provider)

        discoveryScope.launch {
            runCatching { provider.prepareDomain() }
        }
    }
}
