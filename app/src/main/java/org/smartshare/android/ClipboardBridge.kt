package org.smartshare.android

import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

/**
 * Android 12+ restricts silent background clipboard reads unless the app has
 * elevated privileges (Shizuku / ADB helper) or foreground focus.
 */
object ClipboardBridge {
    fun readCurrentText(context: Context): String? {
        val mgr = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = mgr.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    fun isShizukuAvailable(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }
}
