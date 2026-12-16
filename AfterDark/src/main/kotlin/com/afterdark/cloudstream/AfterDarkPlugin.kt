package com.afterdark.cloudstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AfterDarkPlugin : Plugin() {

    override fun load(context: Context) {
        AfterDarkNativeHttps.initialize(context)
        AfterDarkTvGuest.initialize(context)
        AfterDarkTvAdGate.reset()
        // Delete values written by older resolver versions. The current
        // domain is deliberately cached in RAM only.
        context.getSharedPreferences(
            AfterDarkDomainResolver.LEGACY_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        ).edit().clear().apply()

        val provider = AfterDarkProvider()
        registerMainAPI(provider)

        // TMDB home/search require no GoStrm origin test. Native domain
        // discovery only runs if TV guest playback cannot supply sources.
    }
}
