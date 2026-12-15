package com.animesama.cloudstream

internal object AnimeSamaPosters {
    val byBackdrop: Map<String, String> by lazy {
        val chunks = listOf<String>(
        )
        chunks.flatMap { it.lines() }.associate { it.substringBefore('=') to it.substringAfter('=') }
    }
}
