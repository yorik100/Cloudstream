package com.frembed.cloudstream

import android.os.Looper
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object FrembedPlayback {
    fun isInteractiveCall(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    suspend fun open(provider: FrembedProvider, request: FrembedPlaybackRequest): Boolean {
        val activity = CommonActivity.activity ?: return false
        val origin = withContext(Dispatchers.IO) { provider.prepareDomain() }
        if (activity !== CommonActivity.activity || activity.isFinishing || activity.isDestroyed) return false

        FrembedPlayerWindow(activity, "Frembed", FrembedPlayer.SITE, request, origin).show()
        return true
    }
}
