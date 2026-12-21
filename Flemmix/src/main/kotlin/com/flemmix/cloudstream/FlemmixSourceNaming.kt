package com.flemmix.cloudstream

/**
 * CloudStream's preferred-source setting uses ExtractorLink.source, not the
 * human-readable ExtractorLink.name. Keep both audio variants separate only
 * when the selected movie/episode actually exposes VF and VOSTFR choices.
 *
 * This helper is independent from Android and the network layer so that its
 * ordering and labels can be tested without loading the web site.
 */
internal object FlemmixSourceNaming {
    enum class Language(val title: String) {
        VF("VF"), VOSTFR("VOSTFR"),
    }

    data class SourceLabel(val source: String, val name: String)

    private val languagePrefix = Regex(
        """^\s*(VOSTFR|VF|VS)(?=\s|[-·|:/]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val leadingSeparator = Regex("""^[\s·|:/-]+""")

    fun languageFromLabel(label: String): Language? = when (
        languagePrefix.find(label)?.groupValues?.getOrNull(1)?.uppercase()
    ) {
        "VF" -> Language.VF
        "VS", "VOSTFR" -> Language.VOSTFR
        else -> null
    }

    fun languageFromGroup(group: String?): Language? = when (group?.lowercase()) {
        "vf" -> Language.VF
        "vs", "vostfr" -> Language.VOSTFR
        else -> null
    }

    fun language(player: FlemmixPlayer, languagesByToken: Map<String, String> = emptyMap()): Language? =
        languageFromLabel(player.label)
            ?: languageFromGroup(player.opaqueToken?.let(languagesByToken::get))

    fun hasBoth(players: List<FlemmixPlayer>, languagesByToken: Map<String, String> = emptyMap()): Boolean {
        val languages = players.mapNotNull { language(it, languagesByToken) }.toSet()
        return Language.VF in languages && Language.VOSTFR in languages
    }

    /** VF first, VOSTFR second, unlabelled readers last. Stable within each group. */
    fun order(players: List<FlemmixPlayer>, languagesByToken: Map<String, String> = emptyMap()): List<FlemmixPlayer> {
        if (!hasBoth(players, languagesByToken)) return players
        return players.withIndex().sortedWith(
            compareBy<IndexedValue<FlemmixPlayer>> {
                when (language(it.value, languagesByToken)) {
                    Language.VF -> 0
                    Language.VOSTFR -> 1
                    null -> 2
                }
            }.thenBy { it.index },
        ).map { it.value }
    }

    // The raw fiche often shows only "Lecteur HD" until its JavaScript
    // decodes data-n. By the time the native extractor returns a stream, the
    // embed URL is known: use its host family to restore the *actual* reader
    // name instead of publishing several identical "Flemmix · Lecteur" rows.
    // Never override a meaningful name advertised by the site.
    private val genericReader = Regex(
        """^(?:Lecteur|Player)(?:\s*(?:#?\d+|HD|FHD|4K))*$""",
        RegexOption.IGNORE_CASE,
    )

    private val hostNames = mapOf(
        "vidara" to "Vidara",
        "voe" to "Voe",
        "mixdrop" to "MixDrop",
        "lulu" to "LuLuTV",
        "vidmoly" to "Vidmoly",
        "dood" to "DdStream",
        "uqload" to "Uqload",
        "fire" to "Fire",
        "wish" to "StreamWish",
        "save" to "Save",
    )

    fun withResolvedHost(
        label: SourceLabel,
        embedUrl: String,
        nativeSource: String? = null,
    ): SourceLabel {
        // Extract only the reader suffix: preserve "Flemmix", "VF" and
        // "VOSTFR" as CloudStream's preferred-source identifiers.
        val currentReader = label.name.substringAfterLast(" · ").trim()
        if (!genericReader.matches(currentReader)) return label

        val hostReader = FlemmixHostFamilies.identify("", embedUrl)?.let(hostNames::get)
        // If a future host is not mapped yet, trust its *native extractor's*
        // real name, but never a generic or Flemmix provider label.
        val nativeReader = nativeSource?.trim()?.takeIf { candidate ->
            candidate.length in 2..40 &&
                !genericReader.matches(candidate) &&
                !candidate.startsWith("Flemmix", ignoreCase = true) &&
                !candidate.contains('·') &&
                !candidate.contains('/') &&
                candidate.none { it.isISOControl() }
        }
        val reader = hostReader ?: nativeReader ?: return label
        return label.copy(name = label.name.dropLast(currentReader.length) + reader)
    }

    fun describe(
        player: FlemmixPlayer,
        hasBothLanguages: Boolean,
        languagesByToken: Map<String, String> = emptyMap(),
    ): SourceLabel {
        val lang = language(player, languagesByToken)
        // Remove the language from the player name so it is not shown twice.
        val reader = (languagePrefix.replaceFirst(player.label, "")
            .replace(leadingSeparator, "")
            .trim()).ifBlank { "Lecteur" }
        return if (hasBothLanguages && lang != null) {
            SourceLabel(lang.title, "${lang.title} · Flemmix/Wiflix · $reader")
        } else {
            SourceLabel("Flemmix", "Flemmix · $reader")
        }
    }
}
