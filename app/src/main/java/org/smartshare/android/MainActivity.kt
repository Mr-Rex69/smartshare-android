package org.smartshare.android

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.smartshare_core.FfiAppEntry
import uniffi.smartshare_core.FfiMediaAction
import uniffi.smartshare_core.FfiPairedDevice
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val pairingUri = intent?.data?.takeIf { it.scheme == "smartshare" }?.toString()

        setContent {
            SmartShareTheme {
                SmartShareApp(
                    initialPairingUri = pairingUri,
                    onStartDaemon = { SmartShareService.start(this) },
                    onStopDaemon = { SmartShareService.stop(this) },
                    onSendClipboard = {
                        ClipboardBridge.readCurrentText(this)?.let { text ->
                            SmartShareCoreBridge.sendClipboardText(text)
                            Toast.makeText(this, "Clipboard pushed to PC", Toast.LENGTH_SHORT).show()
                        } ?: Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }
    }
}

private fun formatBytesAndroid(bytes: Long): String {
    var v = bytes.coerceAtLeast(0L).toDouble()
    for (unit in listOf("B", "KB", "MB", "GB")) {
        if (v < 1024.0 || unit == "GB") {
            return if (unit == "B") "${v.toInt()} B" else String.format("%.1f %s", v, unit)
        }
        v /= 1024.0
    }
    return String.format("%.1f GB", v)
}

private fun isNotificationListenerEnabled(context: Context): Boolean {
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        ?: return false
    return flat.contains(context.packageName)
}

private fun loadPinnedPackages(context: Context): Set<String> {
    val prefs = context.getSharedPreferences("smartshare_ui", Context.MODE_PRIVATE)
    return prefs.getStringSet("pinned_apps", emptySet())?.toSet().orEmpty()
}

private fun savePinnedPackages(context: Context, pinned: Set<String>) {
    val prefs = context.getSharedPreferences("smartshare_ui", Context.MODE_PRIVATE)
    prefs.edit().putStringSet("pinned_apps", pinned).apply()
}

private fun loadAppIconBitmap(context: Context, pkg: String): ImageBitmap? = try {
    val drawable = context.packageManager.getApplicationIcon(pkg)
    val size = 96
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, size, size)
    drawable.draw(canvas)
    bmp.asImageBitmap()
} catch (_: Throwable) {
    null
}

@Composable
private fun StatusPill(label: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SmartShareApp(
    initialPairingUri: String?,
    onStartDaemon: () -> Unit,
    onStopDaemon: () -> Unit,
    onSendClipboard: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val uiState by SmartShareCoreBridge.uiState.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var pairingInput by remember { mutableStateOf(initialPairingUri ?: "") }
    var handoffInput by remember { mutableStateOf("https://") }
    var appSearch by remember { mutableStateOf("") }
    var appList by remember { mutableStateOf(AppCatalog.listLaunchableApps(context)) }
    var pinnedPkgs by remember { mutableStateOf(loadPinnedPackages(context)) }
    var unpairTarget by remember { mutableStateOf<FfiPairedDevice?>(null) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var notifGranted by remember { mutableStateOf(isNotificationListenerEnabled(context)) }
    var shizukuGranted by remember { mutableStateOf(ClipboardBridge.isShizukuAvailable()) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                overlayGranted = Settings.canDrawOverlays(context)
                notifGranted = isNotificationListenerEnabled(context)
                shizukuGranted = ClipboardBridge.isShizukuAvailable()
                SmartShareCoreBridge.refreshState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        SmartShareCoreBridge.refreshState()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        onStartDaemon()
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            SmartShareCoreBridge.sendUris(context, uris)
            Toast.makeText(context, "Streaming ${uris.size} file(s) to PC…", Toast.LENGTH_SHORT).show()
        }
    }

    // Incoming SAS pairing confirmation dialog
    uiState.pendingPair?.let { req ->
        AlertDialog(
            onDismissRequest = {},
            icon = { Icon(Icons.Rounded.Security, contentDescription = null) },
            title = { Text("Pair with ${req.name}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Verify this 6-digit code matches your ${req.os} device:")
                    Surface(
                        color = SmartShareColors.Amber.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = req.sasCode,
                            style = MaterialTheme.typography.headlineMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = SmartShareColors.Amber,
                            modifier = Modifier.padding(vertical = 12.dp, horizontal = 16.dp),
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { SmartShareCoreBridge.approvePair(req.deviceId, true) }) {
                    Text("Approve")
                }
            },
            dismissButton = {
                TextButton(onClick = { SmartShareCoreBridge.approvePair(req.deviceId, false) }) {
                    Text("Decline")
                }
            },
        )
    }

    // Incoming non-auto-accepted transfer offer
    uiState.pendingTransfer?.let { tx ->
        AlertDialog(
            onDismissRequest = {},
            icon = { Icon(Icons.Rounded.UploadFile, contentDescription = null) },
            title = { Text("Incoming Transfer") },
            text = {
                Text(
                    "${tx.fromName} wants to send ${tx.fileCount} file(s) (${formatBytesAndroid(tx.totalBytes)}).",
                )
            },
            confirmButton = {
                Button(onClick = { SmartShareCoreBridge.approveTransfer(tx.transferId, true) }) {
                    Text("Accept")
                }
            },
            dismissButton = {
                TextButton(onClick = { SmartShareCoreBridge.approveTransfer(tx.transferId, false) }) {
                    Text("Decline")
                }
            },
        )
    }

    // Unpair confirmation dialog
    unpairTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { unpairTarget = null },
            icon = { Icon(Icons.Rounded.Delete, contentDescription = null, tint = SmartShareColors.Red) },
            title = { Text("Unpair ${target.name}?") },
            text = { Text("You'll need to pair again before sending files or streaming apps.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = SmartShareColors.Red),
                    onClick = {
                        SmartShareCoreBridge.unpair(target.deviceId)
                        unpairTarget = null
                    },
                ) { Text("Unpair") }
            },
            dismissButton = {
                TextButton(onClick = { unpairTarget = null }) { Text("Cancel") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("SmartShare", fontWeight = FontWeight.SemiBold)
                        StatusPill(
                            label = if (uiState.running) "Active" else "Stopped",
                            color = if (uiState.running) SmartShareColors.Emerald else SmartShareColors.Slate,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        SmartShareCoreBridge.refreshState()
                        shizukuGranted = ClipboardBridge.isShizukuAvailable()
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh")
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                val items = listOf(
                    Triple("Devices", Icons.Rounded.Devices, 0),
                    Triple("Share", Icons.Rounded.Send, 1),
                    Triple("Apps", Icons.Rounded.Apps, 2),
                    Triple("Settings", Icons.Rounded.Settings, 3),
                )
                items.forEach { (label, icon, idx) ->
                    NavigationBarItem(
                        selected = tab == idx,
                        onClick = { tab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            // Live inline transfer progress bar visible across all tabs
            uiState.activeTransfers.firstOrNull()?.let { active ->
                val frac = (active.bytesDone.toFloat() / active.totalBytes.coerceAtLeast(1L).toFloat())
                    .coerceIn(0f, 1f)
                Surface(
                    color = SmartShareColors.Blue.copy(alpha = 0.12f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = (if (active.isSending) "Sending " else "Receiving ") +
                                    active.relativePath.substringAfterLast('/'),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (active.completed) "Done" else "${(frac * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                        )
                    }
                }
            }

            when (tab) {
                0 -> DevicesTab(
                    state = uiState,
                    pairingInput = pairingInput,
                    onPairingInputChange = { pairingInput = it },
                    onToggleDaemon = {
                        if (uiState.running) {
                            onStopDaemon()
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
                    },
                    onTogglePairingMode = { SmartShareCoreBridge.setPairingMode(it) },
                    onCopyMyUri = {
                        val uri = SmartShareCoreBridge.pairingUri()
                        if (uri != null) {
                            clipboard.setText(AnnotatedString(uri))
                            Toast.makeText(context, "Pairing URI copied", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Start daemon first", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onPairUri = {
                        val target = pairingInput.trim()
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                SmartShareCoreBridge.pairWithUri(target)
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            if (msg.startsWith("Paired")) pairingInput = ""
                        }
                    },
                    onPairAddr = { addr ->
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                SmartShareCoreBridge.pairWithAddr(addr)
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onSendFiles = { filePicker.launch(arrayOf("*/*")) },
                    onUnpair = { unpairTarget = it },
                )

                1 -> ShareTab(
                    state = uiState,
                    handoffInput = handoffInput,
                    onHandoffChange = { handoffInput = it },
                    onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                    onSendClipboard = onSendClipboard,
                    onSendHandoff = {
                        val url = handoffInput.trim().let {
                            if ("://" in it) it else "https://$it"
                        }
                        SmartShareCoreBridge.sendHandoffUrl(url)
                        Toast.makeText(context, "Opened link on PC", Toast.LENGTH_SHORT).show()
                    },
                    onMedia = { SmartShareCoreBridge.sendMediaControl(it) },
                    onRingPc = {
                        SmartShareCoreBridge.ringPairedDevices(true)
                        Toast.makeText(context, "Ringing paired PC", Toast.LENGTH_SHORT).show()
                    },
                )

                2 -> AppsTab(
                    apps = appList,
                    query = appSearch,
                    onQueryChange = { appSearch = it },
                    pinnedPkgs = pinnedPkgs,
                    shizukuReady = shizukuGranted,
                    onGrantShizuku = { ShizukuStreamer.requestPermissionIfNeeded() },
                    onTogglePin = { pkg ->
                        val next = pinnedPkgs.toMutableSet().apply {
                            if (!add(pkg)) remove(pkg)
                        }
                        pinnedPkgs = next
                        savePinnedPackages(context, next)
                    },
                    onRefresh = {
                        appList = SmartShareCoreBridge.refreshLocalApps(context)
                        Toast.makeText(context, "Synced ${appList.size} apps to PC", Toast.LENGTH_SHORT).show()
                    },
                )

                3 -> SettingsTab(
                    deviceId = uiState.deviceId,
                    shizukuGranted = shizukuGranted,
                    overlayGranted = overlayGranted,
                    notifGranted = notifGranted,
                    onGrantShizuku = { ShizukuStreamer.requestPermissionIfNeeded() },
                    onGrantOverlay = {
                        scope.launch {
                            val granted = withContext(Dispatchers.IO) {
                                ShizukuStreamer.ensureOverlayGranted(context)
                            }
                            if (granted || Settings.canDrawOverlays(context)) {
                                overlayGranted = true
                                DropOverlayController.refresh(context)
                                Toast.makeText(context, "Edge drop overlay enabled", Toast.LENGTH_SHORT).show()
                            } else {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }
                        }
                    },
                    onOpenNotifSettings = {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    },
                )
            }
        }
    }
}

@Composable
private fun DevicesTab(
    state: SmartShareUiState,
    pairingInput: String,
    onPairingInputChange: (String) -> Unit,
    onToggleDaemon: () -> Unit,
    onTogglePairingMode: (Boolean) -> Unit,
    onCopyMyUri: () -> Unit,
    onPairUri: () -> Unit,
    onPairAddr: (String) -> Unit,
    onSendFiles: () -> Unit,
    onUnpair: (FfiPairedDevice) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Hero Service Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.running) "Local node running" else "Local node stopped",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = state.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.running,
                        onCheckedChange = { onToggleDaemon() },
                    )
                }
                if (state.deviceId.isNotBlank()) {
                    Text(
                        text = "Device ID: ${state.deviceId}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Paired Devices
        Text(
            text = "Paired Devices (${state.pairedDevices.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (state.pairedDevices.isEmpty()) {
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No paired PC yet. Paste the pairing URI from SmartShare Linux or tap a nearby peer below.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            state.pairedDevices.forEach { dev ->
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(SmartShareColors.Blue.copy(alpha = 0.16f)),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Computer,
                                    contentDescription = null,
                                    tint = SmartShareColors.Blue,
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(dev.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = "${dev.os} • ${dev.lastAddr ?: dev.deviceId}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { onUnpair(dev) }) {
                                Icon(
                                    Icons.Rounded.Delete,
                                    contentDescription = "Unpair",
                                    tint = SmartShareColors.Red,
                                )
                            }
                        }
                        FilledTonalButton(onClick = onSendFiles) {
                            Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Send Files")
                        }
                    }
                }
            }
        }

        // Pairing Card
        Text(
            text = "Pair New Device",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Accept Incoming Pairing", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Allow Linux to pair via nearby scan",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.pairingMode,
                        enabled = state.running,
                        onCheckedChange = onTogglePairingMode,
                    )
                }

                OutlinedTextField(
                    value = pairingInput,
                    onValueChange = onPairingInputChange,
                    label = { Text("Paste smartshare://pair URI") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    trailingIcon = {
                        if (pairingInput.isNotEmpty()) {
                            IconButton(onClick = { onPairingInputChange("") }) {
                                Icon(Icons.Rounded.Clear, contentDescription = "Clear")
                            }
                        }
                    },
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = state.running && pairingInput.startsWith("smartshare://pair"),
                        onClick = onPairUri,
                    ) {
                        Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pair")
                    }
                    OutlinedButton(
                        enabled = state.running,
                        onClick = onCopyMyUri,
                    ) {
                        Text("Copy My URI")
                    }
                }
            }
        }

        // Nearby mDNS Peers
        Text(
            text = "Nearby mDNS (${state.discoveredPeers.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        if (state.discoveredPeers.isEmpty()) {
            Text(
                text = "Keep your phone and Linux PC on the same Wi-Fi network.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.discoveredPeers.forEach { peer ->
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(14.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Rounded.Wifi, contentDescription = null, tint = SmartShareColors.Blue)
                            Column {
                                Text(peer.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${peer.os} • ${peer.addr}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        TextButton(enabled = state.running, onClick = { onPairAddr(peer.addr) }) {
                            Text("Pair")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareTab(
    state: SmartShareUiState,
    handoffInput: String,
    onHandoffChange: (String) -> Unit,
    onPickFiles: () -> Unit,
    onSendClipboard: () -> Unit,
    onSendHandoff: () -> Unit,
    onMedia: (FfiMediaAction) -> Unit,
    onRingPc: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Quick Send Card
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Quick Send", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = onPickFiles,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Send Files")
                    }
                    OutlinedButton(
                        onClick = onSendClipboard,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Clipboard")
                    }
                }
            }
        }

        // Active Transfers
        if (state.activeTransfers.isNotEmpty()) {
            Text("Active Transfers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            state.activeTransfers.forEach { tx ->
                val frac = (tx.bytesDone.toFloat() / tx.totalBytes.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = tx.relativePath.substringAfterLast('/'),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (tx.completed) "Done" else "${(frac * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                        )
                        Text(
                            text = "${formatBytesAndroid(tx.bytesDone)} / ${formatBytesAndroid(tx.totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Drag-to-PC test handle (styled wrapper around native global drag)
        Surface(
            color = SmartShareColors.Blue.copy(alpha = 0.12f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Icon(Icons.Rounded.DragIndicator, contentDescription = null, tint = SmartShareColors.Blue)
                AndroidView(
                    modifier = Modifier.weight(1f).height(48.dp),
                    factory = { ctx ->
                        TextView(ctx).apply {
                            text = "Hold & drag to right edge → PC (Test Drop)"
                            textAlignment = View.TEXT_ALIGNMENT_CENTER
                            gravity = Gravity.CENTER
                            setBackgroundColor(AndroidColor.TRANSPARENT)
                            setTextColor(AndroidColor.parseColor("#3B82F6"))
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
            }
        }

        // URL Handoff
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.Link, contentDescription = null, tint = SmartShareColors.Blue)
                    Text("URL Handoff", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                OutlinedTextField(
                    value = handoffInput,
                    onValueChange = onHandoffChange,
                    label = { Text("Open URL on Linux PC") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Button(onClick = onSendHandoff) {
                    Icon(Icons.Rounded.Launch, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Open on PC")
                }
            }
        }

        // Remote Media & Ring PC
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Remote Media & Find My PC", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalIconButton(onClick = { onMedia(FfiMediaAction.PREVIOUS) }) {
                            Icon(Icons.Rounded.SkipPrevious, contentDescription = "Previous")
                        }
                        FilledTonalIconButton(onClick = { onMedia(FfiMediaAction.PLAY_PAUSE) }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Play/Pause")
                        }
                        FilledTonalIconButton(onClick = { onMedia(FfiMediaAction.NEXT) }) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = "Next")
                        }
                    }
                    OutlinedButton(onClick = onRingPc) {
                        Icon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Ring PC")
                    }
                }
            }
        }
    }
}

@Composable
private fun AppsTab(
    apps: List<FfiAppEntry>,
    query: String,
    onQueryChange: (String) -> Unit,
    pinnedPkgs: Set<String>,
    shizukuReady: Boolean,
    onGrantShizuku: () -> Unit,
    onTogglePin: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps else apps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }
    val pinnedApps = remember(apps, pinnedPkgs) {
        apps.filter { it.packageName in pinnedPkgs }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Shizuku readiness banner
        Surface(
            color = (if (shizukuReady) SmartShareColors.Emerald else SmartShareColors.Amber).copy(alpha = 0.14f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (shizukuReady) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = if (shizukuReady) SmartShareColors.Emerald else SmartShareColors.Amber,
                    )
                    Text(
                        text = if (shizukuReady) "Shizuku ready for Linux app streaming" else "Grant Shizuku to stream apps to Linux",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!shizukuReady) {
                    TextButton(onClick = onGrantShizuku) { Text("Grant") }
                }
            }
        }

        // Search bar + sync button
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("Search ${apps.size} installed apps…") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Rounded.Clear, contentDescription = "Clear")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            FilledTonalIconButton(onClick = onRefresh) {
                Icon(Icons.Rounded.Sync, contentDescription = "Sync app catalog to PC")
            }
        }

        if (pinnedApps.isNotEmpty() && query.isBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pinnedApps.forEach { app ->
                    AssistChip(
                        onClick = { onTogglePin(app.packageName) },
                        label = { Text(app.label, maxLines = 1) },
                        leadingIcon = {
                            Icon(Icons.Rounded.Star, contentDescription = null, modifier = Modifier.size(16.dp), tint = SmartShareColors.Amber)
                        },
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(filtered, key = { it.packageName }) { app ->
                val isPinned = app.packageName in pinnedPkgs
                var iconBmp by remember(app.packageName) { mutableStateOf<ImageBitmap?>(null) }
                LaunchedEffect(app.packageName) {
                    iconBmp = withContext(Dispatchers.IO) { loadAppIconBitmap(context, app.packageName) }
                }
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (iconBmp != null) {
                            Image(
                                bitmap = iconBmp!!,
                                contentDescription = null,
                                modifier = Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)),
                            )
                        } else {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(SmartShareColors.Blue.copy(alpha = 0.16f)),
                            ) {
                                Text(
                                    text = app.label.take(1).uppercase(),
                                    fontWeight = FontWeight.Bold,
                                    color = SmartShareColors.Blue,
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = { onTogglePin(app.packageName) }) {
                            Icon(
                                imageVector = if (isPinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                contentDescription = if (isPinned) "Unpin" else "Pin",
                                tint = if (isPinned) SmartShareColors.Amber else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionChecklistCard(
    title: String,
    subtitle: String,
    granted: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    actionLabel: String,
    onClick: () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(14.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background((if (granted) SmartShareColors.Emerald else SmartShareColors.Amber).copy(alpha = 0.14f)),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (granted) SmartShareColors.Emerald else SmartShareColors.Amber,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    StatusPill(
                        label = if (granted) "Granted" else "Needed",
                        color = if (granted) SmartShareColors.Emerald else SmartShareColors.Amber,
                    )
                }
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!granted) {
                TextButton(onClick = onClick) { Text(actionLabel) }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    deviceId: String,
    shizukuGranted: Boolean,
    overlayGranted: Boolean,
    notifGranted: Boolean,
    onGrantShizuku: () -> Unit,
    onGrantOverlay: () -> Unit,
    onOpenNotifSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Permissions & Continuity", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

        PermissionChecklistCard(
            title = "Shizuku",
            subtitle = "Enables app streaming, background clipboard & instant link handoff",
            granted = shizukuGranted,
            icon = Icons.Rounded.Security,
            actionLabel = "Grant",
            onClick = onGrantShizuku,
        )

        PermissionChecklistCard(
            title = "Edge Drop Overlay",
            subtitle = "Shows the drag-to-PC edge pill across apps & streamed windows",
            granted = overlayGranted,
            icon = Icons.Rounded.Layers,
            actionLabel = "Enable",
            onClick = onGrantOverlay,
        )

        PermissionChecklistCard(
            title = "Notifications & 2FA OTP",
            subtitle = "Syncs alerts, call controls & auto-copies one-time codes to PC",
            granted = notifGranted,
            icon = Icons.Rounded.Notifications,
            actionLabel = "Enable",
            onClick = onOpenNotifSettings,
        )

        Spacer(Modifier.height(4.dp))
        Text("About", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.Info, contentDescription = null, tint = SmartShareColors.Blue)
                    Text("SmartShare Android v0.1.0", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                if (deviceId.isNotBlank()) {
                    Text(
                        "ID: $deviceId",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "Local-first encrypted QUIC + mDNS via smartshare-core (UniFFI). Auto-accepts transfers from paired devices.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
