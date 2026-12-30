package com.spike.lockschedule.lockscreen

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Counts active non-ongoing lock-screen notifications from other apps ONLY.
 * NEVER reads notification titles, body text, or extras.
 */
class LockNotifObserverService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        recountAndNotify()
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        recountAndNotify()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        recountAndNotify()
    }

    private fun recountAndNotify() {
        runCatching {
            val active = activeNotifications ?: return
            val count = active.count { sbn ->
                if (sbn.packageName == packageName) return@count false
                val notif = sbn.notification ?: return@count false
                val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
                val isGroupSummary = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0
                val isSecret = notif.visibility == Notification.VISIBILITY_SECRET
                !isOngoing && !isGroupSummary && !isSecret
            }
            otherNotifCount = count
            LockOverlayAccessibilityService.activeInstance?.onExternalNotificationsChanged(count)
        }
    }

    companion object {
        @Volatile
        private var instance: LockNotifObserverService? = null

        @Volatile
        var otherNotifCount: Int = 0
            private set

        fun isRunning(): Boolean = instance != null

        fun isPermissionGranted(context: Context): Boolean {
            val expected = ComponentName(context, LockNotifObserverService::class.java).flattenToString()
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            return flat.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
