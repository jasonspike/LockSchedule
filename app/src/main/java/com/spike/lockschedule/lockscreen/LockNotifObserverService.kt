package com.spike.lockschedule.lockscreen

import android.app.Notification
import android.app.NotificationManager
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

    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) {
        recountAndNotify()
    }

    private fun recountAndNotify() {
        runCatching {
            val active = activeNotifications ?: return
            val rankingMap = currentRanking
            val ranking = Ranking()
            val count = active.count { sbn ->
                if (sbn.packageName == packageName ||
                    sbn.packageName == "android" ||
                    sbn.packageName == "com.android.systemui"
                ) {
                    return@count false
                }
                val notif = sbn.notification ?: return@count false
                val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
                val isForeground = (notif.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
                val isGroupSummary = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0
                val isSecret = notif.visibility == Notification.VISIBILITY_SECRET
                val isSystemOrService = notif.category == Notification.CATEGORY_SYSTEM ||
                    notif.category == Notification.CATEGORY_SERVICE
                if (isOngoing || isForeground || isGroupSummary || isSecret || isSystemOrService) {
                    return@count false
                }
                if (rankingMap?.getRanking(sbn.key, ranking) == true) {
                    if (ranking.isAmbient ||
                        ranking.importance < NotificationManager.IMPORTANCE_DEFAULT ||
                        ranking.lockscreenVisibilityOverride == Notification.VISIBILITY_SECRET
                    ) {
                        return@count false
                    }
                }
                true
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
