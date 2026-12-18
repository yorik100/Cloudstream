package com.flemmix.cloudstream

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.EditText
import com.lagradost.cloudstream3.extractors.*
import com.lagradost.cloudstream3.utils.ExtractorApi
import kotlinx.coroutines.*
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

internal object FlemmixExtractorTest {
    private fun extractor(name: String): ExtractorApi? = when (name.lowercase()) {
        "vidmoly" -> Vidmoly()
        "mixdrop" -> MixDrop()
        "voe" -> Voe()
        "dood" -> DoodLaExtractor()
        "uqload" -> Uqload()
        "lulu" -> LuluStream()
        else -> null
    }

    fun show(activity: Activity, scope: CoroutineScope) {
        val input = EditText(activity).apply {
            hint = "vidmoly https://...\nmixdrop https://...\nvoe https://..."
            minLines = 4
        }
        AlertDialog.Builder(activity)
            .setTitle("Tests officiels indépendants")
            .setMessage("Une ligne par vidéo autorisée : famille URL HTTPS. Familles : vidmoly, mixdrop, voe, dood, uqload, lulu. Aucun lien enregistré. Test des callbacks, sans lecture.")
            .setView(input)
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Tester") { _, _ ->
                val lines = input.text.toString().lineSequence().filter { it.isNotBlank() }.take(12).toList()
                scope.launch {
                    val report = mutableListOf("v50 · Extracteurs officiels sans résolution Flemmix")
                    for (line in lines) {
                        val parts = line.trim().split(Regex("\\s+"), limit = 2)
                        val family = parts.first().lowercase()
                        val url = parts.getOrNull(1).orEmpty()
                        val uri = runCatching { URI(url) }.getOrNull()
                        if (uri?.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) {
                            report.add("Entrée invalide : URL HTTPS requise")
                            continue
                        }
                        val count = AtomicInteger()
                        val start = android.os.SystemClock.elapsedRealtime()
                        val result = try {
                            val api = extractor(family)
                            if (api == null) "famille non prise en charge" else {
                                val done = withTimeoutOrNull(15000L) {
                                    api.getUrl(url = url, referer = null, subtitleCallback = {}, callback = { count.incrementAndGet() })
                                    true
                                }
                                "${api.javaClass.simpleName} : ${if (done == true) "terminé" else "délai dépassé"} ; callbacks=${count.get()}"
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { "erreur ${e.javaClass.simpleName}" }
                        catch (e: LinkageError) { "incompatibilité ${e.javaClass.simpleName}" }
                        report.add("${uri.host} : $result ; ${android.os.SystemClock.elapsedRealtime() - start} ms")
                    }
                    val text = report.joinToString("\n")
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) AlertDialog.Builder(activity)
                            .setTitle("Résultats v50")
                            .setMessage(text)
                            .setNeutralButton("Copier") { _, _ ->
                                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("Test v50", text))
                            }
                            .setPositiveButton("Fermer", null).show()
                    }
                }
            }.show()
    }
}
