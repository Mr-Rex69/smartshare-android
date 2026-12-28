package org.smartshare.android

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.lang.ref.WeakReference
import java.util.Collections

/**
 * Forwards phone notifications (SMS, 2FA OTPs, messaging alerts) to paired Linux devices,
 * filters noisy ongoing/media playback updates, and syncs notification dismissals both ways.
 */
class SmartShareNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        instanceRef = WeakReference(this)
    }

    override fun onDestroy() {
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        if (sbn.isOngoing) return

        val notif = sbn.notification
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (notif.category == Notification.CATEGORY_TRANSPORT ||
            notif.category == Notification.CATEGORY_PROGRESS ||
            notif.category == Notification.CATEGORY_SERVICE
        ) {
            return
        }
        val extras = notif.extras
        if (extras.containsKey("android.mediaSession")) return
        if (sbn.packageName == "android" && sbn.tag?.contains("AlertWindowNotification") == true) {
            return
        }

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && body.isBlank()) return

        val appName = try {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            sbn.packageName
        }

        val canReply = notif.actions?.any { action ->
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

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        if (locallyDismissingKeys.remove(sbn.key)) return
        SmartShareCoreBridge.sendNotificationDismissed(sbn.key)
    }

    companion object {
        @Volatile
        private var instanceRef: WeakReference<SmartShareNotificationListener>? = null
        private val locallyDismissingKeys: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf())

        fun dismissFromRemote(key: String) {
            val svc = instanceRef?.get() ?: return
            locallyDismissingKeys.add(key)
            try {
                svc.cancelNotification(key)
            } catch (_: Throwable) {
                locallyDismissingKeys.remove(key)
            }
        }
    }
}
