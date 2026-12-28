package org.smartshare.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/**
 * Receives Android system Share Sheet intents (ACTION_SEND / ACTION_SEND_MULTIPLE)
 * and hands the shared text or URIs straight to SmartShareCoreBridge.
 */
class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                when {
                    stream != null -> SmartShareCoreBridge.sendUris(this, listOf(stream))
                    text != null -> SmartShareCoreBridge.sendClipboardText(text)
                }
                Toast.makeText(this, "Sent to SmartShare", Toast.LENGTH_SHORT).show()
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    ?: emptyList()
                if (uris.isNotEmpty()) {
                    SmartShareCoreBridge.sendUris(this, uris)
                    Toast.makeText(
                        this,
                        "Sending ${uris.size} item(s) via SmartShare",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        finish()
    }
}
