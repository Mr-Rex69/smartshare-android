package org.smartshare.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.KeyEvent
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uniffi.smartshare_core.FfiAppEntry
import uniffi.smartshare_core.FfiCallActionKind
import uniffi.smartshare_core.FfiCallState
import uniffi.smartshare_core.FfiDiscoveredPeer
import uniffi.smartshare_core.FfiException
import uniffi.smartshare_core.FfiMediaAction
import uniffi.smartshare_core.FfiNodeEvent
import uniffi.smartshare_core.FfiPairedDevice
import uniffi.smartshare_core.FfiRecentAppEntry
import uniffi.smartshare_core.FfiTransferDirection
import uniffi.smartshare_core.SmartShareHandle
import java.io.File
import java.util.concurrent.Executors

data class TransferItemState(
    val transferId: String,
    val fileIndex: Long,
    val relativePath: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val isSending: Boolean,
    val completed: Boolean = false,
)

data class PendingPairPrompt(
    val deviceId: String,
    val name: String,
    val os: String,
    val sasCode: String,
)

data class PendingTransferPrompt(
    val transferId: String,
    val fromDeviceId: String,
    val fromName: String,
    val fileCount: Long,
    val totalBytes: Long,
)

data class SmartShareUiState(
    val running: Boolean = false,
    val deviceId: String = "",
    val pairingMode: Boolean = false,
    val statusMessage: String = "Ready — start daemon and pair with your Linux PC.",
    val pairedDevices: List<FfiPairedDevice> = emptyList(),
    val discoveredPeers: List<FfiDiscoveredPeer> = emptyList(),
    val activeTransfers: List<TransferItemState> = emptyList(),
    val pendingPair: PendingPairPrompt? = null,
    val pendingTransfer: PendingTransferPrompt? = null,
    val shizukuReady: Boolean = false,
)

/**
 * Kotlin wrapper around UniFFI-generated `SmartShareHandle` from `../smartshare-core`.
 * Handles background event pumping, clipboard sync, file staging, handoff, media, and ring.
 */
object SmartShareCoreBridge {
    private const val TAG = "SmartShareCoreBridge"
    private const val RX_CHANNEL_ID = "smartshare_received"
    private val lifecycleLock = Any()
    private val clipExecutor = Executors.newSingleThreadExecutor()
    private val ioExecutor = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var handle: SmartShareHandle? = null

    @Volatile
    private var running = false
    private var activeRingtone: Ringtone? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var batteryAppContext: Context? = null
    private var telephonyManager: TelephonyManager? = null
    private var telephonyCallback: TelephonyCallback? = null
    @Volatile
    var currentTelephonyState: Int = TelephonyManager.CALL_STATE_IDLE
        private set
    private var lastBatteryLevel = -1
    private var lastBatteryCharging = false
    private var lastAppsRefreshMs = 0L
    private val batteryHeartbeat = object : Runnable {
        override fun run() {
            if (!running || handle == null) return
            if (lastBatteryLevel >= 0) {
                sendBatteryStatus(lastBatteryLevel, lastBatteryCharging)
            }
            mainHandler.postDelayed(this, 120_000L)
        }
    }

    @Volatile
    var onStatusEvent: ((String) -> Unit)? = null

    private val _uiState = MutableStateFlow(SmartShareUiState())
    val uiState: StateFlow<SmartShareUiState> = _uiState.asStateFlow()

    private fun postStatus(msg: String) {
        _uiState.update { state ->
            state.copy(
                running = handle != null,
                statusMessage = msg,
                pairedDevices = pairedDevices(),
                discoveredPeers = discoveredPeers(),
                shizukuReady = ClipboardBridge.isShizukuAvailable(),
            )
        }
        onStatusEvent?.invoke(msg)
    }

    fun start(context: Context) {
        if (handle != null) return
        val appContext = context.applicationContext
        ioExecutor.execute {
            synchronized(lifecycleLock) {
                if (handle != null) return@synchronized
                try {
                    val cfgDir = File(appContext.filesDir, "smartshare-cfg").apply { mkdirs() }
                    val rxBase = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: appContext.filesDir
                    val rxDir = File(rxBase, "SmartShare").apply { mkdirs() }

                    val h = SmartShareHandle.start(
                        configDir = cfgDir.absolutePath,
                        receiveDir = rxDir.absolutePath,
                        deviceName = Build.MODEL,
                        bindPort = 49200u,
                    )
                    handle = h
                    running = true

                    // Publish launchable Android apps so Linux can list and stream them.
                    h.setLocalApps(AppCatalog.listLaunchableApps(appContext))

                    mainHandler.post {
                        ClipboardBridge.registerListener(
                            appContext,
                            onTextChanged = { text -> sendClipboardText(text) },
                            onImageChanged = { mime, bytes -> sendClipboardImage(mime, bytes) },
                            onFileUriCopied = { uri -> sendUris(appContext, listOf(uri)) },
                        )
                        registerBatteryMonitor(appContext)
                        registerTelephonyMonitor(appContext)
                    }
                    startEventPump(appContext, h)
                    val shizukuOk = ClipboardBridge.isShizukuAvailable()
                    if (shizukuOk) {
                        ShizukuStreamer.grantBackgroundCapabilities(appContext)
                        DropOverlayController.refresh(appContext)
                    }
                    val devId = h.deviceId()
                    _uiState.update {
                        it.copy(
                            running = true,
                            deviceId = devId,
                            statusMessage = "SmartShare active on local Wi-Fi.",
                            pairedDevices = pairedDevices(),
                            discoveredPeers = discoveredPeers(),
                            shizukuReady = shizukuOk,
                        )
                    }
                    Log.i(TAG, "SmartShare core started, id=$devId")
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to start SmartShare core", e)
                    _uiState.update {
                        it.copy(
                            running = false,
                            statusMessage = "Failed to start: ${e.message}",
                        )
                    }
                }
            }
        }
    }

    fun stop() {
        running = false
        ClipboardBridge.stopWatcher()
        mainHandler.post {
            unregisterBatteryMonitor()
            unregisterTelephonyMonitor()
        }
        ioExecutor.execute {
            synchronized(lifecycleLock) {
                activeRingtone?.stop()
                activeRingtone = null
                ShizukuStreamer.stopAppStream()
                handle?.stop()
                handle?.close()
                handle = null
                _uiState.update {
                    it.copy(
                        running = false,
                        pairingMode = false,
                        activeTransfers = emptyList(),
                        pendingPair = null,
                        pendingTransfer = null,
                        statusMessage = "Daemon stopped.",
                    )
                }
                Log.i(TAG, "SmartShare core stopped")
            }
        }
    }

    private fun registerBatteryMonitor(context: Context) {
        if (batteryReceiver != null) return
        val appCtx = context.applicationContext
        batteryAppContext = appCtx
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                intent ?: return
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                if (level < 0) return
                val pct = ((level * 100f) / scale).toInt().coerceIn(0, 100)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                if (pct == lastBatteryLevel && charging == lastBatteryCharging) return
                lastBatteryLevel = pct
                lastBatteryCharging = charging
                sendBatteryStatus(pct, charging)
            }
        }
        batteryReceiver = receiver
        val sticky = appCtx.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        sticky?.let { receiver.onReceive(appCtx, it) }
        mainHandler.removeCallbacks(batteryHeartbeat)
        mainHandler.postDelayed(batteryHeartbeat, 120_000L)
    }

    private fun unregisterBatteryMonitor() {
        mainHandler.removeCallbacks(batteryHeartbeat)
        val r = batteryReceiver ?: return
        try {
            batteryAppContext?.unregisterReceiver(r)
        } catch (_: Throwable) {}
        batteryReceiver = null
        batteryAppContext = null
        lastBatteryLevel = -1
    }

    private fun registerTelephonyMonitor(context: Context) {
        if (telephonyCallback != null) return
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "READ_PHONE_STATE not granted; relying on notification call state only")
            return
        }
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                currentTelephonyState = state
                val label = when (state) {
                    TelephonyManager.CALL_STATE_RINGING -> "RINGING"
                    TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
                    else -> "IDLE"
                }
                Log.i("SmartShareCall", "TelephonyCallback state=$label")
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING ->
                        SmartShareNotificationListener.onTelephonyStateChanged(FfiCallState.RINGING)
                    TelephonyManager.CALL_STATE_OFFHOOK ->
                        SmartShareNotificationListener.onTelephonyStateChanged(FfiCallState.ACTIVE)
                    else ->
                        SmartShareNotificationListener.onTelephonyStateChanged(FfiCallState.ENDED)
                }
            }
        }
        try {
            tm.registerTelephonyCallback(context.mainExecutor, cb)
            telephonyManager = tm
            telephonyCallback = cb
            currentTelephonyState = tm.callState
        } catch (e: Throwable) {
            Log.w(TAG, "Failed registering TelephonyCallback: ${e.message}")
        }
    }

    private fun unregisterTelephonyMonitor() {
        val cb = telephonyCallback ?: return
        try {
            telephonyManager?.unregisterTelephonyCallback(cb)
        } catch (_: Throwable) {}
        telephonyCallback = null
        telephonyManager = null
        currentTelephonyState = TelephonyManager.CALL_STATE_IDLE
    }

    private fun sendBatteryStatus(level: Int, charging: Boolean) {
        val h = handle ?: return
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendBatteryStatus(dev.deviceId, level.toUByte(), charging)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun startEventPump(context: Context, h: SmartShareHandle) {
        Thread({
            ensureRxChannel(context)
            while (running && handle === h) {
                val events = try {
                    h.drainEvents(500u)
                } catch (_: Throwable) {
                    break
                }
                for (ev in events) {
                    handleEvent(context, ev)
                }
            }
        }, "smartshare-event-pump").start()
    }

    private fun handleEvent(context: Context, ev: FfiNodeEvent) {
        when (ev) {
            is FfiNodeEvent.PeerDiscovered -> {
                _uiState.update { it.copy(discoveredPeers = discoveredPeers()) }
            }
            is FfiNodeEvent.Paired -> {
                _uiState.update { it.copy(pendingPair = null) }
                postStatus("Paired with ${ev.device.name} (SAS ${ev.sasCode})")
                if (lastBatteryLevel >= 0) {
                    sendBatteryStatus(lastBatteryLevel, lastBatteryCharging)
                }
            }
            is FfiNodeEvent.PairingRequested -> {
                _uiState.update {
                    it.copy(
                        pendingPair = PendingPairPrompt(
                            deviceId = ev.deviceId,
                            name = ev.name,
                            os = ev.os,
                            sasCode = ev.sasCode,
                        ),
                        statusMessage = "Pairing request from ${ev.name} (SAS ${ev.sasCode})",
                    )
                }
                onStatusEvent?.invoke("Pairing request from ${ev.name}")
            }
            is FfiNodeEvent.TransferOffered -> {
                if (!ev.autoAccepted) {
                    _uiState.update {
                        it.copy(
                            pendingTransfer = PendingTransferPrompt(
                                transferId = ev.transferId,
                                fromDeviceId = ev.fromDeviceId,
                                fromName = ev.fromName,
                                fileCount = ev.fileCount.toLong(),
                                totalBytes = ev.totalBytes.toLong(),
                            ),
                            statusMessage = "${ev.fromName} wants to send ${ev.fileCount} file(s)",
                        )
                    }
                }
            }
            is FfiNodeEvent.TransferProgress -> {
                val done = ev.bytesDone.toLong()
                val total = ev.totalBytes.toLong().coerceAtLeast(1L)
                val item = TransferItemState(
                    transferId = ev.transferId,
                    fileIndex = ev.fileIndex.toLong(),
                    relativePath = ev.relativePath,
                    bytesDone = done,
                    totalBytes = total,
                    isSending = ev.direction == FfiTransferDirection.SEND,
                    completed = done >= total,
                )
                _uiState.update { state ->
                    val updated = state.activeTransfers
                        .filterNot { it.transferId == item.transferId && it.fileIndex == item.fileIndex }
                        .toMutableList()
                    updated.add(0, item)
                    state.copy(activeTransfers = updated.take(6))
                }
                if (item.completed) {
                    mainHandler.postDelayed({
                        _uiState.update { state ->
                            state.copy(
                                activeTransfers = state.activeTransfers.filterNot {
                                    it.completed && it.transferId == item.transferId && it.fileIndex == item.fileIndex
                                },
                            )
                        }
                    }, 3500L)
                }
            }
            is FfiNodeEvent.TransferCompleted -> {
                val tid = ev.transferId
                mainHandler.postDelayed({
                    _uiState.update { state ->
                        state.copy(activeTransfers = state.activeTransfers.filterNot { it.transferId == tid })
                    }
                }, 2500L)
                postStatus("Transfer completed (${ev.fileCount} file(s))")
            }
            is FfiNodeEvent.ClipboardTextReceived -> {
                mainHandler.post { ClipboardBridge.writeIncomingText(context, ev.text) }
                postStatus("Clipboard synced from ${ev.fromName}")
            }
            is FfiNodeEvent.ClipboardImageReceived -> {
                mainHandler.post { ClipboardBridge.writeIncomingImage(context, ev.mime, ev.bytes) }
                postStatus("Image clipboard synced from ${ev.fromName}")
            }
            is FfiNodeEvent.FileReceived -> {
                val savedFile = File(ev.savedPath)
                val (publicUri, mime) = publishToPublicDownloads(context, ev.relativePath, savedFile)
                postFileNotification(context, ev.relativePath, savedFile, publicUri, mime)
                postStatus("Received ${ev.relativePath} → Downloads/SmartShare")
            }
            is FfiNodeEvent.HandoffUrlReceived -> {
                handleIncomingUrl(context, ev.fromName, ev.url, ev.title)
            }
            is FfiNodeEvent.MediaControlReceived -> {
                dispatchMedia(context, ev.action)
            }
            is FfiNodeEvent.NotificationActionReceived -> {
                if (ev.dismiss) {
                    SmartShareNotificationListener.dismissFromRemote(ev.id)
                }
            }
            is FfiNodeEvent.RingRequested -> {
                handleRing(context, ev.active)
            }
            is FfiNodeEvent.AppStreamRequested -> {
                handle?.let { h ->
                    ShizukuStreamer.startAppStream(
                        context = context,
                        handle = h,
                        sessionId = ev.sessionId,
                        packageName = ev.packageName,
                        width = ev.width.toInt(),
                        height = ev.height.toInt(),
                        dpi = ev.dpi.toInt(),
                    )
                }
            }
            is FfiNodeEvent.AppStreamStopped -> {
                ShizukuStreamer.stopAppStream()
            }
            is FfiNodeEvent.LaunchScrcpyRequested -> {
                ShizukuStreamer.launchScrcpyRawArgs(context, ev.args)
            }
            is FfiNodeEvent.StopScrcpyRequested -> {
                ShizukuStreamer.stopAppStream()
            }
            is FfiNodeEvent.SocketTunnelRequested -> {
                handle?.let { h ->
                    ShizukuStreamer.bridgeTunnel(
                        context = context,
                        handle = h,
                        tunnelId = ev.tunnelId,
                        socketName = ev.socketName,
                    )
                }
            }
            is FfiNodeEvent.RecentAppsRequested -> {
                if (lastBatteryLevel >= 0) {
                    sendBatteryStatus(lastBatteryLevel, lastBatteryCharging)
                }
                ioExecutor.execute {
                    val raw = if (ClipboardBridge.isShizukuAvailable()) {
                        ShizukuStreamer.getRecentAppsViaShell(context)
                    } else {
                        emptyList()
                    }
                    val pm = context.packageManager
                    val entries = raw.map { (pkg, tid, did) ->
                        val label = try {
                            val ai = pm.getApplicationInfo(pkg, 0)
                            pm.getApplicationLabel(ai).toString()
                        } catch (_: Throwable) {
                            pkg.substringAfterLast('.')
                        }
                        FfiRecentAppEntry(
                            packageName = pkg,
                            label = label,
                            taskId = tid.toUInt(),
                            displayId = did.toUInt(),
                        )
                    }
                    try {
                        handle?.setLocalRecentApps(entries)
                    } catch (_: Throwable) {}
                }
            }
            is FfiNodeEvent.AppIconsRequested -> {
                ioExecutor.execute {
                    val icons = AppCatalog.renderAppIcons(
                        context = context,
                        packages = ev.packages,
                        sizePx = ev.sizePx.toInt(),
                    )
                    try {
                        handle?.fulfillAppIcons(ev.requestId, icons)
                    } catch (_: Throwable) {}
                }
            }
            is FfiNodeEvent.LaunchAppOnDisplayRequested -> {
                ioExecutor.execute {
                    val ok = if (ClipboardBridge.isShizukuAvailable()) {
                        ShizukuStreamer.launchAppOnDisplayViaShell(
                            context,
                            ev.packageName,
                            ev.displayId.toInt(),
                        )
                    } else {
                        false
                    }
                    onStatusEvent?.invoke(
                        if (ok) "Opened ${ev.packageName}" else "Start Shizuku to switch apps remotely",
                    )
                }
            }
            is FfiNodeEvent.AppListRequested -> {
                val now = System.currentTimeMillis()
                if (now - lastAppsRefreshMs >= 5000L) {
                    lastAppsRefreshMs = now
                    ioExecutor.execute { refreshLocalApps(context) }
                }
            }
            is FfiNodeEvent.CallActionReceived -> {
                ioExecutor.execute {
                    handleIncomingCallAction(context, ev.action, ev.number.orEmpty())
                }
            }
            is FfiNodeEvent.Error -> {
                postStatus("Error: ${ev.message}")
            }
            else -> {}
        }
    }

    fun isRunning(): Boolean = handle != null

    fun refreshState() {
        _uiState.update {
            it.copy(
                running = handle != null,
                pairedDevices = pairedDevices(),
                discoveredPeers = discoveredPeers(),
                shizukuReady = ClipboardBridge.isShizukuAvailable(),
            )
        }
    }

    fun pairedDevices(): List<FfiPairedDevice> = try {
        handle?.pairedDevices().orEmpty()
    } catch (_: Throwable) {
        emptyList()
    }

    fun discoveredPeers(): List<FfiDiscoveredPeer> = try {
        handle?.discoveredPeers().orEmpty()
    } catch (_: Throwable) {
        emptyList()
    }

    fun setPairingMode(enabled: Boolean) {
        try {
            handle?.setPairingMode(enabled)
            _uiState.update {
                it.copy(
                    pairingMode = enabled,
                    statusMessage = if (enabled) "Accepting incoming pairing requests" else "Incoming pairing disabled",
                )
            }
        } catch (_: Throwable) {}
    }

    fun pairingUri(): String? = try {
        handle?.pairingUri(null)
    } catch (_: Throwable) {
        null
    }

    fun approvePair(deviceId: String, accept: Boolean) {
        _uiState.update { it.copy(pendingPair = null) }
        ioExecutor.execute {
            try {
                handle?.approvePair(deviceId, accept)
                postStatus(if (accept) "Approved pairing request" else "Declined pairing request")
            } catch (e: Throwable) {
                postStatus("Pairing decision failed: ${e.message}")
            }
        }
    }

    fun approveTransfer(transferId: String, accept: Boolean) {
        _uiState.update { it.copy(pendingTransfer = null) }
        ioExecutor.execute {
            try {
                handle?.approveTransfer(transferId, accept)
                postStatus(if (accept) "Receiving incoming transfer…" else "Declined incoming transfer")
            } catch (e: Throwable) {
                postStatus("Transfer decision failed: ${e.message}")
            }
        }
    }

    fun unpair(deviceId: String) {
        ioExecutor.execute {
            try {
                handle?.unpair(deviceId)
                postStatus("Device unpaired")
            } catch (e: Throwable) {
                postStatus("Unpair failed: ${e.message}")
            }
        }
    }

    fun pairWithUri(uri: String): String {
        val h = handle ?: return "Start the SmartShare service first."
        return try {
            val paired = h.pairWithUri(uri)
            val msg = "Paired with ${paired.name} (${paired.os})"
            postStatus(msg)
            msg
        } catch (e: FfiException) {
            "Pairing failed: ${e.message}"
        } catch (e: Throwable) {
            "Pairing error: ${e.message}"
        }
    }

    fun pairWithAddr(addr: String): String {
        val h = handle ?: return "Start the SmartShare service first."
        return try {
            val paired = h.pairWithAddr(addr)
            val msg = "Paired with ${paired.name}"
            postStatus(msg)
            msg
        } catch (e: Throwable) {
            "Pairing failed: ${e.message}"
        }
    }

    fun sendClipboardText(text: String) {
        val h = handle ?: return
        clipExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendClipboardText(dev.deviceId, text)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Clipboard sync failed", e)
            }
        }
    }

    fun sendClipboardImage(mime: String, bytes: ByteArray) {
        val h = handle ?: return
        clipExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendClipboardImage(dev.deviceId, mime, bytes)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Image clipboard sync failed", e)
            }
        }
    }

    fun sendHandoffUrl(url: String) {
        val h = handle ?: return
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendHandoffUrl(dev.deviceId, url, null)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Handoff failed", e)
            }
        }
    }

    fun sendNotification(
        id: String,
        appName: String,
        title: String,
        body: String,
        canReply: Boolean,
        packageName: String? = null,
    ) {
        val h = handle ?: return
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendNotification(dev.deviceId, id, packageName, appName, title, body, canReply)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Notification sync failed", e)
            }
        }
    }

    fun sendCallEvent(state: FfiCallState, callerName: String, callerNumber: String) {
        val h = handle ?: return
        val now = System.currentTimeMillis()
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendCallEvent(dev.deviceId, state, callerName, callerNumber, now)
                }
            } catch (e: Throwable) {
                Log.d(TAG, "Call event sync failed: ${e.message}")
            }
        }
    }

    private fun handleIncomingUrl(context: Context, fromName: String, url: String, title: String?) {
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return
        ioExecutor.execute {
            val openedViaShizuku = ClipboardBridge.isShizukuAvailable() &&
                ShizukuStreamer.openUrlViaShell(context, url)
            if (openedViaShizuku) {
                onStatusEvent?.invoke("Opened link from $fromName")
                return@execute
            }
            // Fallback when Shizuku isn't running: bypass BAL with a clickable notification.
            val mgr = context.getSystemService(NotificationManager::class.java)
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                context,
                url.hashCode(),
                viewIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notif = Notification.Builder(context, RX_CHANNEL_ID)
                .setContentTitle(title?.takeIf { it.isNotBlank() } ?: "Link from $fromName")
                .setContentText(url)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            mgr.notify(url.hashCode(), notif)
            onStatusEvent?.invoke("Tap notification to open link from $fromName")
        }
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingCallAction(
        context: Context,
        action: FfiCallActionKind,
        number: String,
    ) {
        val name = when (action) {
            FfiCallActionKind.ANSWER -> "answer"
            FfiCallActionKind.DECLINE -> "decline"
            FfiCallActionKind.END -> "end"
            FfiCallActionKind.MUTE -> "mute"
            FfiCallActionKind.DIAL -> "dial"
        }
        Log.i("SmartShareCall", "handleIncomingCallAction($name) telephonyState=$currentTelephonyState")

        val isCellular = currentTelephonyState != TelephonyManager.CALL_STATE_IDLE
        val hasAnswerPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ANSWER_PHONE_CALLS,
        ) == PackageManager.PERMISSION_GRANTED

        // For cellular calls, TelecomManager is the authoritative API on Samsung One UI / Android 12+
        // (avoids flaky localized notification buttons or BAL-blocked Activity PendingIntents).
        if (isCellular && hasAnswerPerm && (name == "answer" || name == "decline" || name == "end")) {
            val tm = context.getSystemService(TelecomManager::class.java)
            if (tm != null) {
                try {
                    val ok = if (name == "answer") {
                        tm.acceptRingingCall()
                        true
                    } else {
                        tm.endCall()
                    }
                    Log.i("SmartShareCall", "TelecomManager($name) [primary] -> $ok")
                    if (ok) {
                        onStatusEvent?.invoke("Call action: $name")
                        return
                    }
                } catch (e: Throwable) {
                    Log.w("SmartShareCall", "TelecomManager($name) [primary] failed", e)
                }
            }
        }

        if (name != "dial" && SmartShareNotificationListener.invokeCallAction(name)) {
            onStatusEvent?.invoke("Call action: $name")
            return
        }

        if (name == "mute") {
            val am = context.getSystemService(AudioManager::class.java)
            if (am != null) {
                val nextMuted = !am.isMicrophoneMute
                am.isMicrophoneMute = nextMuted
                Log.i("SmartShareCall", "AudioManager.isMicrophoneMute -> $nextMuted")
                onStatusEvent?.invoke(if (nextMuted) "Call muted" else "Call unmuted")
                return
            }
        }

        if (!isCellular && hasAnswerPerm && (name == "answer" || name == "decline" || name == "end")) {
            val tm = context.getSystemService(TelecomManager::class.java)
            if (tm != null) {
                try {
                    val ok = if (name == "answer") {
                        tm.acceptRingingCall()
                        true
                    } else {
                        tm.endCall()
                    }
                    Log.i("SmartShareCall", "TelecomManager($name) [fallback] -> $ok")
                    if (ok) {
                        onStatusEvent?.invoke("Call action: $name")
                        return
                    }
                } catch (e: Throwable) {
                    Log.w("SmartShareCall", "TelecomManager($name) [fallback] failed", e)
                }
            }
        } else if (!hasAnswerPerm && (name == "answer" || name == "decline" || name == "end")) {
            Log.w("SmartShareCall", "ANSWER_PHONE_CALLS not granted; falling back to Shizuku")
        }

        if (ClipboardBridge.isShizukuAvailable() &&
            ShizukuStreamer.performCallActionViaShell(context, name, number)
        ) {
            onStatusEvent?.invoke("Call action: $name")
            return
        }
        if (name == "dial") {
            val clean = number.filter { it.isDigit() || it in "+*#" }
            if (clean.isNotEmpty()) {
                val mgr = context.getSystemService(NotificationManager::class.java)
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val pi = PendingIntent.getActivity(
                    context,
                    clean.hashCode(),
                    dialIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val notif = Notification.Builder(context, RX_CHANNEL_ID)
                    .setContentTitle("Dial $clean")
                    .setContentText("Tap to open dialer")
                    .setSmallIcon(android.R.drawable.ic_menu_call)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                mgr.notify(clean.hashCode(), notif)
            }
        }
    }

    fun sendNotificationDismissed(id: String) {
        val h = handle ?: return
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendNotificationAction(dev.deviceId, id, true, null)
                }
            } catch (e: Throwable) {
                Log.d(TAG, "Notification dismiss sync failed: ${e.message}")
            }
        }
    }

    fun sendMediaControl(action: FfiMediaAction) {
        val h = handle ?: return
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.sendMediaControl(dev.deviceId, action)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Media control failed", e)
            }
        }
    }

    fun ringPairedDevices(active: Boolean) {
        val h = handle ?: return
        ioExecutor.execute {
            try {
                for (dev in h.pairedDevices()) {
                    h.ringDevice(dev.deviceId, active)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Ring request failed", e)
            }
        }
    }

    fun refreshLocalApps(context: Context): List<FfiAppEntry> {
        val apps = AppCatalog.listLaunchableApps(context)
        try {
            handle?.setLocalApps(apps)
        } catch (_: Throwable) {}
        return apps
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

    fun sendDropItems(
        context: Context,
        uris: List<Uri>,
        fallbackText: String?,
        onDone: (String) -> Unit,
    ) {
        val h = handle ?: run {
            onDone("Start SmartShare service first")
            return
        }
        val appContext = context.applicationContext
        ioExecutor.execute {
            var summary = "Nothing dropped to send"
            try {
                if (uris.isNotEmpty()) {
                    val staged = stageUrisToCache(appContext, uris)
                    if (staged.isNotEmpty()) {
                        val paths = staged.map { it.absolutePath }
                        for (dev in h.pairedDevices()) {
                            h.sendPaths(dev.deviceId, paths)
                        }
                        staged.forEach { it.delete() }
                        summary = "Sent ${paths.size} dropped item(s) to PC (auto-copied)"
                    } else if (!fallbackText.isNullOrBlank()) {
                        for (dev in h.pairedDevices()) {
                            h.sendClipboardText(dev.deviceId, fallbackText)
                        }
                        summary = "Sent text snippet to PC"
                    } else {
                        summary = "App blocked direct drag URI — use Share → SmartShare or Copy Image"
                    }
                } else if (!fallbackText.isNullOrBlank()) {
                    for (dev in h.pairedDevices()) {
                        h.sendClipboardText(dev.deviceId, fallbackText)
                    }
                    summary = "Sent dropped snippet to PC"
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Drop send failed", e)
                summary = "Drop failed: ${e.message}"
            } finally {
                onDone(summary)
            }
        }
    }

    private fun dispatchMedia(context: Context, action: FfiMediaAction) {
        val am = context.getSystemService(AudioManager::class.java)
        val shellCmd = when (action) {
            FfiMediaAction.PLAY_PAUSE -> "play-pause"
            FfiMediaAction.NEXT -> "next"
            FfiMediaAction.PREVIOUS -> "previous"
            FfiMediaAction.STOP -> "stop"
            else -> null
        }
        if (shellCmd != null && ClipboardBridge.isShizukuAvailable()) {
            if (ShizukuStreamer.dispatchMediaViaShell(context, shellCmd)) {
                return
            }
        }
        am ?: return
        when (action) {
            FfiMediaAction.PLAY_PAUSE -> sendKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            FfiMediaAction.NEXT -> sendKey(am, KeyEvent.KEYCODE_MEDIA_NEXT)
            FfiMediaAction.PREVIOUS -> sendKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            FfiMediaAction.STOP -> sendKey(am, KeyEvent.KEYCODE_MEDIA_STOP)
            FfiMediaAction.VOLUME_UP -> am.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            FfiMediaAction.VOLUME_DOWN -> am.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            FfiMediaAction.MUTE -> am.adjustVolume(AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun sendKey(am: AudioManager, keyCode: Int) {
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun handleRing(context: Context, active: Boolean) {
        mainHandler.post {
            if (!active) {
                activeRingtone?.stop()
                activeRingtone = null
                return@post
            }
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            activeRingtone?.stop()
            activeRingtone = RingtoneManager.getRingtone(context, uri)?.also { it.play() }
            val vib = context.getSystemService(Vibrator::class.java)
            vib?.vibrate(VibrationEffect.createOneShot(800, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun ensureRxChannel(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            RX_CHANNEL_ID,
            "Received Files",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        mgr.createNotificationChannel(channel)
    }

    private fun publishToPublicDownloads(
        context: Context,
        relPath: String,
        stagedFile: File,
    ): Pair<Uri?, String> {
        val displayName = File(relPath).name.ifBlank { stagedFile.name }
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
        val subDir = File(relPath).parent?.replace('\\', '/')?.trim('/')
        val publicRelDir = if (subDir.isNullOrBlank()) {
            "${Environment.DIRECTORY_DOWNLOADS}/SmartShare"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/SmartShare/$subDir"
        }

        var insertedUri: Uri? = null
        return try {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, publicRelDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            insertedUri = resolver.insert(collection, values)
                ?: return null to mime

            resolver.openOutputStream(insertedUri)?.use { out ->
                stagedFile.inputStream().use { input -> input.copyTo(out) }
            } ?: run {
                resolver.delete(insertedUri, null, null)
                return null to mime
            }

            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(insertedUri, done, null, null)

            // Index media files in Gallery via MediaScanner on the resolved public path.
            resolver.query(
                insertedUri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val dataPath = cursor.getString(0)
                    if (!dataPath.isNullOrBlank()) {
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(dataPath),
                            arrayOf(mime),
                            null,
                        )
                    }
                }
            }
            stagedFile.delete()
            Log.i(TAG, "Published received file to $publicRelDir/$displayName")
            insertedUri to mime
        } catch (e: Throwable) {
            Log.w(TAG, "MediaStore publish failed, keeping app-private copy: ${e.message}")
            insertedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            null to mime
        }
    }

    private fun postFileNotification(
        context: Context,
        relPath: String,
        file: File,
        publicUri: Uri?,
        mime: String,
    ) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        val contentUri = publicUri ?: try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: Throwable) {
            null
        }
        val builder = Notification.Builder(context, RX_CHANNEL_ID)
            .setContentTitle("Saved to Downloads/SmartShare")
            .setContentText(relPath)
            .setSmallIcon(R.drawable.ic_stat_smartshare)
            .setAutoCancel(true)

        if (contentUri != null) {
            val openIntent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(contentUri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val pi = PendingIntent.getActivity(
                context,
                relPath.hashCode(),
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.setContentIntent(pi)
        }
        mgr.notify(relPath.hashCode(), builder.build())
    }

    private fun stageUrisToCache(context: Context, uris: List<Uri>): List<File> {
        val outDir = File(context.cacheDir, "outgoing").apply { mkdirs() }
        val result = mutableListOf<File>()
        for ((idx, uri) in uris.withIndex()) {
            val name = resolveDisplayName(context, uri) ?: "shared-$idx.bin"
            val safeName = name.replace('/', '_').replace("..", "_")
            val dest = File(outDir, safeName)
            var wrote = false
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                    wrote = dest.length() > 0L
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Direct ContentResolver read failed for $uri: ${e.message}")
            }
            if (!wrote && ClipboardBridge.isShizukuAvailable()) {
                val shellBytes = ShizukuStreamer.readUriBytesViaShell(context, uri.toString())
                if (shellBytes != null && shellBytes.isNotEmpty()) {
                    dest.writeBytes(shellBytes)
                    wrote = true
                }
            }
            if (wrote) {
                result.add(dest)
            } else {
                dest.delete()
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
