package com.flemmix.cloudstream

import java.io.File
import java.util.Date
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Settings and resolution may use separate provider instances and app-private
 * files directories. Store only the most recent bounded, aggregate snapshot. */
internal object FlemmixPlaybackDiagnostics {
    private const val NAME = "flemmix-playback-v71.txt"
    private const val LIMIT = 8_192
    private val lock = Any()
    private val serial = AtomicLong()
    private val io = CoroutineScope(Dispatchers.IO)
    @Volatile private var recent: Pair<Long, String>? = null

    fun record(message: String) {
        val time = System.currentTimeMillis()
        val text = "Flemmix v71 · ${Date(time)}\n" +
            message.replace(Regex("""https?://\S+|fx1_\S+"""), "[masqué]").take(LIMIT)
        val ticket = serial.incrementAndGet()
        recent = time to text
        // Never block the browser's event thread on disk I/O. Coalesce obsolete
        // updates and use a temporary file so a reader sees a complete report.
        io.launch {
            synchronized(lock) {
                if (ticket != serial.get()) return@synchronized
                runCatching {
                    val dir = FlemmixRuntimeV16.filesDirectory ?: return@runCatching
                    val tmp = File(dir, "$NAME.tmp")
                    val destination = File(dir, NAME)
                    tmp.writeText(text)
                    if (!tmp.renameTo(destination)) {
                        destination.writeText(text)
                        tmp.delete()
                    }
                    Unit
                }
            }
        }
    }

    fun read(directory: File, fallback: String): String {
        val memory = recent
        val latest = listOf(
            File(directory, NAME),
            File(directory.parentFile, "isolation/worker/files/$NAME"),
        ).filter { file -> runCatching { file.isFile && file.length() in 1L..32_768L }.getOrDefault(false) }
            .maxByOrNull { it.lastModified() }
        if (latest != null && latest.lastModified() >= (memory?.first ?: 0L)) {
            runCatching { latest.readText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return memory?.second ?: fallback.ifBlank { "Aucune demande de lecture enregistrée par Flemmix v71." }
    }
}
