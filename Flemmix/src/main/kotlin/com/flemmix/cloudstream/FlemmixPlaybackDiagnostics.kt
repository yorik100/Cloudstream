package com.flemmix.cloudstream

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Date

/** Only aggregate progress, NEVER HTML, page URLs, playback URLs or cookies.
 * CS3D launches extension options as a separate plugin instance in the app,
 * while loadLinks runs in the sandbox. Its worker data directory is
 * <app-data>/isolation/worker, readable by the host but writable by the worker.
 */
internal object FlemmixPlaybackDiagnostics {
    private const val FILE_NAME = "flemmix-playback-v69.txt"
    private const val MAX_REPORT = 16_000
    private val lock = Any()

    @Volatile private var lastEvent: String = ""

    private fun reportFile(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun context(): Context? = runCatching {
        com.lagradost.api.getContext() as? Context
    }.getOrNull() ?: FlemmixRuntimeV16.currentActivity()

    fun event(message: String) {
        val safe = message.replace(Regex("https?://\\S+"), "[adresse masquée]")
            .take(350)
        lastEvent = safe
        Log.i("FlemmixPlayback", safe)
    }

    fun record(message: String) {
        // Bounded, atomic replacement of an aggregate report. Never write
        // tokens, DOM dumps, the original playback request or media URLs.
        val report = "Flemmix v69 · " + Date().toString() + "\n" +
            message.replace(Regex("https?://\\S+"), "[adresse masquée]")
                .takeLast(MAX_REPORT) +
            lastEvent.takeIf { it.isNotBlank() }?.let { "\nDernier événement : $it" }.orEmpty()
        synchronized(lock) {
            runCatching {
                val file = context()?.let(::reportFile)
                if (file != null) {
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, FILE_NAME + ".tmp")
                    tmp.writeText(report)
                    if (!tmp.renameTo(file)) {
                        file.writeText(report)
                        tmp.delete()
                    }
                }
            }.onFailure { Log.w("FlemmixPlayback", "Diagnostic non enregistré", it) }
        }
    }

    fun readForOptions(context: Context, inMemory: String): String {
        val local = reportFile(context)
        // CS3D uses a dedicated worker data folder; sandboxed plugin settings
        // are instantiated independently and cannot read provider fields.
        val worker = File(context.filesDir.parentFile, "isolation/worker/files/$FILE_NAME")
        val latest = listOf(local, worker)
            .filter { it.isFile }
            .maxByOrNull { it.lastModified() }
        if (latest != null) {
            return runCatching {
                val age = System.currentTimeMillis() - latest.lastModified()
                val note = if (age >= 10 * 60_000L) {
                    "Dernier diagnostic conservé (ancien de ${age / 60_000L} minutes).\n"
                } else ""
                note + latest.readText().takeLast(MAX_REPORT + 500)
            }.getOrElse { "Impossible de lire le diagnostic : ${it.javaClass.simpleName}" }
        }
        if (FlemmixDesktopWebView.isDesktop) {
            return "Aucun diagnostic reçu depuis le résolveur CS3D. " +
                "L'extension peut tourner dans un processus isolé : les champs de " +
                "l'instance Options ne reflètent pas ses lectures. " +
                "Lance une vidéo Flemmix, puis rouvre les options.\n" +
                "État local : $inMemory"
        }
        return inMemory
    }
}
