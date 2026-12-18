package com.flemmix.cloudstream

/**
 * Describes the page-local player proof.  The values are decoded afresh from
 * the *same* HTML document as data-v; they are not constants shared between
 * movies, episodes or site visits.
 */
internal data class FlemmixPlayerProof(
    val key: String,
    val suffix: String?,
    val hashSeed: Int = 0,
    val hashMultiplier: Int = 0,
    val hashStride: Int = 0,
    val hashIncrement: Int = 0,
) {
    val signed: Boolean get() = suffix != null

    /** JavaScript's 32-bit bitwise operations and UTF-16 charCodeAt semantics. */
    fun signature(token: String): String? {
        val extra = suffix ?: return null
        var h = hashSeed and 0x7fffffff
        val source = "$token|$key|$extra"
        source.forEachIndexed { index, char ->
            val p1 = (h * hashMultiplier) and 0x7fffffff
            val p2 = (char.code + (index % 13) * hashStride) and 0x7fffffff
            h = ((p1 xor p2) + hashIncrement) and 0x7fffffff
        }
        return h.toString(16).padStart(8, '0').takeLast(8)
    }
}

/**
 * The page sets window._fx_k using a small obfuscated XOR loop and installs
 * an XHR send() wrapper adding s and t.  Match the operations rather than the
 * randomized JS identifiers; never eval untrusted page JavaScript.
 */
internal object FlemmixPlayerKeyParser {
    private const val IDENT = "[A-Za-z_\\$][A-Za-z_0-9\\$]*"
    private val inlineScript = Regex(
        """<script\b(?![^>]*\bsrc\s*=)[^>]*>(.*?)</script\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val plainKey = Regex(
        """(?:\bwindow\s*(?:\.\s*_fx_k|\[\s*['\"]_fx_k['\"]\s*])|\b(?:const|let|var)\s+_fx_k)\s*=\s*(['\"])([^'\"\r\n]{1,2048})\1""",
    )
    private val concat = Regex("""($IDENT)\s*=\s*($IDENT)\.concat\(\s*($IDENT)\s*\)""")
    private val xorDecoder = Regex(
        """String\.fromCharCode\(\s*($IDENT)\s*\[\s*$IDENT\s*]\s*\^\s*\(\(\(\s*($IDENT)\s*\+\s*\(\s*$IDENT\s*\*\s*($IDENT)\s*\)\s*\)\s*&\s*127\s*\)\s*\)\s*\)""",
    )
    private val keyAssigned = Regex("""window\s*\.\s*_fx_k\s*=\s*($IDENT)\s*;""")
    private val splitVar = Regex("""($IDENT)\s*=\s*($IDENT)\.split\(['\"]\|['\"]\)""")
    private val initial = Regex("""\bh\s*=\s*\(\s*($IDENT)\s*\+\s*($IDENT)\s*\)\s*&\s*0x7fffffff""")
    private val multiplier = Regex("""\bp1\s*=\s*\(\s*h\s*\*\s*($IDENT)\s*\)\s*&""")
    private val stride = Regex(
        """\bp2\s*=\s*\(\s*s\.charCodeAt\(c\)\s*\+\s*\(\s*\(\s*c\s*%\s*13\s*\)\s*\*\s*($IDENT)\s*\)\s*\)\s*&""",
    )
    private val increment = Regex("""\bh\s*=\s*\(\s*\(\s*p1\s*\^\s*p2\s*\)\s*\+\s*($IDENT)\s*\)\s*&""")
    private val suffixUse = Regex("""\bv\s*\+\s*['\"]\|['\"]\s*\+\s*k\s*\+\s*['\"]\|['\"]\s*\+\s*($IDENT)""")
    private val arithmetic = Regex("""(-?\d+)\s*([+\-^])\s*(-?\d+)""")

    fun extract(html: String): String? = extractProof(html)?.key

    fun extractProof(html: String): FlemmixPlayerProof? {
        for (match in inlineScript.findAll(html)) {
            val script = match.groupValues[1]
            if (!script.contains("_fx_k")) continue
            val signed = script.contains("XMLHttpRequest.prototype.send") &&
                script.contains("String.fromCharCode")
            if (signed) {
                // A failed decode must NOT degrade to an unsigned request.
                return parseSigned(script)
            }
            val legacy = plainKey.find(script)?.groupValues?.getOrNull(2)
            if (!legacy.isNullOrBlank() && !legacy.contains('\\')) {
                return FlemmixPlayerProof(legacy, null)
            }
        }
        return null
    }

    private fun parseSigned(js: String): FlemmixPlayerProof? {
        val joined = concat.find(js)?.groupValues ?: return null
        val decoder = xorDecoder.find(js)?.groupValues ?: return null
        if (decoder[1] != joined[1]) return null
        val left = intArray(js, joined[2]) ?: return null
        val right = intArray(js, joined[3]) ?: return null
        val chars = left + right
        if (chars.isEmpty() || chars.size > 512 || chars.any { it !in 0..65535 }) return null
        val keyStart = number(js, decoder[2]) ?: return null
        val keyStep = number(js, decoder[3]) ?: return null
        val decoded = buildString(chars.size) {
            for (i in chars.indices) {
                append((chars[i] xor ((keyStart + i * keyStep) and 127)).toChar())
            }
        }.split('|')
        if (decoded.isEmpty() || decoded[0].isBlank() || decoded[0].length > 512) return null
        val keyName = keyAssigned.find(js)?.groupValues?.get(1) ?: return null
        val split = splitVar.find(js)?.groupValues ?: return null
        // The script must assign the first split component to window._fx_k.
        if (!Regex("""\b${Regex.escape(keyName)}\s*=\s*${Regex.escape(split[1])}\[0]""").containsMatchIn(js)) return null
        val suffixName = suffixUse.find(js)?.groupValues?.get(1) ?: return null
        if (!Regex("""\b${Regex.escape(suffixName)}\s*=\s*${Regex.escape(split[1])}\[1]""").containsMatchIn(js)) return null
        val hashNames = initial.find(js)?.groupValues ?: return null
        val base = number(js, hashNames[1]) ?: return null
        val envName = hashNames[2]
        // In a normal browser the DOM/XHR presence test evaluates to 0.
        // Refuse to assume that when the page changes its expression.
        val environment = Regex(
            """\b${Regex.escape(envName)}\s*=\s*\([^;]*\?\s*(\d+)\s*:\s*\d+\s*\)""",
        ).find(js)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (environment != 0) return null
        val mul = multiplier.find(js)?.groupValues?.get(1)?.let { number(js, it) } ?: return null
        val step = stride.find(js)?.groupValues?.get(1)?.let { number(js, it) } ?: return null
        val inc = increment.find(js)?.groupValues?.get(1)?.let { number(js, it) } ?: return null
        return FlemmixPlayerProof(
            key = decoded[0],
            suffix = decoded.getOrElse(1) { "" },
            hashSeed = (base + environment) and 0x7fffffff,
            hashMultiplier = mul,
            hashStride = step,
            hashIncrement = inc,
        )
    }

    private fun intArray(js: String, name: String): IntArray? {
        val content = Regex("""\b${Regex.escape(name)}\s*=\s*\[([\d,\s]+)]""")
            .find(js)?.groupValues?.get(1) ?: return null
        val values = content.split(',').map { it.trim().toIntOrNull() ?: return null }
        return values.toIntArray()
    }

    private fun number(js: String, name: String): Int? {
        val content = Regex(
            """\b${Regex.escape(name)}\s*=\s*(\([^(),;]*\)|-?\d+)\s*(?=,|;)""",
        ).find(js)?.groupValues?.get(1)?.trim() ?: return null
        val expression = content.removeSurrounding("(", ")").trim()
        expression.toIntOrNull()?.let { return it }
        val match = arithmetic.matchEntire(expression) ?: return null
        val lhs = match.groupValues[1].toIntOrNull() ?: return null
        val rhs = match.groupValues[3].toIntOrNull() ?: return null
        return when (match.groupValues[2]) {
            "+" -> lhs + rhs
            "-" -> lhs - rhs
            "^" -> lhs xor rhs
            else -> null
        }
    }
}
