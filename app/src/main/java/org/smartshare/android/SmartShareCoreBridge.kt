package org.smartshare.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import uniffi.smartshare_core.FfiException
import uniffi.smartshare_core.SmartShareHandle
import java.io.File
import java.util.concurrent.Executors

/**
 * Kotlin wrapper around UniFFI-generated `SmartShareHandle` from `../smartshare-core`.
 * Bindings are emitted into `uniffi.smartshare_core` by `scripts/build-rust.sh` (or CI).
 */
object SmartShareCoreBridge {
    private const val TAG = "SmartShareCoreBridge"
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var handle: SmartShareHandle? = null

    fun start(context: Context) {
        if (handle != null) return
        ioExecutor.execute {
            if (handle != null) return@execute
            try {
                val cfgDir = File(context.filesDir, "smartshare-cfg").apply { mkdirs() }
                val rxBase = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: context.filesDir
                val rxDir = File(rxBase, "SmartShare").apply { mkdirs() }
                handle = SmartShareHandle.start(
                    configDir = cfgDir.absolutePath,
                    receiveDir = rxDir.absolutePath,
                    deviceName = Build.MODEL,
                    bindPort = 49200u,
                )
                Log.i(TAG, "SmartShare core started, id=${handle?.deviceId()}")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to start SmartShare core", e)
            }
        }
    }

    fun stop() {
        ioExecutor.execute {
            handle?.stop()
            handle?.close()
            handle = null
            Log.i(TAG, "SmartShare core stopped")
        }
    }

    fun pairWithUri(uri: String): String {
        val h = handle ?: return "Start the SmartShare service first."
        return try {
            val paired = h.pairWithUri(uri)
            "Paired with ${paired.name} (${paired.os}) [${paired.deviceId}]"
        } catch (e: FfiException) {
            "Pairing failed: ${e.message}"
        } catch (e: Throwable) {
            "Pairing error: ${e.message}"
        }
    }

    fun sendClipboardText(text: String) {
        val h = handle ?: run {
            Log.w(TAG, "Cannot send clipboard: core not started")
            return
        }
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendClipboardText(dev.deviceId, text)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Clipboard sync failed", e)
            }
        }
    }

    fun sendUris(context: Context, uris: List<Uri>) {
        val h = handle ?: run {
            Log.w(TAG, "Cannot send files: core not started")
            return
        }
        val appContext = context.applicationContext
        ioExecutor.execute {
            try {
                val staged = stageUrisToCache(appContext, uris)
                if (staged.isEmpty()) return@execute
                val paths = staged.map { it.absolutePath }
                for (dev in h.pairedDevices()) {
                    h.sendPaths(dev.deviceId, paths)
                }
                staged.forEach { it.delete() }
            } catch (e: Throwable) {
                Log.e(TAG, "File transfer failed", e)
            }
        }
    }

    private fun stageUrisToCache(context: Context, uris: List<Uri>): List<File> {
        val outDir = File(context.cacheDir, "outgoing").apply { mkdirs() }
        val result = mutableListOf<File>()
        for ((idx, uri) in uris.withIndex()) {
            val name = resolveDisplayName(context, uri) ?: "shared-$idx.bin"
            val safeName = name.replace('/', '_').replace("..", "_")
            val dest = File(outDir, safeName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
                result.add(dest)
            }
        }
        return result
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (col >= 0) return cursor.getString(col)
            }
        }
        return uri.lastPathSegment
    }
}
