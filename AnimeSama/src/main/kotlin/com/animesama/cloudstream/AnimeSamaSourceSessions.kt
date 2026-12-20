package com.animesama.cloudstream

import kotlinx.coroutines.Job
import java.net.URI

/**
 * One bounded lookup for an episode, shared by successive player requests.
 * Exactly one playable media URL is retained per published reader rank.
 * Different reader ranks are independent, even when they resolve to the
 * same media URL. No result is emitted until the other ranks are processed.
 *
 * Strict all-before-play contract: collect without calling the host callbacks,
 * then publish the complete batch when the worker finishes (or times out).
 * Otherwise CloudStream/CS3D can auto-start and cancel its source scan after
 * the first resolved reader, leaving the other readers unavailable.
 */
internal class AnimeSamaSourceSessions<K, L, S>(
    private val cacheMs: Long = 120_000L,
    private val maxSessions: Int = 6,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val active = LinkedHashMap<K, Session>()

    inner class Session internal constructor(private val key: K, private val createdAt: Long) {
        private val links = LinkedHashMap<Int, L>()
        private val subtitles = LinkedHashMap<Pair<String, String>, S>()
        private var linkSink: ((L) -> Unit)? = null
        private var subtitleSink: ((S) -> Unit)? = null
        private var closed = false
        private var complete = false
        private var expectedRanks = emptySet<Int>()
        var worker: Job? = null
            private set

        fun start(job: Job) = synchronized(this@AnimeSamaSourceSessions) {
            if (closed) job.cancel() else worker = job
        }

        fun acceptedRanks(): Set<Int> = synchronized(this@AnimeSamaSourceSessions) { links.keys.toSet() }
        fun hasSources(): Boolean = synchronized(this@AnimeSamaSourceSessions) { links.isNotEmpty() }
        fun hasRank(rank: Int): Boolean = synchronized(this@AnimeSamaSourceSessions) { rank in links }

        fun expectReaders(ranks: Set<Int>) = synchronized(this@AnimeSamaSourceSessions) {
            if (!complete) expectedRanks = expectedRanks + ranks
        }

        fun publish(rank: Int, url: String, link: L): Boolean = synchronized(this@AnimeSamaSourceSessions) {
            // Deduplicate within each published reader, never across readers.
            // Two different reader buttons may legitimately lead to the same
            // CDN media URL. The global URL filter in v20 silently removed one.
            if (url.isBlank() || closed || complete || active[key] !== this || rank in links) {
                ASDebug.log("SESSION REJECT rank=$rank blank=${url.isBlank()} closed=$closed complete=$complete active=${active[key] === this} duplicate=${rank in links}")
                return@synchronized false
            }
            links[rank] = link
            // Do not invoke the host callback yet. Its first result may cause
            // immediate playback and cancellation of all other pending readers.
            // Every usable link stays buffered until finish().
            true
        }

        fun subtitle(language: String, url: String, subtitle: S) = synchronized(this@AnimeSamaSourceSessions) {
            if (!closed && !complete && active[key] === this) {
                val id = language to urlKey(url)
                if (!subtitles.containsKey(id)) {
                    subtitles[id] = subtitle
                }
            }
        }

        internal fun subscribe(onLink: (L) -> Unit, onSubtitle: (S) -> Unit) {
            // An in-flight session must not leak partial results on re-entry.
            // Only a finished session may replay its cached batch.
            linkSink = onLink
            subtitleSink = onSubtitle
            if (complete) {
                subtitles.values.forEach { subtitle -> runCatching { onSubtitle(subtitle) } }
                links.toSortedMap().forEach { (rank, link) ->
                    ASDebug.log("HOST CALLBACK start rank=$rank")
                    runCatching { onLink(link) }.onSuccess { ASDebug.log("HOST CALLBACK ok rank=$rank") }.onFailure { ASDebug.log("HOST CALLBACK error rank=$rank ${it.javaClass.simpleName}") }
                }
            }
        }

        internal fun isFresh() = !closed && now() - createdAt < cacheMs &&
            (!complete || (links.isNotEmpty() && expectedRanks.isNotEmpty() &&
                links.keys.containsAll(expectedRanks)))

        fun finish() = synchronized(this@AnimeSamaSourceSessions) {
            if (closed || complete) return@synchronized
            ASDebug.log("SESSION FINISH expected=$expectedRanks actual=${links.keys} sink=${linkSink != null}")
            complete = true
            // Publish all completed results back-to-back, with no suspension
            // between callbacks. Subtitles are available before the player sees
            // the first video link. There is deliberately no early release.
            val onLink = linkSink
            val onSubtitle = subtitleSink
            linkSink = null
            subtitleSink = null
            if (onSubtitle != null) {
                subtitles.values.forEach { track -> runCatching { onSubtitle(track) } }
            }
            if (onLink != null) {
                links.toSortedMap().forEach { (rank, link) ->
                    ASDebug.log("HOST CALLBACK start rank=$rank")
                    runCatching { onLink(link) }.onSuccess { ASDebug.log("HOST CALLBACK ok rank=$rank") }.onFailure { ASDebug.log("HOST CALLBACK error rank=$rank ${it.javaClass.simpleName}") }
                }
            }
        }

        internal fun stop() {
            closed = true
            linkSink = null
            subtitleSink = null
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
