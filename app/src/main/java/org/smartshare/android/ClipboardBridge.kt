package org.smartshare.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Handles local clipboard read/write (text + image) with SHA-256 loop prevention.
 */
object ClipboardBridge {
    @Volatile
    private var lastRemoteSha256: String? = null
    @Volatile
    private var lastLocalUri: String? = null
    @Volatile
    private var lastLocalUriTimeMs: Long = 0L
    private var listenerRegistered = false

    fun sha256Bytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun sha256(text: String): String = sha256Bytes(text.toByteArray(Charsets.UTF_8))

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

    fun writeIncomingImage(context: Context, mime: String, bytes: ByteArray) {
        lastRemoteSha256 = sha256Bytes(bytes)
        val clipDir = File(context.cacheDir, "clipboard").apply { mkdirs() }
        val ext = if (mime.contains("jpeg")) "jpg" else "png"
        val outFile = File(clipDir, "remote-clip.$ext")
        outFile.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        val mgr = context.getSystemService(ClipboardManager::class.java) ?: return
        mgr.setPrimaryClip(ClipData.newUri(context.contentResolver, "SmartShare Image", uri))
    }

    fun registerListener(
        context: Context,
        onTextChanged: (String) -> Unit,
        onImageChanged: (String, ByteArray) -> Unit,
        onFileUriCopied: (Uri) -> Unit = {},
    ) {
        if (listenerRegistered) return
        val mgr = context.getSystemService(ClipboardManager::class.java) ?: return
        mgr.addPrimaryClipChangedListener {
            val clip = mgr.primaryClip ?: return@addPrimaryClipChangedListener
            if (clip.itemCount == 0) return@addPrimaryClipChangedListener
            val item = clip.getItemAt(0)

            // Prefer image/file URI if user copied a picture or file (e.g. Chrome/Gallery/My Files).
            val uri: Uri? = item.uri
            if (uri != null) {
                val mime = context.contentResolver.getType(uri).orEmpty()
                if (mime.startsWith("image/")) {
                    val pngBytes = readImageAsPng(context, uri)
                    if (pngBytes != null) {
                        val hash = sha256Bytes(pngBytes)
                        if (hash == lastRemoteSha256) return@addPrimaryClipChangedListener
                        lastRemoteSha256 = hash
                        onImageChanged("image/png", pngBytes)
                        return@addPrimaryClipChangedListener
                    }
                } else {
                    val now = System.currentTimeMillis()
                    val uriKey = uri.toString()
                    if (uriKey != lastLocalUri || (now - lastLocalUriTimeMs) > 2500L) {
                        lastLocalUri = uriKey
                        lastLocalUriTimeMs = now
                        onFileUriCopied(uri)
                        return@addPrimaryClipChangedListener
                    }
                }
            }

            val text = item.coerceToText(context)?.toString() ?: return@addPrimaryClipChangedListener
            if (text.isEmpty()) return@addPrimaryClipChangedListener
            val hash = sha256(text)
            if (hash == lastRemoteSha256) return@addPrimaryClipChangedListener
            lastRemoteSha256 = hash
            onTextChanged(text)
        }
        listenerRegistered = true
    }

    private fun readImageAsPng(context: Context, uri: Uri): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val raw = input.readBytes()
            if (raw.isEmpty() || raw.size > 20 * 1024 * 1024) return null
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 95, baos)
            bmp.recycle()
            baos.toByteArray()
        }
    } catch (_: Throwable) {
        null
    }

    fun isShizukuAvailable(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }
}
