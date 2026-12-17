package com.purstream.cloudstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PurstreamPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(PurstreamProvider())
    }
}
