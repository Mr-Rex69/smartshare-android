package org.smartshare.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Foreground service keeping SmartShare's local QUIC/mDNS session alive
 * and handling incoming files & clipboard sync seamlessly.
 */
class SmartShareService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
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
        SmartShareCoreBridge.start(applicationContext)
        DropOverlayController.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        DropOverlayController.stop(applicationContext)
        super.onDestroy()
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
