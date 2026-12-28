package org.smartshare.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder

/**
 * Foreground service keeping SmartShare's local QUIC/mDNS session alive
 * and handling incoming files & clipboard sync seamlessly.
 */
class SmartShareService : Service() {
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseWifiLocks()
            DropOverlayController.stop(applicationContext)
            SmartShareCoreBridge.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SmartShare active")
            .setContentText("Connected over local network for files & Universal Clipboard")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
        acquireWifiLocks()
        SmartShareCoreBridge.start(applicationContext)
        DropOverlayController.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        releaseWifiLocks()
        DropOverlayController.stop(applicationContext)
        super.onDestroy()
    }

    private fun acquireWifiLocks() {
        val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
        try {
            if (wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "smartshare:quic").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Throwable) {}
        try {
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("smartshare:mdns").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (_: Throwable) {}
    }

    private fun releaseWifiLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {}
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Throwable) {}
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SmartShare Background Service",
            NotificationManager.IMPORTANCE_LOW,
        )
        mgr.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "smartshare_daemon"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "org.smartshare.android.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SmartShareService::class.java))
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, SmartShareService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
