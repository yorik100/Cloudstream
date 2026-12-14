package com.afterdark.cloudstream

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Catalogue only: tolerate JSON envelopes, not arbitrary HTML or unrelated objects. */
internal object AfterDarkCatalogue {
    private val identity = Regex("""^(movie|tv)-\d+$""")
    private val containerKeys = listOf("items", "results", "rows", "hero", "data", "result")

    fun parse(body: String, home: Boolean): List<JSONObject> {
        val root = try {
            JSONTokener(body.trim().removePrefix("\uFEFF")).nextValue()
        } catch (_: Exception) {
            throw IllegalArgumentException("réponse catalogue non JSON")
        }
        if (root is JSONObject && (root.opt("success") == false || root.opt("ok") == false ||
                (!root.isNull("error") && root.opt("error") != false && root.optString("error").isNotBlank()))) {
            throw IllegalArgumentException("le serveur signale une erreur catalogue")
        }
        val items = mutableListOf<JSONObject>()
        var recognized = false
        var unknownEntries = 0
        fun visit(node: Any?, depth: Int, listExpected: Boolean) {
            if (depth > 6) return
            when (node) {
                is JSONArray -> {
                    recognized = true
                    for (i in 0 until node.length()) {
                        val child = node.opt(i)
                        if (child is JSONObject || child is JSONArray) visit(child, depth + 1, true)
                        else if (child != null && child != JSONObject.NULL) unknownEntries++
                    }
                }
                is JSONObject -> {
                    if (identity.matches(node.optString("id"))) {
                        items.add(node)
                        return
                    }
                    val containers = containerKeys.mapNotNull { node.opt(it) }
                        .filter { it is JSONArray || it is JSONObject }
                    if (containers.isEmpty() && listExpected) unknownEntries++
                    containers.forEach { visit(it, depth + 1, false) }
                }
            }
        }
        // For search, do not mix editorial hero/rows into the query results.
        if (!home && root is JSONObject) {
            val primary = listOf("items", "results", "data", "result").mapNotNull { root.opt(it) }
                .filter { it is JSONArray || it is JSONObject }
            primary.forEach { visit(it, 1, false) }
        } else visit(root, 0, false)
        if (!recognized && items.isEmpty()) {
            val keys = if (root is JSONObject) root.keys().asSequence().take(12)
                .map { it.take(35).filter { c -> c.isLetterOrDigit() || c == '_' || c == '-' } }.joinToString(",") else "non-objet"
            throw IllegalArgumentException("structure catalogue inconnue (clés: $keys)")
        }
        if (items.isEmpty() && unknownEntries > 0) {
            throw IllegalArgumentException("aucun titre reconnu parmi $unknownEntries entrées")
        }
        return items
    }
}
