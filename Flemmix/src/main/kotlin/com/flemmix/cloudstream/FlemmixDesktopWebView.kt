package com.flemmix.cloudstream

import android.webkit.WebView

/** CS3D forwards WebViews to a real browser hosted in the desktop app.
 * Their sandbox-side Android View can remain detached and have size 0.
 * Real Android WebViews must still be attached and measured normally.
 */
internal object FlemmixDesktopWebView {
    val isDesktop: Boolean by lazy {
        runCatching { Class.forName("android.webkit.RemoteBrowsers") }.isSuccess
    }

    fun isUsable(view: WebView): Boolean = isDesktop || view.parent != null
}
