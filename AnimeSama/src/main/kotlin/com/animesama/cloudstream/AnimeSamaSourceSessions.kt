package com.animesama.cloudstream

import kotlinx.coroutines.Job
import java.net.URI

/**
 * One bounded lookup for an episode, shared by successive player requests.
 * Exactly one playable media URL is retained per published reader rank.
 * Different reader ranks are independent, even when they resolve to the
 * same media URL. Each validated reader is delivered to CloudStream as soon
 * as it is ready, without waiting for any slower or unavailable reader.
 * The remaining extraction jobs continue in the independent source worker.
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
            // Publish each validated reader immediately; don't hold it until
            // the slowest (or unavailable) reader has finished. The worker
            // runs separately from CloudStream's loadLinks job.
            linkSink?.let { sink ->
                ASDebug.log("HOST CALLBACK start rank=$rank")
                runCatching { sink(link) }
                    .onSuccess { ASDebug.log("HOST CALLBACK ok rank=$rank") }
                    .onFailure { ASDebug.log("HOST CALLBACK error rank=$rank ${it.javaClass.simpleName}") }
            }
            true
        }

        fun subtitle(language: String, url: String, subtitle: S) = synchronized(this@AnimeSamaSourceSessions) {
            if (!closed && !complete && active[key] === this) {
                val id = language to urlKey(url)
                if (!subtitles.containsKey(id)) {
                    subtitles[id] = subtitle
                    subtitleSink?.let { sink ->
                        runCatching { sink(subtitle) }.onFailure {
                            ASDebug.log("SUBTITLE CALLBACK error ${it.javaClass.simpleName}")
                        }
                    }
                }
            }
        }

        internal fun subscribe(onLink: (L) -> Unit, onSubtitle: (S) -> Unit) {
            // A re-entering host gets the links already validated, even if
            // the remaining readers are still being resolved.
            linkSink = if (complete) null else onLink
            subtitleSink = if (complete) null else onSubtitle
            subtitles.values.forEach { subtitle -> runCatching { onSubtitle(subtitle) } }
            links.toSortedMap().forEach { (rank, link) ->
                ASDebug.log("HOST CALLBACK replay rank=$rank complete=$complete")
                runCatching { onLink(link) }.onFailure {
                    ASDebug.log("HOST CALLBACK error rank=$rank ${it.javaClass.simpleName}")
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
            // Every validated link was already sent by publish(). Finish
            // only closes the session and releases the host callbacks.
            linkSink = null
            subtitleSink = null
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
