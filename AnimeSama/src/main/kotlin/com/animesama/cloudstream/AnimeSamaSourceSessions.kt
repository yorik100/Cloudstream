package com.animesama.cloudstream

import kotlinx.coroutines.Job
import java.net.URI

/** A result belongs to one active loadLinks call, not to the episode cache. */
internal class AnimeSamaSourceSessions<K> {
    private val active = mutableMapOf<K, Session>()

    inner class Session internal constructor(private val key: K, internal val owner: Job) {
        private val ranks = mutableSetOf<Int>()
        private val urls = mutableSetOf<String>()
        private val subtitles = mutableSetOf<Pair<String, String>>()
        private fun current() = active[key] === this && owner.isActive

        fun acceptedRanks(): Set<Int> = synchronized(this@AnimeSamaSourceSessions) { ranks.toSet() }
        fun hasSources(): Boolean = synchronized(this@AnimeSamaSourceSessions) { ranks.isNotEmpty() }
        fun hasRank(rank: Int): Boolean = synchronized(this@AnimeSamaSourceSessions) { rank in ranks }

        fun publish(rank: Int, url: String, deliver: () -> Unit): Boolean = synchronized(this@AnimeSamaSourceSessions) {
            val id = urlKey(url)
            if (!current() || rank in ranks || id in urls) return@synchronized false
            ranks.add(rank)
            urls.add(id)
            try {
                deliver()
                true
            } catch (error: Throwable) {
                ranks.remove(rank)
                urls.remove(id)
                throw error
            }
        }

        fun subtitle(language: String, url: String, deliver: () -> Unit) = synchronized(this@AnimeSamaSourceSessions) {
            if (current() && subtitles.add(language to urlKey(url))) deliver()
        }

        fun close() = synchronized(this@AnimeSamaSourceSessions) {
            if (active[key] === this) active.remove(key)
        }
    }

    fun begin(key: K, owner: Job): Session {
        val next = Session(key, owner)
        val previous = synchronized(this) { active.put(key, next) }
        if (previous != null && previous.owner !== owner) previous.owner.cancel()
        return next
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
