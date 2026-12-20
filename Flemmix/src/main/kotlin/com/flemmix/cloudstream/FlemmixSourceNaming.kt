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
