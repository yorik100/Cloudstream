package com.frembed.cloudstream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.net.Uri
import android.os.Message
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

internal class FrembedPlayerWindow(
    private val activity: Activity,
    private val label: String,
    private val player: FrembedPlayer,
    private val request: FrembedPlaybackRequest,
    origin: String,
) {
    private val start = Uri.parse(player.url(origin, request))
    private val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen)
    private val layout = LinearLayout(activity)
    private val toolbar = LinearLayout(activity)
    private val title = TextView(activity)
    private val close = Button(activity)
    private val content = FrameLayout(activity)
    private lateinit var reader: WebView
    private var popup: WebView? = null
    private var fullscreen: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    fun show() {
        dialog.setOwnerActivity(activity)
        layout.orientation = LinearLayout.VERTICAL
        layout.setBackgroundColor(Color.BLACK)
        toolbar.gravity = Gravity.CENTER_VERTICAL
        title.setTextColor(Color.WHITE)
        title.setPadding((12 * activity.resources.displayMetrics.density).toInt(), 0, 0, 0)
        toolbar.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(close)
        layout.addView(toolbar, -1, -2)
        layout.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        reader = createWebView()
        content.addView(reader)
        updateToolbar()
        close.setOnClickListener { if (popup != null) closePopup() else dialog.dismiss() }
        dialog.setContentView(layout)
        dialog.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_BACK) false else {
                if (event.action == KeyEvent.ACTION_UP) {
                    when {
                        fullscreen != null -> exitFullscreen()
                        popup != null -> closePopup()
                        reader.canGoBack() -> reader.goBack()
                        else -> dialog.dismiss()
                    }
                }
                true
            }
        }
        // Activity destruction also detaches the dialog window.
        layout.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                exitFullscreen()
                closePopup()
                dispose(reader)
            }
        })
        dialog.show()
        reader.loadUrl(start.toString())
    }

    private fun updateToolbar() {
        title.text = if (popup != null) "Onglet ouvert par le lecteur" else {
            if (request.type == "tv") "$label · S${request.season} E${request.episode}" else label
        }
        close.text = if (popup == null) "Fermer" else "Revenir au lecteur"
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(activity).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportMultipleWindows(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = object : WebViewClient() {
            @Deprecated("Compatibility with Android 5 and 6")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !isWebNavigation(Uri.parse(url))

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !isWebNavigation(request.url)

            override fun onPageFinished(view: WebView, url: String) {
                val page = Uri.parse(url)
                if (view === reader && player != FrembedPlayer.FREE && page.scheme == "https" &&
                    page.authority == start.authority && page.pathSegments.size == 3 &&
                    page.pathSegments.first() == start.pathSegments.first() &&
                    page.lastPathSegment == request.tmdbId.toString()) {
                    view.evaluateJavascript(titleSelectionScript(request, player), null)
                }
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, result: Message): Boolean {
                if (!isUserGesture || view !== reader || popup != null) return false
                val transport = result.obj as? WebView.WebViewTransport ?: return false
                val child = createWebView()
                popup = child
                content.addView(child)
                updateToolbar()
                transport.webView = child
                result.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (window === popup) closePopup()
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (fullscreen != null) {
                    callback.onCustomViewHidden()
                    return
                }
                fullscreen = view
                fullscreenCallback = callback
                toolbar.visibility = View.GONE
                content.addView(view, FrameLayout.LayoutParams(-1, -1))
            }

            override fun onHideCustomView() = exitFullscreen()
        }
    }

    private fun isWebNavigation(uri: Uri): Boolean =
        uri.scheme == "https" || uri.scheme == "http" || uri.toString() == "about:blank"

    private fun exitFullscreen() {
        val view = fullscreen ?: return
        fullscreen = null
        content.removeView(view)
        toolbar.visibility = View.VISIBLE
        val callback = fullscreenCallback
        fullscreenCallback = null
        callback?.onCustomViewHidden()
    }

    private fun closePopup() {
        val child = popup ?: return
        popup = null
        dispose(child)
        updateToolbar()
        reader.requestFocus()
    }

    private fun dispose(view: WebView) {
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.webChromeClient = null
        view.webViewClient = WebViewClient()
        view.destroy()
    }
}
