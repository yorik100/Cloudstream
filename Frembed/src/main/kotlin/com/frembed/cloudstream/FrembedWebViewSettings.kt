package com.frembed.cloudstream

import android.content.Context

/** Persisted user preference; affects the next VIP WebView session. */
internal object FrembedWebViewSettings {
    private const val PREFS = "frembed_webview_settings"
    private const val KEY_VISIBLE = "show_vip_webview"

    @Volatile private var visible = false

    fun init(context: Context) {
        visible = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VISIBLE, false)
    }

    fun isVisible(): Boolean = visible

    fun setVisible(context: Context, show: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_VISIBLE, show).apply()
        visible = show
    }
}
