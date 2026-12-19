package com.flemmix.cloudstream

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** User-controlled, persisted visibility of the temporary source-finding WebViews. */
internal object FlemmixWebViewSettings {
    private const val PREFS = "flemmix_user_settings"
    private const val KEY_VISIBLE = "show_source_webview"

    @Volatile private var showWebView = false

    fun init(context: Context) {
        showWebView = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VISIBLE, false)
    }

    fun isVisible(): Boolean = showWebView

    fun setVisible(context: Context, visible: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_VISIBLE, visible).apply()
        showWebView = visible
    }
}

/**
 * A visible, touch-enabled panel above CloudStream, only while source discovery runs.
 * The user can collapse it without stopping the discovery or changing their setting.
 * Playback after discovery still goes to CloudStream's native player.
 */
internal object FlemmixWebViewPanel {
    fun attach(activity: Activity, webView: WebView, title: String): ViewGroup? {
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return null
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            elevation = dp(12).toFloat()
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(3), dp(6), dp(3))
            setBackgroundColor(Color.rgb(36, 39, 43))
        }
        val label = TextView(activity).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        val hide = Button(activity).apply {
            text = "Masquer"
            isAllCaps = false
            setOnClickListener {
                // Move the existing WebView behind the native UI: it can finish
                // observing sources, and the user immediately regains the screen.
                (webView.parent as? ViewGroup)?.removeView(webView)
                (panel.parent as? ViewGroup)?.removeView(panel)
                webView.alpha = 0.01f
                root.addView(webView, 0, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ))
            }
        }
        header.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(hide, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        panel.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        webView.alpha = 1f
        panel.addView(webView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))
        val screenHeight = activity.resources.displayMetrics.heightPixels
        val panelHeight = (screenHeight * 0.68f).toInt().coerceAtLeast(dp(240))
            .coerceAtMost((screenHeight - dp(60)).coerceAtLeast(dp(180)))
        root.addView(panel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, panelHeight, Gravity.BOTTOM,
        ))
        return panel
    }

    fun remove(webView: WebView?, panel: ViewGroup?) {
        (webView?.parent as? ViewGroup)?.removeView(webView)
        (panel?.parent as? ViewGroup)?.removeView(panel)
    }
}
