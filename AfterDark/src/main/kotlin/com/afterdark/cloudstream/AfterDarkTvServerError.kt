package com.afterdark.cloudstream

import org.json.JSONObject

/**
 * Strict, non-secret-bearing diagnostic information from the public TV API.
 * Do not dump error bodies: they may contain identifiers and access tokens.
 */
internal object AfterDarkTvServerError {
    private val codePattern = Regex("""[A-Za-z][A-Za-z0-9_.-]{0,70}""")

    fun summarize(code: Int, body: String, upgrade: String? = null, minVersion: String? = null): String {
        val node = runCatching { JSONObject(body.take(8192)) }.getOrNull()
        val error = sequenceOf("error", "code", "reason", "error_code")
            .mapNotNull { node?.optString(it)?.takeIf(codePattern::matches) }
            .firstOrNull()
        val upgradeValue = upgrade?.trim()?.takeIf(codePattern::matches)
        val minValue = minVersion?.trim()?.takeIf { it.matches(Regex("""[0-9.]{1,25}""")) }
        return buildString {
            append("HTTP ").append(code)
            if (error != null) append(" (code=").append(error).append(')')
            if (code == 426) {
                append(" : mise à niveau exigée par le serveur")
                if (upgradeValue != null) append(", Upgrade=").append(upgradeValue)
                if (minValue != null) append(", versionMin=").append(minValue)
                append(" ; aucune attestation n'a été créée")
            } else if (code == 401) {
                append(" : autorisation manquante")
            } else if (code == 403) {
                append(" : accès refusé")
            }
        }
    }
}
