package com.flemmix.cloudstream

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.EditText
import kotlinx.coroutines.*
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

internal object FlemmixExtractorTest {
    fun show(activity: Activity, scope: CoroutineScope, provider: FlemmixProvider) {
        val input = EditText(activity).apply {
            hint = "vidmoly https://...\nmixdrop https://...\nvoe https://..."
            minLines = 4
        }
        AlertDialog.Builder(activity)
            .setTitle("Tester un lecteur")
            .setMessage("Colle une adresse HTTPS de lecteur par ligne. Le nom est facultatif. " +
                "Le test utilise le chemin d’extraction natif et la WebView temporaire, sans charger la fiche ni enregistrer les URL.")
            .setView(input)
            .setNegativeButton("Annuler", null)
            .setPositiveButton("Tester") { _, _ ->
                val lines = input.text.toString().lineSequence().filter { it.isNotBlank() }.take(12).toList()
                scope.launch {
                    val report = mutableListOf("v52 · Test du lecteur hors fiche")
                    for (line in lines) {
                        val parts = line.trim().split(Regex("\\s+"), limit = 2)
                        val family = if (parts.size == 2) parts.first().lowercase() else ""
                        val url = parts.last()
                        val uri = runCatching { URI(url) }.getOrNull()
                        if (uri?.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) {
                            report.add("Entrée invalide : URL HTTPS requise")
                            continue
                        }
                        val count = AtomicInteger()
                        val start = android.os.SystemClock.elapsedRealtime()
                        val result = try {
                            val done = withTimeoutOrNull(8_000L) {
                                provider.extractServer(
                                    server = FlemmixServer(family, url),
                                    referer = null,
                                    subtitleCallback = {},
                                    callback = { count.incrementAndGet() },
                                    onDiagnostic = { report.add("${uri.host} · $it") },
                                )
                            }
                            if (done == null) "délai dépassé" else "${count.get()} flux reçu(s)"
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { "erreur ${e.javaClass.simpleName}" }
                        catch (e: LinkageError) { "incompatibilité ${e.javaClass.simpleName}" }
                        report.add("${uri.host} : $result ; ${android.os.SystemClock.elapsedRealtime() - start} ms")
                    }
                    val text = report.joinToString("\n")
                    withContext(Dispatchers.Main) {
                        if (!activity.isFinishing && !activity.isDestroyed) AlertDialog.Builder(activity)
                            .setTitle("Résultats v52")
                            .setMessage(text)
                            .setNeutralButton("Copier") { _, _ ->
                                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("Test v52", text))
                            }
                            .setPositiveButton("Fermer", null).show()
                    }
                }
            }.show()
    }
}
