package com.afterdark.cloudstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AfterDarkPlugin : Plugin() {
    private var browser: AfterDarkBrowser? = null

    override fun load(context: Context) {
        browser?.dispose()
        val session = AfterDarkBrowser(context)
        browser = session
        registerMainAPI(AfterDarkProvider(session))
    }

    override fun beforeUnload() {
        browser?.dispose()
        browser = null
        super.beforeUnload()
    }
}
