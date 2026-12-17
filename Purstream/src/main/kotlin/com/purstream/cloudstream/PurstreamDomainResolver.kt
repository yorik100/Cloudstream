package com.purstream.cloudstream

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.util.Locale

/** Resolve once per cache period, including concurrent home and search calls. */
internal class PurstreamDomainResolver(
    private val read: suspend (String) -> String?,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val mutex = Mutex()
    private var cached: String? = null
    private var validUntil = 0L

    // A failed request may refresh the domain once. Never send it back to the same host.
    suspend fun resolve(failed: String? = null): String? = mutex.withLock {
        cached?.takeIf { it != failed && nowMs() < validUntil }?.let { return@withLock it }
        cached = null
        val announced = read(WIKI)?.let(::fromPage)
            ?: read(STATUS)?.let(::fromStatus)
        val primary = announced?.takeUnless { it == failed }
        val origin = primary
            ?: read(KEEP_LINK)?.lineSequence()?.mapNotNull(::normalize)?.firstOrNull { it != failed }
            ?: DEFAULT.takeIf { it != failed && announced == null }
            ?: return@withLock null
        cached = origin
        validUntil = nowMs() + if (primary == null) 5 * 60_000L else 30 * 60_000L
        origin
    }

    companion object {
        const val DEFAULT = "https://purstream.now"
        const val WIKI = "https://purstream.wiki/"
        const val STATUS = "${WIKI}api/server-status"
        const val KEEP_LINK =
            "https://raw.githubusercontent.com/yorik100/Cloudstream/refs/heads/main/KeepLinkPurstream.txt"

        // Never follow unrelated anchors, a return to the registry or a non-HTTPS URL.
        private val hostPattern = Regex("""purstream\.[a-z]{2,63}""")

        internal fun normalize(value: String): String? {
            val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return null
            val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return null
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null ||
                uri.port !in setOf(-1, 443) || host == "purstream.wiki" || !hostPattern.matches(host)
            ) return null
            return "https://$host"
        }

        internal fun fromPage(html: String): String? {
            val doc = Jsoup.parse(html, WIKI)
            for (node in doc.select("#hs-url-text #hs-url-host-main, #hs-url-host-main")) {
                val host = node.text().trim()
                if (hostPattern.matches(host.lowercase(Locale.ROOT))) {
                    normalize("https://$host")?.let { return it }
                }
            }
            for (anchor in doc.select("a#hs-url-main[href], a#cta-main[href]")) {
                normalize(anchor.attr("href"))?.let { return it }
            }
            return null
        }

        // The unrendered wiki often contains a dash. Its own script uses servers[id=main].url.
        internal fun fromStatus(json: String): String? {
            val servers = runCatching { JSONObject(json).optJSONArray("servers") }.getOrNull() ?: return null
            for (i in 0 until servers.length()) {
                val server = servers.optJSONObject(i) ?: continue
                if (server.optString("id") == "main") {
                    normalize(server.optString("url"))?.let { return it }
                }
            }
            return null
        }
    }
}
