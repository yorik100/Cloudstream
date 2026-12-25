package com.flemmix.cloudstream

import java.net.URI
import java.util.Locale

internal object FlemmixHostFamilies {
    private val aliases = mapOf(
        "vidara.to" to "vidara",
        "voe.sx" to "voe",
        "miixdrop.st" to "mixdrop",
        "lplaygo.com" to "lulu",
        "vidmoly.live" to "vidmoly",
        "playmogo.com" to "dood",
        "uqload.vc" to "uqload",
        "frstream.life" to "fire",
        "morencius.com" to "wish",
        "hanerix.com" to "wish",
        "savefiles.com" to "save",
    )

    // VOE serves the same /e/<video-id> player behind rotating throwaway
    // domains. The path makes an embed a *candidate*, not a verified VOE
    // stream: only the native Voe extractor can produce a playable link.
    // Never maintain a hostname list for VOE mirrors.
    private val voePlayerPath = Regex("""^/e/[A-Za-z0-9_-]{6,128}/?$""")

    fun isVoeEmbedCandidate(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.host?.isNotBlank() == true &&
            uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            voePlayerPath.matches(uri.rawPath.orEmpty())
    }

    /** Permit a known host or a narrowly shaped VOE embed (after the fiche click). */
    fun isSupportedEmbed(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.userInfo != null ||
            (uri.port != -1 && uri.port != 443)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return aliases.keys.any { host == it || host.endsWith("." + it) } ||
            voePlayerPath.matches(uri.rawPath.orEmpty())
    }

    fun identify(label: String, url: String): String? {
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        aliases.entries.firstOrNull { host == it.key || host.endsWith("." + it.key) }
            ?.let { return it.value }
        val name = label.lowercase(Locale.ROOT)
        return when {
            "vidara" in name -> "vidara"
            "voe" in name || host.startsWith("voe.") -> "voe"
            "mixdrop" in name || "mixdrop" in host || host.startsWith("mxdrop.") -> "mixdrop"
            "lulu" in name || "lulu" in host -> "lulu"
            "vmoly" in name || "vidmoly" in name || "vidmoly" in host -> "vidmoly"
            "ddstream" in name || "dood" in name || host.startsWith("dood.") -> "dood"
            "uqload" in name || "uqload" in host -> "uqload"
            name.endsWith("fire") || host.startsWith("firestream.") -> "fire"
            "swish" in name || "streamwish" in name || "filelions" in name ||
                "wish" in host -> "wish"
            isVoeEmbedCandidate(url) -> "voe"
            else -> null
        }
    }

    private val videoCode = Regex("""[a-zA-Z0-9_-]{1,256}""")
    private val wrapped = Regex("""embed-([a-zA-Z0-9_-]{1,256})\.html""", RegexOption.IGNORE_CASE)

    // Preserve case. A query or a fragment is not part of a path identifier.
    fun fileCode(uri: URI): String? {
        val raw = uri.rawPath.orEmpty().trimEnd('/').substringAfterLast('/')
        val segment = java.net.URLDecoder.decode(raw, "UTF-8")
        return wrapped.matchEntire(segment)?.groupValues?.get(1)
            ?: segment.takeIf { videoCode.matches(it) }
    }

    // Only transform a recognized route. Never rewrite a host or the contents
    // of a query. In particular /w/Code?x=1 must not become /embed-Code?x=1.html.
    fun playerUrl(family: String?, url: String): String {
        val uri = URI(url)
        val path = uri.rawPath.orEmpty()
        val replacement = when (family) {
            "vidmoly" -> {
                val match = Regex("""^/w/([A-Za-z0-9_-]+)(?:\.html)?/?$""").matchEntire(path)
                    ?: return url
                "/embed-" + match.groupValues[1] + ".html"
            }
            "mixdrop" -> if (path.startsWith("/f/")) "/e/" + path.drop(3) else return url
            else -> return url
        }
        return "${uri.scheme}://${uri.rawAuthority}$replacement" +
            (uri.rawQuery?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: "")
    }

    // Compare the player host and path without logging its URL, query or fragment.
    fun pathTag(uri: URI): String {
        val text = uri.host.lowercase(Locale.ROOT) + uri.rawPath.orEmpty()
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).take(6)
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    }
}
