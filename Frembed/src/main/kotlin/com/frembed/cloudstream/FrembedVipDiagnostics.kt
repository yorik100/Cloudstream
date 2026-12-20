package com.frembed.cloudstream

import android.os.SystemClock
import android.webkit.WebView
import org.json.JSONTokener
import java.util.ArrayDeque

/** In-memory, opt-in diagnostics opened from extension settings. No remote logging. */
internal object FrembedVipDiagnostics {
    private val lines = ArrayDeque<String>()
    private val snapshots = linkedMapOf<String, String>()
    private var startMs = 0L
    private var stage = "INACTIF"
    private var lastReason = ""
    private const val MAX_LINES = 220

    @Synchronized fun begin(desktop: Boolean, titleType: String) {
        startMs = SystemClock.uptimeMillis()
        lines.clear()
        snapshots.clear()
        stage = "OUVERTURE"
        lastReason = ""
        event("DEBUT", "platform=${if (desktop) "CS3D-WebView2" else "Android-WebView"} type=$titleType")
    }

    @Synchronized fun elapsedMs(): Long = if (startMs == 0L) 0L else SystemClock.uptimeMillis() - startMs

    @Synchronized fun stage(value: String, detail: String = "") {
        stage = value
        if (value == "MEDIA_TROUVE") lastReason = ""
        event("ETAPE", "$value $detail")
    }

    @Synchronized fun event(name: String, info: String = "") {
        if (lines.size == MAX_LINES) lines.removeFirst()
        val elapsed = if (startMs == 0L) 0L else SystemClock.uptimeMillis() - startMs
        lines.addLast("+${elapsed}ms $name ${info.take(360)}")
    }

    @Synchronized fun failure(reason: String) {
        lastReason = reason
        event("BLOCAGE", reason)
    }

    @Synchronized fun snapshot(label: String, value: String?) {
        val parsed = runCatching { JSONTokener(value ?: "").nextValue() as? String }.getOrNull()
        snapshots[label] = (parsed ?: value ?: "Aucune réponse JavaScript").take(36_000)
        event("SNAPSHOT", "$label caractères=${snapshots[label]?.length}")
    }

    @Synchronized fun report(): String = buildString {
        appendLine("FREMBED VIP LOGS v85")
        appendLine("Etape: $stage")
        appendLine("Raison: ${lastReason.ifEmpty { "non determinée" }}")
        appendLine("Durée: ${if (startMs == 0L) 0 else SystemClock.uptimeMillis()-startMs} ms")
        appendLine("Logs copiés depuis les options, collectés en mémoire.")
        appendLine("CS3D WebView2: si onCreateWindow retourne false, WebView2 peut réutiliser la fenêtre source.")
        appendLine("La v85 intercepte window.open avant les clics pour gérer la seconde WebView elle-même.")
        appendLine("=== JOURNAL CHRONOLOGIQUE ===")
        lines.forEach { appendLine(it) }
        appendLine("=== DUMP DES DEUX PAGES ET DE LEURS ELEMENTS ===")
        if (snapshots.isEmpty()) appendLine("Aucune capture encore enregistrée : démarrer une résolution VIP.")
        snapshots.forEach { (key, value) -> appendLine("--- $key ---"); appendLine(value) }
    }

    /** Query only DOM metadata and visible text. Excludes values, cookies, hidden fields,
     * complete URLs/query fragments, HTML source, credentials and response bodies. */
    val domScript: String = """
      (() => {
        try {
          const normal=s=>String(s||'').replace(/\s+/g,' ').trim().slice(0,200);
          const url=s=>{try {const u=new URL(String(s||''),document.baseURI);return u.protocol+'//'+u.hostname+u.pathname.replace(/\/[^/]{12,}/g,'/[id]');}catch(_){return null;}};
          const visible=e=>{try {const r=e.getBoundingClientRect(),c=getComputedStyle(e);return r.width>0&&r.height>0&&c.display!=='none'&&c.visibility!=='hidden'}catch(_){return false}};
          const describe=e=>({tag:e.tagName.toLowerCase(),text:normal(e.innerText||e.textContent),
            id:normal(e.id).slice(0,80),className:normal(typeof e.className==='string'?e.className:'').slice(0,180),
            parentTag:e.parentElement?.tagName?.toLowerCase()||null,role:normal(e.getAttribute('role')).slice(0,50),
            aria:normal(e.getAttribute('aria-label')).slice(0,90),
            disabled:!!e.disabled,visible:visible(e),type:normal(e.getAttribute('type')).slice(0,30),
            ariaExpanded:normal(e.getAttribute('aria-expanded')).slice(0,20),
            src:e.hasAttribute('src')?url(e.getAttribute('src')):null,
            href:e.hasAttribute('href')?url(e.getAttribute('href')):null});
          const nodes=[...document.querySelectorAll('button,a,[role="button"],iframe,video,source,form,input,select,dialog')];
          const counted={};for(const e of nodes){const t=e.tagName.toLowerCase();counted[t]=(counted[t]||0)+1;}
          const wanted=nodes.filter(e=>e.tagName==='IFRAME'||e.tagName==='VIDEO'||e.tagName==='BUTTON'||e.tagName==='FORM'||e.tagName==='DIALOG'||
             ((e.getAttribute('role')||'')==='button')||/(vip|pub|lancer|fermer|unlock|pass|lecteur)/i.test(e.textContent||''));
          const frames=[...document.querySelectorAll('iframe')].slice(0,12).map(e=>{let accessible=false;
            try{accessible=!!e.contentDocument?.body}catch(_){};
            return {...describe(e),accessible};});
          return JSON.stringify({url:url(location.href),ready:document.readyState,title:normal(document.title),
            visibility:document.visibilityState,counts:counted,
            popupBridge:{mainHook:!!window.__frembedVipMainPopupHook,
              pending:(window.__frembedVipPopupRequests||[]).length,
              blocked:window.__frembedVipBlockedPopups||0,
              rejected:window.__frembedVipPopupRejected||0},
            bodyText:normal(document.body?.innerText).slice(0,200),
            vipTexts:[...document.querySelectorAll('h1,h2,h3,p,div')]
              .filter(e=>e.children.length<3&&/(voir une publicit|activer mon pass vip|voir la pub et d[eé]bloquer|fermer cet onglet|lancer la vid[eé]o|lecteur vip)/i.test(e.textContent||''))
              .slice(0,25).map(describe),
            elements:wanted.slice(0,95).map(describe),frames,
            error:null});
        } catch(e) {return JSON.stringify({error:String(e?.message||e).slice(0,150)});}
      })()
    """.trimIndent()

    fun capture(label: String, webView: WebView?) {
        if (webView == null) {
            snapshot(label, "WebView absente")
            return
        }
        try {
            webView.evaluateJavascript(domScript) { response -> snapshot(label, response) }
        } catch (error: Exception) {
            snapshot(label, "evaluateJavascript impossible: ${error.javaClass.simpleName}")
        }
    }
}
