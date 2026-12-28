package org.smartshare.android

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.smartshare_core.FfiMediaAction
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tab by remember { mutableIntStateOf(0) }
    var daemonRunning by remember { mutableStateOf(SmartShareCoreBridge.isRunning()) }
    var pairingInput by remember { mutableStateOf(initialPairingUri ?: "") }
    var handoffInput by remember { mutableStateOf("https://") }
    var statusText by remember { mutableStateOf("Ready — start daemon and pair with your Linux PC.") }
    var pairedList by remember { mutableStateOf(SmartShareCoreBridge.pairedDevices()) }
    var discoveredList by remember { mutableStateOf(SmartShareCoreBridge.discoveredPeers()) }
    var appList by remember { mutableStateOf(AppCatalog.listLaunchableApps(context)) }

    DisposableEffect(Unit) {
        SmartShareCoreBridge.onStatusEvent = { msg ->
            statusText = msg
            pairedList = SmartShareCoreBridge.pairedDevices()
            discoveredList = SmartShareCoreBridge.discoveredPeers()
        }
        onDispose { SmartShareCoreBridge.onStatusEvent = null }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        onStartDaemon()
        daemonRunning = true
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            SmartShareCoreBridge.sendUris(context, uris)
            statusText = "Streaming ${uris.size} selected file(s) to paired PC..."
        }
    }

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
            Text(statusText, style = MaterialTheme.typography.bodySmall)

            when (tab) {
                0 -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (daemonRunning) {
                                onStopDaemon()
                                daemonRunning = false
                            } else {
                                val perms = buildList {
                                    add(Manifest.permission.BLUETOOTH_SCAN)
                                    add(Manifest.permission.BLUETOOTH_CONNECT)
                                    if (Build.VERSION.SDK_INT >= 33) {
                                        add(Manifest.permission.POST_NOTIFICATIONS)
                                        add(Manifest.permission.NEARBY_WIFI_DEVICES)
                                    }
                                }.toTypedArray()
                                permissionLauncher.launch(perms)
                            }
                        }) {
                            Text(if (daemonRunning) "Stop Daemon" else "Start Daemon")
                        }
                        OutlinedButton(onClick = {
                            pairedList = SmartShareCoreBridge.pairedDevices()
                            discoveredList = SmartShareCoreBridge.discoveredPeers()
                        }) {
                            Text("Refresh")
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
                                pairedList = SmartShareCoreBridge.pairedDevices()
                            }
                        },
                    ) {
                        Text("Pair with Linux PC")
                    }

                    Text("Paired Devices (${pairedList.size})", style = MaterialTheme.typography.titleMedium)
                    for (dev in pairedList) {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text("${dev.name} (${dev.os})", style = MaterialTheme.typography.titleSmall)
                                Text(dev.deviceId, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    Text("Nearby mDNS (${discoveredList.size})", style = MaterialTheme.typography.titleMedium)
                    for (peer in discoveredList) {
                        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(12.dp).fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column {
                                    Text("${peer.name} (${peer.os})")
                                    Text(peer.addr, style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(onClick = {
                                    scope.launch {
                                        statusText = withContext(Dispatchers.IO) {
                                            SmartShareCoreBridge.pairWithAddr(peer.addr)
                                        }
                                        pairedList = SmartShareCoreBridge.pairedDevices()
                                    }
                                }) {
                                    Text("Pair")
                                }
                            }
                        }
                    }
                }

                1 -> {
                    Text("Files, Clipboard & Handoff", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                            Text("Send Files")
                        }
                        OutlinedButton(onClick = onSendClipboard) {
                            Text("Push Clipboard")
                        }
                    }

                    AndroidView(
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                        factory = { ctx ->
                            TextView(ctx).apply {
                                text = "Hold & drag this chip to right edge → PC (Test Drop)"
                                textAlignment = View.TEXT_ALIGNMENT_CENTER
                                gravity = android.view.Gravity.CENTER
                                setBackgroundColor(AndroidColor.parseColor("#E3ECFF"))
                                setTextColor(AndroidColor.parseColor("#1D4ED8"))
                                var downX = 0f
                                var downY = 0f
                                var dragged = false
                                val startDrag = { view: View ->
                                    if (!dragged) {
                                        dragged = true
                                        val dir = File(ctx.cacheDir, "drag").apply { mkdirs() }
                                        val sample = File(dir, "smartshare-drop-sample.png")
                                        if (!sample.exists()) {
                                            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                                            bmp.eraseColor(AndroidColor.parseColor("#2563EB"))
                                            sample.outputStream().use { out ->
                                                bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
                                            }
                                            bmp.recycle()
                                        }
                                        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", sample)
                                        val clip = ClipData.newUri(ctx.contentResolver, "SmartShare Sample", uri)
                                        view.startDragAndDrop(
                                            clip,
                                            View.DragShadowBuilder(view),
                                            null,
                                            View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ,
                                        )
                                    }
                                }
                                setOnLongClickListener { v -> startDrag(v); true }
                                setOnTouchListener { v, ev ->
                                    when (ev.actionMasked) {
                                        MotionEvent.ACTION_DOWN -> {
                                            downX = ev.x
                                            downY = ev.y
                                            dragged = false
                                            false
                                        }
                                        MotionEvent.ACTION_MOVE -> {
                                            val dx = ev.x - downX
                                            val dy = ev.y - downY
                                            if (dx * dx + dy * dy > 256f) {
                                                startDrag(v)
                                                true
                                            } else {
                                                false
                                            }
                                        }
                                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                            dragged = false
                                            false
                                        }
                                        else -> false
                                    }
                                }
                            }
                        },
                    )

                    OutlinedTextField(
                        value = handoffInput,
                        onValueChange = { handoffInput = it },
                        label = { Text("Handoff URL to Linux") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Button(onClick = {
                        SmartShareCoreBridge.sendHandoffUrl(handoffInput)
                        statusText = "Sent Handoff URL to PC"
                    }) {
                        Text("Open on Linux PC")
                    }

                    Text("Remote Media & Find My PC", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            SmartShareCoreBridge.sendMediaControl(FfiMediaAction.PLAY_PAUSE)
                        }) { Text("Play/Pause") }
                        OutlinedButton(onClick = {
                            SmartShareCoreBridge.sendMediaControl(FfiMediaAction.NEXT)
                        }) { Text("Next") }
                        OutlinedButton(onClick = {
                            SmartShareCoreBridge.ringPairedDevices(true)
                        }) { Text("Ring PC") }
                    }
                }

                2 -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Installed Apps (${appList.size})", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = {
                            appList = SmartShareCoreBridge.refreshLocalApps(context)
                        }) { Text("Refresh") }
                    }
                    Text(
                        "Shizuku ready: ${ClipboardBridge.isShizukuAvailable()}. " +
                            "Launch apps from Linux via `smartshare-cli launch <id> <pkg>`.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(appList, key = { it.packageName }) { app ->
                            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(app.label, style = MaterialTheme.typography.titleSmall)
                                    Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }

                3 -> {
                    Text("Permissions & Continuity", style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { ShizukuStreamer.requestPermissionIfNeeded() }) {
                        Text("Grant Shizuku (App Streaming)")
                    }
                    OutlinedButton(onClick = {
                        scope.launch {
                            val granted = withContext(Dispatchers.IO) {
                                ShizukuStreamer.ensureOverlayGranted(context)
                            }
                            if (granted || Settings.canDrawOverlays(context)) {
                                DropOverlayController.refresh(context)
                                statusText = "Drag-to-PC edge drop overlay active!"
                            } else {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                )
                                context.startActivity(intent)
                            }
                        }
                    }) {
                        Text("Enable Drag-to-PC Drop Overlay")
                    }
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }) {
                        Text("Enable Notification & 2FA OTP Sync")
                    }
                    Text(
                        "• Core bindings: ../smartshare-core via UniFFI\n" +
                            "• Auto-accept from paired devices: enabled\n" +
                            "• Local-first QUIC + mDNS (pluggable for Quick Share / BLE / Wi-Fi Direct)",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
