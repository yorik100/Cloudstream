package com.flemmix.cloudstream

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.KeyEvent
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** The explicit neutral gesture has its own input route. Real input is
 * accepted only after activation and only in the optional visible panel. */
internal class FlemmixFicheView(context: Context) : WebView(context) {
    var initialGestureConfirmed = false
    var panelVisible = false
    private val interactive get() = initialGestureConfirmed && panelVisible

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        interactive && super.dispatchTouchEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        interactive && super.dispatchGenericMotionEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        interactive && super.dispatchKeyEvent(event)

    fun sendNeutralInput(event: MotionEvent): Boolean =
        !initialGestureConfirmed && super.dispatchTouchEvent(event)
}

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
    // Input filtering is already implemented by FlemmixFicheView. Installing
    // extra listener interfaces here can fail on a partial Android runtime.
    private fun makePassive(webView: FlemmixFicheView) {
        webView.panelVisible = false
        webView.clearFocus()
        webView.isFocusable = false
        webView.isFocusableInTouchMode = false
        webView.isClickable = true
        webView.isLongClickable = false
        webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /**
     * Quiet mode: keep a full-size, attached WebView below native content,
     * at EXACTLY alpha=0.00f as requested. It must remain VISIBLE, but
     * transparent WebViews may stop rendering media on some Android builds.
     *
     * The browser is not presented as a video player; actual playback stays
     * within CloudStream. Returns false if there is no usable window.
     */
    fun attachBehind(activity: Activity, webView: FlemmixFicheView): Boolean {
        webView.panelVisible = false
        webView.alpha = 0.00f
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return false
        if (webView.parent != null) return false
        webView.visibility = View.VISIBLE
        webView.setBackgroundColor(Color.WHITE)
        makePassive(webView)
        root.addView(webView, 0, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        return webView.parent != null
    }

    fun attach(activity: Activity, webView: FlemmixFicheView, title: String): ViewGroup? {
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return null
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
                // Keep the WebView attached at full size but fully transparent.
                // Its input remains isolated from CloudStream.
                attachBehind(activity, webView)
            }
        }
        header.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(hide, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        panel.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        webView.alpha = 1.00f
        webView.visibility = View.VISIBLE
        // Visible debugging mode must remain operable. Hidden mode is the
        // only mode where user input is blocked.
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.isClickable = true
        webView.isLongClickable = true
        webView.panelVisible = true
        webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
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
