package org.smartshare.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.security.MessageDigest

/**
 * Handles local clipboard read/write with SHA-256 loop prevention and Shizuku check.
 */
object ClipboardBridge {
    @Volatile
    private var lastRemoteSha256: String? = null
    private var listenerRegistered = false

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun readCurrentText(context: Context): String? {
        val mgr = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = mgr.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    fun writeIncomingText(context: Context, text: String) {
        lastRemoteSha256 = sha256(text)
        val mgr = context.getSystemService(ClipboardManager::class.java) ?: return
        mgr.setPrimaryClip(ClipData.newPlainText("SmartShare", text))
    }

    fun registerListener(context: Context, onChanged: (String) -> Unit) {
        if (listenerRegistered) return
        val mgr = context.getSystemService(ClipboardManager::class.java) ?: return
        mgr.addPrimaryClipChangedListener {
            val text = readCurrentText(context) ?: return@addPrimaryClipChangedListener
            val hash = sha256(text)
            if (hash == lastRemoteSha256) return@addPrimaryClipChangedListener
            lastRemoteSha256 = hash
            onChanged(text)
        }
        listenerRegistered = true
    }

    fun isShizukuAvailable(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }
}
