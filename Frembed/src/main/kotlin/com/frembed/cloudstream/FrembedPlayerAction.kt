package com.frembed.cloudstream

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class FrembedVipAction(provider: FrembedProvider) :
    FrembedPlayerAction(provider, FrembedPlayer.VIP, "Frembed · Lecteur VIP")

internal class FrembedFreeAction(provider: FrembedProvider) :
    FrembedPlayerAction(provider, FrembedPlayer.FREE, "Frembed · Lecteur gratuit")

internal abstract class FrembedPlayerAction(
    private val provider: FrembedProvider,
    private val player: FrembedPlayer,
    private val label: String,
) : VideoClickAction() {
    override val name = txt(label)

    override fun shouldShow(context: Context?, video: ResultEpisode?): Boolean {
        if (video == null || video.apiName != provider.name) return false
        val request = FrembedPlaybackRequest.decode(video.data) ?: return false
        return player.offered(request.players)
    }

    override suspend fun runAction(context: Context?, video: ResultEpisode, result: LinkLoadingResult, index: Int?) {
        val activity = context as? Activity ?: throw ErrorLoadingException("Ouvre la fiche dans CloudStream.")
        val request = FrembedPlaybackRequest.decode(video.data) ?: throw ErrorLoadingException("Titre Frembed invalide")
        val origin = provider.prepareDomain()
        withContext(Dispatchers.Main) {
            if (!activity.isFinishing && !activity.isDestroyed) {
                FrembedPlayerWindow(activity, label, player, request, origin).show()
            }
        }
    }
}
