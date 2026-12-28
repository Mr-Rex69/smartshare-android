package org.smartshare.android

import android.content.Context
import android.net.Uri
import android.util.Log

/**
 * Bridge boundary where generated UniFFI Kotlin bindings from `../smartshare-core`
 * attach once `scripts/build-rust.sh` generates `libsmartshare_core.so`.
 */
object SmartShareCoreBridge {
    private const val TAG = "SmartShareCoreBridge"
    private var running = false

    fun start(configDir: String) {
        running = true
        Log.i(TAG, "Starting SmartShare core with configDir=$configDir (attach UniFFI binding)")
    }

    fun stop() {
        running = false
        Log.i(TAG, "Stopping SmartShare core")
    }

    fun pairWithUri(uri: String): String {
        Log.i(TAG, "Pairing requested via URI=$uri")
        return "Pairing wired to UniFFI stub — run scripts/build-rust.sh to link smartshare-core"
    }

    fun sendClipboardText(text: String) {
        Log.i(TAG, "Clipboard push queued (${text.length} chars)")
    }

    fun sendUris(context: Context, uris: List<Uri>) {
        Log.i(TAG, "File transfer queued for ${uris.size} URI(s)")
    }
}
