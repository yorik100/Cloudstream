package com.animesama.cloudstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@CloudstreamPlugin
class AnimeSamaPlugin : Plugin() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun load(context: Context) {
        ASDebug.log("v23 PLUGIN LOAD")
        val provider = AnimeSamaProvider()
        registerMainAPI(provider)
        scope.launch { runCatching { provider.prepareDomain() } }
    }
}
