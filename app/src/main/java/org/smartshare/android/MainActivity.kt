package org.smartshare.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Handle smartshare://pair?... deep links from scanning Linux QR code.
        val pairingUri = intent?.data?.takeIf { it.scheme == "smartshare" }?.toString()

        setContent {
            MaterialTheme(colorScheme = dynamicLightColorScheme(this)) {
                SmartShareApp(
                    initialPairingUri = pairingUri,
                    onStartDaemon = { SmartShareService.start(this) },
                    onStopDaemon = { SmartShareService.stop(this) },
                    onSendClipboard = {
                        ClipboardBridge.readCurrentText(this)?.let { text ->
                            SmartShareCoreBridge.sendClipboardText(text)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SmartShareApp(
    initialPairingUri: String?,
    onStartDaemon: () -> Unit,
    onStopDaemon: () -> Unit,
    onSendClipboard: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    var daemonRunning by remember { mutableStateOf(false) }
    var pairingInput by remember { mutableStateOf(initialPairingUri ?: "") }
    var statusText by remember { mutableStateOf("Ready — pair with your Linux PC over LAN.") }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            @OptIn(ExperimentalMaterial3Api::class)
            TopAppBar(title = { Text("SmartShare") })
        },
        bottomBar = {
            NavigationBar {
                listOf("Devices", "Send", "Apps", "Settings").forEachIndexed { i, label ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Text(label.take(1)) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (tab) {
                0 -> {
                    Text("Local P2P Service", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (daemonRunning) {
                                onStopDaemon()
                                daemonRunning = false
                            } else {
                                onStartDaemon()
                                daemonRunning = true
                            }
                        }) {
                            Text(if (daemonRunning) "Stop Daemon" else "Start Daemon")
                        }
                    }
                    OutlinedTextField(
                        value = pairingInput,
                        onValueChange = { pairingInput = it },
                        label = { Text("Pairing URI (smartshare://pair?...)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Button(
                        enabled = pairingInput.startsWith("smartshare://pair"),
                        onClick = {
                            val target = pairingInput
                            statusText = "Pairing..."
                            scope.launch {
                                statusText = withContext(Dispatchers.IO) {
                                    SmartShareCoreBridge.pairWithUri(target)
                                }
                            }
                        },
                    ) {
                        Text("Pair with Linux PC")
                    }
                    Text(statusText, style = MaterialTheme.typography.bodySmall)
                }

                1 -> {
                    Text("Universal Clipboard", style = MaterialTheme.typography.titleMedium)
                    Button(onClick = onSendClipboard) {
                        Text("Push Current Clipboard to PC")
                    }
                    Text(
                        "Share any file, photo, or link from Android's system Share Sheet " +
                            "by picking SmartShare.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                2 -> {
                    Text("App Streaming (Phase 2)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Chromebook-style per-app VirtualDisplay streaming powered by " +
                            "scrcpy-server launched automatically via Shizuku (or wireless ADB) " +
                            "into native Linux Wayland/GTK4 windows with PipeWire audio.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Shizuku ready: ${ClipboardBridge.isShizukuAvailable()}",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                3 -> {
                    Text("Settings", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "• Core bindings: ../smartshare-core via UniFFI (run scripts/build-rust.sh)\n" +
                            "• Auto-accept from paired devices: enabled\n" +
                            "• Transport: local-first QUIC + mDNS (pluggable for BLE/Wi-Fi Direct/relay)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
