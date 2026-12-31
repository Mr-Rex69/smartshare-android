package org.smartshare.android

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import uniffi.smartshare_core.FfiCallState
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Forwards phone notifications (SMS, 2FA OTPs, messaging alerts) and call state events
 * to paired Linux devices, filters noisy ongoing/media playback updates, and syncs dismissals.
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

        val notif = sbn.notification
        val extras = notif.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

        if (isCallNotification(sbn, notif)) {
            handleCallNotification(sbn, notif, title, body)
            return
        }

        if (sbn.isOngoing) return
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (notif.category == Notification.CATEGORY_TRANSPORT ||
            notif.category == Notification.CATEGORY_PROGRESS ||
            notif.category == Notification.CATEGORY_SERVICE
        ) {
            return
        }
        if (extras.containsKey("android.mediaSession")) return
        if (sbn.packageName == "android" && sbn.tag?.contains("AlertWindowNotification") == true) {
            return
        }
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
            packageName = sbn.packageName,
            appName = appName,
            title = title,
            body = body,
            canReply = canReply,
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName) return
        activeCalls.remove(sbn.key)?.let { info ->
            if (activeCalls.isEmpty()) {
                SmartShareCoreBridge.sendCallEvent(
                    state = FfiCallState.ENDED,
                    callerName = info.callerName,
                    callerNumber = info.callerNumber,
                )
            }
            return
        }
        if (locallyDismissingKeys.remove(sbn.key)) return
        SmartShareCoreBridge.sendNotificationDismissed(sbn.key)
    }

    private fun isCallNotification(sbn: StatusBarNotification, notif: Notification): Boolean {
        if (notif.category == Notification.CATEGORY_CALL) return true
        val template = notif.extras?.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        if (template == Notification.CallStyle::class.java.name) return true
        return sbn.packageName in CALL_PACKAGES &&
            notif.actions?.any { a ->
                val label = a.title?.toString()?.lowercase().orEmpty()
                label.contains("answer") || label.contains("accept") ||
                    label.contains("decline") || label.contains("hang up") ||
                    label.contains("end call") || label.contains("reject")
            } == true
    }

    @Suppress("DEPRECATION")
    private fun extractPendingIntent(notif: Notification, key: String): PendingIntent? {
        val extras = notif.extras ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(key, PendingIntent::class.java)
        } else {
            extras.getParcelable(key) as? PendingIntent
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCallerPersonName(notif: Notification): String? {
        val extras = notif.extras ?: return null
        val person = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)
        } else {
            extras.getParcelable(Notification.EXTRA_CALL_PERSON) as? Person
        }
        return person?.name?.toString()?.takeIf { it.isNotBlank() }
    }

    private fun handleCallNotification(
        sbn: StatusBarNotification,
        notif: Notification,
        title: String,
        body: String,
    ) {
        // Android 12+ CallStyle notifications store PendingIntents in extras rather than always in actions.
        var answerPi: PendingIntent? = extractPendingIntent(notif, "android.answerIntent")
        var declinePi: PendingIntent? = extractPendingIntent(notif, "android.declineIntent")
        var endPi: PendingIntent? = extractPendingIntent(notif, "android.hangUpIntent")
        var mutePi: PendingIntent? = null

        for (action in notif.actions.orEmpty()) {
            val label = action.title?.toString()?.lowercase().orEmpty()
            val pi = action.actionIntent ?: continue
            when {
                answerPi == null && (label.contains("answer") || label.contains("accept") || label.contains("pick up")) -> answerPi = pi
                declinePi == null && (label.contains("decline") || label.contains("reject") || label.contains("ignore")) -> declinePi = pi
                endPi == null && (label.contains("hang up") || label.contains("end") || label.contains("disconnect")) -> endPi = pi
                mutePi == null && label.contains("mute") -> mutePi = pi
            }
        }

        val callType = notif.extras?.getInt("android.callType", 0) ?: 0
        val state = if (answerPi != null || declinePi != null || callType == Notification.CallStyle.CALL_TYPE_INCOMING) {
            FfiCallState.RINGING
        } else {
            FfiCallState.ACTIVE
        }
        val callerName = title.ifBlank { extractCallerPersonName(notif) ?: "Incoming call" }
        val callerNumber = body.ifBlank { "" }
        Log.i(
            "SmartShareCall",
            "call notif pkg=${sbn.packageName} state=$state callType=$callType answer=${answerPi != null} decline=${declinePi != null} end=${endPi != null} mute=${mutePi != null} actions=${notif.actions?.map { it.title?.toString() }}",
        )
        val info = ActiveCallInfo(
            callerName = callerName,
            callerNumber = callerNumber,
            state = state,
            answerPi = answerPi,
            declinePi = declinePi,
            endPi = endPi,
            mutePi = mutePi,
        )
        val prev = activeCalls.put(sbn.key, info)
        if (prev == null || prev.state != state || prev.callerName != callerName || prev.callerNumber != callerNumber) {
            SmartShareCoreBridge.sendCallEvent(state, callerName, callerNumber)
        }
    }

    private data class ActiveCallInfo(
        val callerName: String,
        val callerNumber: String,
        val state: FfiCallState,
        val answerPi: PendingIntent?,
        val declinePi: PendingIntent?,
        val endPi: PendingIntent?,
        val mutePi: PendingIntent?,
    )

    companion object {
        private val CALL_PACKAGES = setOf(
            "com.samsung.android.incallui",
            "com.android.server.telecom",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
        )

        @Volatile
        private var instanceRef: WeakReference<SmartShareNotificationListener>? = null
        private val locallyDismissingKeys: MutableSet<String> =
            Collections.synchronizedSet(mutableSetOf())
        private val activeCalls = ConcurrentHashMap<String, ActiveCallInfo>()

        fun dismissFromRemote(key: String) {
            val svc = instanceRef?.get() ?: return
            locallyDismissingKeys.add(key)
            try {
                svc.cancelNotification(key)
            } catch (_: Throwable) {
                locallyDismissingKeys.remove(key)
            }
        }

        fun invokeCallAction(action: String): Boolean {
            val info = activeCalls.values.firstOrNull() ?: run {
                Log.w("SmartShareCall", "invokeCallAction($action): no active call notification")
                return false
            }
            val pi = when (action) {
                "answer" -> info.answerPi
                "decline" -> info.declinePi ?: info.endPi
                "end" -> info.endPi ?: info.declinePi
                "mute" -> info.mutePi
                else -> null
            } ?: run {
                Log.w("SmartShareCall", "invokeCallAction($action): PendingIntent missing")
                return false
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val opts = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(
                            ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                        )
                        .toBundle()
                    pi.send(null, 0, null, null, null, null, opts)
                } else {
                    pi.send()
                }
                Log.i("SmartShareCall", "invokeCallAction($action): PendingIntent sent")
                true
            } catch (e: Throwable) {
                Log.w("SmartShareCall", "invokeCallAction($action) failed", e)
                false
            }
        }
    }
}
