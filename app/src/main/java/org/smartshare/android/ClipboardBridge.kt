package org.smartshare.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Handles local clipboard read/write (text, image, and copied file URIs) with SHA-256 loop
 * prevention and a Shizuku-backed background clipboard poller so copying works even when
 * SmartShare is minimized on Android 10–17.
 */
object ClipboardBridge {
    private const val TAG = "ClipboardBridge"

    @Volatile
    private var lastRemoteSha256: String? = null

    @Volatile
    private var lastLocalUri: String? = null

    @Volatile
    private var lastLocalUriTimeMs: Long = 0L

    @Volatile
    private var lastObservedClipSig: String? = null

    private var listenerRegistered = false
    private val bgExecutor = Executors.newSingleThreadScheduledExecutor()
    private var bgFuture: ScheduledFuture<*>? = null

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
        val appContext = context.applicationContext
        if (!listenerRegistered) {
            val mgr = appContext.getSystemService(ClipboardManager::class.java)
            mgr?.addPrimaryClipChangedListener {
                val clip = mgr.primaryClip ?: return@addPrimaryClipChangedListener
                if (clip.itemCount == 0) return@addPrimaryClipChangedListener
                val item = clip.getItemAt(0)
                val ts = clip.description.timestamp
                val mimeHint = if (clip.description.mimeTypeCount > 0) clip.description.getMimeType(0) else ""
                val sig = "$ts|${item.uri}|${item.text}"
                if (sig == lastObservedClipSig) return@addPrimaryClipChangedListener
                lastObservedClipSig = sig
                processClipEntry(
                    appContext,
                    item.uri,
                    item.coerceToText(appContext)?.toString(),
                    mimeHint,
                    onTextChanged,
                    onImageChanged,
                    onFileUriCopied,
                )
            }
            listenerRegistered = true
        }

        if (bgFuture == null) {
            bgFuture = bgExecutor.scheduleWithFixedDelay({
                try {
                    if (!isShizukuAvailable()) return@scheduleWithFixedDelay
                    val bundle = ShizukuStreamer.readPrimaryClipViaShell(appContext) ?: return@scheduleWithFixedDelay
                    val ts = bundle.getLong("timestamp", 0L)
                    val uriStr = bundle.getString("uri")
                    val text = bundle.getString("text")
                    val mimeHint = bundle.getString("mime").orEmpty()
                    val sig = "$ts|$uriStr|$text"
                    if (sig == lastObservedClipSig) return@scheduleWithFixedDelay
                    lastObservedClipSig = sig

                    val uri = uriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    processClipEntry(
                        appContext,
                        uri,
                        text,
                        mimeHint,
                        onTextChanged,
                        onImageChanged,
                        onFileUriCopied,
                    )
                } catch (e: Throwable) {
                    Log.d(TAG, "Background clipboard poll skipped: ${e.message}")
                }
            }, 1200L, 900L, TimeUnit.MILLISECONDS)
        }
    }

    fun stopWatcher() {
        bgFuture?.cancel(false)
        bgFuture = null
    }

    private fun processClipEntry(
        context: Context,
        uri: Uri?,
        text: String?,
        mimeHint: String,
        onTextChanged: (String) -> Unit,
        onImageChanged: (String, ByteArray) -> Unit,
        onFileUriCopied: (Uri) -> Unit,
    ) {
        if (uri != null) {
            val mime = context.contentResolver.getType(uri).orEmpty().ifBlank { mimeHint }
            if (mime.startsWith("image/")) {
                val pngBytes = readImageAsPng(context, uri)
                if (pngBytes != null) {
                    val hash = sha256Bytes(pngBytes)
                    if (hash == lastRemoteSha256) return
                    lastRemoteSha256 = hash
                    onImageChanged("image/png", pngBytes)
                    return
                }
            } else if (!uri.toString().startsWith("content://${context.packageName}.fileprovider")) {
                val now = System.currentTimeMillis()
                val uriKey = uri.toString()
                if (uriKey != lastLocalUri || (now - lastLocalUriTimeMs) > 2500L) {
                    lastLocalUri = uriKey
                    lastLocalUriTimeMs = now
                    onFileUriCopied(uri)
                    return
                }
            }
        }

        if (!text.isNullOrEmpty()) {
            val hash = sha256(text)
            if (hash == lastRemoteSha256) return
            lastRemoteSha256 = hash
            onTextChanged(text)
        }
    }

    private fun readImageAsPng(context: Context, uri: Uri): ByteArray? {
        val raw = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        } ?: if (isShizukuAvailable()) ShizukuStreamer.readUriBytesViaShell(context, uri.toString()) else null

        if (raw == null || raw.isEmpty() || raw.size > 20 * 1024 * 1024) return null
        return try {
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 95, baos)
            bmp.recycle()
            baos.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    fun isShizukuAvailable(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }
}
