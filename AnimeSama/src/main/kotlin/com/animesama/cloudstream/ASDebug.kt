package com.animesama.cloudstream

internal object ASDebug {
    fun log(message: String) { android.util.Log.e("ASDEBUG", message) }
    fun host(url: String): String = runCatching { java.net.URI(url).host }.getOrNull() ?: "unknown"
}
