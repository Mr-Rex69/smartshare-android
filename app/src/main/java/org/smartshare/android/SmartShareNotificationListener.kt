package org.smartshare.android

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Forwards phone notifications (SMS, 2FA OTPs, messaging alerts) to paired Linux devices.
 */
class SmartShareNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        if (sbn.isOngoing) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && body.isBlank()) return

        val appName = try {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            sbn.packageName
        }

        val canReply = sbn.notification.actions?.any { action ->
            action.remoteInputs?.isNotEmpty() == true
        } == true

        SmartShareCoreBridge.sendNotification(
            id = sbn.key,
            appName = appName,
            title = title,
            body = body,
            canReply = canReply,
        )
    }
}
