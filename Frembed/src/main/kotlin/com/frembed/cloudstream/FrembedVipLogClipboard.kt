package com.frembed.cloudstream

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/** CS3D uses a JVM desktop; the ordinary Android clipboard may not map to Windows. */
internal object FrembedVipLogClipboard {
    fun copy(context: Context, logs: String): Boolean {
        // Reflection keeps AWT completely optional for Android/TV.
        val windowsClipboard = runCatching {
            val toolkitClass = Class.forName("java.awt.Toolkit")
            val toolkit = toolkitClass.getMethod("getDefaultToolkit").invoke(null)
            val clipboard = toolkitClass.getMethod("getSystemClipboard").invoke(toolkit)
            val selection = Class.forName("java.awt.datatransfer.StringSelection")
                .getConstructor(String::class.java).newInstance(logs)
            Class.forName("java.awt.datatransfer.Clipboard").getMethod(
                "setContents",
                Class.forName("java.awt.datatransfer.Transferable"),
                Class.forName("java.awt.datatransfer.ClipboardOwner"),
            ).invoke(clipboard, selection, null)
        }.isSuccess
        if (windowsClipboard) return true
        return runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Frembed VIP logs", logs))
        }.isSuccess
    }
}
