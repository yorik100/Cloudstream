package com.afterdark.cloudstream

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.view.View
import org.json.JSONObject

/** Passive compatibility probe. No UA override, no TLS modifications, no site access. */
internal object GeckoProbe {
    private var runtime: Any? = null
    fun show(activity: Activity, done: () -> Unit) {
        val report = JSONObject().put("format", "afterdark-gecko-probe").put("abi", android.os.Build.SUPPORTED_ABIS.joinToString()).put("sdk", android.os.Build.VERSION.SDK_INT)
        val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val status = TextView(activity).apply { text = "GeckoView : initialisation"; setTextIsSelectable(true) }
        root.addView(status)
        root.addView(Button(activity).apply { text = "Copier diagnostic"; setOnClickListener {
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Gecko probe", report.toString(2)))
        } })
        root.addView(Button(activity).apply { text = "Fermer"; setOnClickListener { dialog.dismiss() } })
        dialog.setContentView(root)
        var session: Any? = null
        dialog.setOnDismissListener {
            runCatching { session?.javaClass?.getMethod("close")?.invoke(session) }
            done()
        }
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        var stage = "class-loading"
        try {
            val loader = GeckoProbe::class.java.classLoader
            report.put("pluginClassLoader", loader?.javaClass?.name ?: "bootstrap")
            report.put("probeVersion", 169)
            val rt = Class.forName("org.mozilla.geckoview.GeckoRuntime", true, loader)
            val sc = Class.forName("org.mozilla.geckoview.GeckoSession", true, loader)
            val vc = Class.forName("org.mozilla.geckoview.GeckoView", true, loader)
            report.put("classesLoaded", true)
            stage = "runtime-create"
            val active = runtime ?: rt.getMethod("create", Context::class.java).invoke(null, activity.applicationContext)!!.also { runtime = it }
            report.put("runtimeCreated", true)
            stage = "session-open"
            val current = sc.getConstructor().newInstance()
            session = current
            sc.getMethod("open", rt).invoke(current, active)
            report.put("sessionOpened", true)
            stage = "view-attach"
            val view = vc.getConstructor(Context::class.java).newInstance(activity) as View
            vc.getMethod("setSession", sc).invoke(view, current)
            root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
            report.put("viewAttached", true)
            stage = "navigation-requested"
            sc.getMethod("loadUri", String::class.java).invoke(current, "https://tls.peet.ws/api/all")
            report.put("navigationRequested", true).put("tlsResult", "manual: select/copy JSON on rendered page; navigation not verified")
            status.text = "Si le JSON apparaît, copie le texte de la page ou fais des captures. Le bouton copie uniquement le diagnostic d’intégration."
        } catch (e: Throwable) {
            val causes = generateSequence(e) { it.cause }.take(8).map { "${it.javaClass.name}: ${it.message}" }.toList()
            report.put("failedStage", stage).put("errors", org.json.JSONArray(causes))
            status.text = "Échec GeckoView : $stage\n${causes.joinToString("\n")}"
        }
    }
}
