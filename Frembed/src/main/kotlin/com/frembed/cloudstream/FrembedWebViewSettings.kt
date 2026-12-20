package com.frembed.cloudstream

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import java.lang.ref.WeakReference

/** Persisted debug/display preference for the Frembed VIP browser. */
internal object FrembedWebViewSettings {
    private const val PREFS = "frembed_webview_settings"
    private const val SHOW_WEBVIEW = "show_vip_webview"
    private const val ENABLE_VIP = "enable_vip_reader"
    private var contextRef: WeakReference<Context>? = null

    fun init(context: Context) {
        contextRef = WeakReference(context)
    }

    fun isVipEnabled(): Boolean = contextRef?.get()
        ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getBoolean(ENABLE_VIP, false)
        ?: false

    fun setVipEnabled(enabled: Boolean) {
        contextRef?.get()
            ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(ENABLE_VIP, enabled)
            ?.apply()
    }

    fun isVisible(): Boolean = contextRef?.get()
        ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        ?.getBoolean(SHOW_WEBVIEW, false)
        ?: false

    fun setVisible(visible: Boolean) {
        contextRef?.get()
            ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(SHOW_WEBVIEW, visible)
            ?.apply()
    }

    fun currentActivity(context: Context? = contextRef?.get()): Activity? {
        var current = context
        val visited = HashSet<Context>()
        while (current != null && visited.add(current)) {
            when (current) {
                is Activity -> return current
                is ContextWrapper -> current = current.baseContext
                else -> return null
            }
        }
        return null
    }
}
