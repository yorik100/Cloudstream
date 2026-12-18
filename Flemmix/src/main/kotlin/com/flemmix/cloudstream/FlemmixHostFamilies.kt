package com.flemmix.cloudstream

import java.net.URI

/** Pure, testable identification of the specific host selected on Flemmix. */
internal object FlemmixHostFamilies {
    fun identify(label: String, url: String): String? {
        val name = label.lowercase()
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        return when {
            "vidara" in name || host == "vidara.to" || host.endsWith(".vidara.to") -> "vidara"
            "voe" in name || host == "voe.sx" || host.endsWith(".voe.sx") ||
                host.contains("allisonargueworker") -> "voe"
            "mixdrop" in name || "mixdrop" in host || "miixdrop" in host ||
                host.startsWith("mxdrop.") -> "mixdrop"
            "lulu" in name || "lulu" in host || host.contains("lplaygo") -> "lulu"
            "vmoly" in name || "vidmoly" in name || "vidmoly" in host -> "vidmoly"
            "ddstream" in name || "dood" in name || host == "playmogo.com" ||
                host.endsWith(".playmogo.com") || host.startsWith("dood.") ||
                host.contains("doodstream") -> "dood"
            "uqload" in name || "uqload" in host -> "uqload"
            name.endsWith("fire") || host.startsWith("firestream.") ||
                host.contains("frstream") -> "fire"
            "swish" in name || "streamwish" in name || "filelions" in name ||
                "wish" in host || host.contains("morencius") || host.contains("hanerix") -> "wish"
            "save" in name || host.contains("savefiles") -> "save"
            else -> null
        }
    }
}
