package com.animesama.cloudstream

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.net.URI

/**
 * One bounded lookup for an episode, shared by successive player requests.
 * Links remain associated with their published reader rank: the same reader
 * cannot be announced twice, even if its signed URL changes during a retry.
 */
internal class AnimeSamaSourceSessions<K, L, S>(
    private val cacheMs: Long = 120_000L,
    private val maxSessions: Int = 6,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val active = LinkedHashMap<K, Session>()

    inner class Session internal constructor(private val key: K, private val createdAt: Long) {
        val firstResult = CompletableDeferred<Boolean>()
        private val links = LinkedHashMap<Int, Pair<String, L>>()
        private val urls = mutableSetOf<String>()
        private val subtitles = LinkedHashMap<Pair<String, String>, S>()
        private var linkSink: ((L) -> Unit)? = null
        private var subtitleSink: ((S) -> Unit)? = null
        private var closed = false
        private var complete = false
        var worker: Job? = null
            private set

        fun start(job: Job) = synchronized(this@AnimeSamaSourceSessions) {
            if (closed) job.cancel() else worker = job
        }

        fun acceptedRanks(): Set<Int> = synchronized(this@AnimeSamaSourceSessions) { links.keys.toSet() }
        fun hasSources(): Boolean = synchronized(this@AnimeSamaSourceSessions) { links.isNotEmpty() }
        fun hasRank(rank: Int): Boolean = synchronized(this@AnimeSamaSourceSessions) { rank in links }

        fun publish(rank: Int, url: String, link: L): Boolean = synchronized(this@AnimeSamaSourceSessions) {
            val id = urlKey(url)
            if (closed || active[key] !== this || rank in links || id in urls) return@synchronized false
            links[rank] = id to link
            urls.add(id)
            // A closed player UI should not stop resolution of the remaining readers.
            runCatching { linkSink?.invoke(link) }
            firstResult.complete(true)
            true
        }

        fun subtitle(language: String, url: String, subtitle: S) = synchronized(this@AnimeSamaSourceSessions) {
            if (!closed && active[key] === this) {
                val id = language to urlKey(url)
                if (!subtitles.containsKey(id)) {
                    subtitles[id] = subtitle
                    runCatching { subtitleSink?.invoke(subtitle) }
                }
            }
        }

        internal fun subscribe(onLink: (L) -> Unit, onSubtitle: (S) -> Unit) {
            // All replay and publication are under the same lock, so newly
            // completed readers cannot race ahead of the previously cached ones.
            linkSink = onLink
            subtitleSink = onSubtitle
            links.values.forEach { (_, link) -> runCatching { onLink(link) } }
            subtitles.values.forEach { subtitle -> runCatching { onSubtitle(subtitle) } }
        }

        internal fun isFresh() = !closed && now() - createdAt < cacheMs && (!complete || links.isNotEmpty())

        fun finish() = synchronized(this@AnimeSamaSourceSessions) {
            complete = true
            firstResult.complete(links.isNotEmpty())
            // Drop old UI callbacks after the lookup; cached values can still
            // be replayed to the next loadLinks invocation.
            linkSink = null
            subtitleSink = null
        }

        internal fun stop() {
            closed = true
            linkSink = null
            subtitleSink = null
            firstResult.complete(links.isNotEmpty())
            worker?.cancel()
        }
    }

    /** Returns the existing lookup when the same episode was just reopened. */
    fun begin(key: K, onLink: (L) -> Unit, onSubtitle: (S) -> Unit): Pair<Session, Boolean> = synchronized(this) {
        active.entries.toList().forEach { (k, session) ->
            if (!session.isFresh()) {
                active.remove(k)
                session.stop()
            }
        }
        val existing = active[key]
        if (existing != null) {
            existing.subscribe(onLink, onSubtitle)
            return@synchronized existing to false
        }
        while (active.size >= maxSessions) {
            val oldest = active.entries.first()
            active.remove(oldest.key)
            oldest.value.stop()
        }
        val fresh = Session(key, now())
        active[key] = fresh
        fresh.subscribe(onLink, onSubtitle)
        fresh to true
    }

    private fun urlKey(raw: String): String {
        // Never strip query parameters: signed media and distinct files can
        // share a path. Only disregard fragments (not sent in HTTP requests).
        val trimmed = raw.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        if (uri.host == null || uri.userInfo != null) return trimmed
        val scheme = uri.scheme?.lowercase() ?: return trimmed
        val authority = uri.host.lowercase() + when {
            uri.port < 0 || (scheme == "https" && uri.port == 443) ||
                (scheme == "http" && uri.port == 80) -> ""
            else -> ":${uri.port}"
        }
        return "$scheme://$authority${uri.rawPath.orEmpty()}" +
            (uri.rawQuery?.let { "?$it" } ?: "")
    }
}
