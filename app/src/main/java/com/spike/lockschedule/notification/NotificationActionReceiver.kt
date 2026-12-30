package com.spike.lockschedule.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.lockscreen.LockDisplayCoordinator
import com.spike.lockschedule.sync.SyncScheduler

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val repo = ScheduleRepository(context)
        val prefs = repo.prefs
        val todayStr = repo.todayKey()
        val intentDate = intent.getStringExtra(EXTRA_TARGET_DATE)

        if (action == ACTION_SYNC_NOW) {
            // Never perform HTTP inside BroadcastReceiver; schedule immediate JobScheduler sync.
            SyncScheduler.schedulePendingUpload(context, delayMs = 0L)
            return
        }

        val isWidgetToggle = action == ACTION_WIDGET_TOGGLE_ITEM
        if (!isWidgetToggle && !prefs.lockCardEnabled) {
            LockDisplayCoordinator.revokeAll(context)
            return
        }

        // Guard against stale notifications/widgets left over from a previous day.
        if (intentDate != null && intentDate != todayStr) {
            prefs.notifPage = 0
            LockDisplayCoordinator.sync(context)
            notifyUi(context)
            return
        }

        var mutated = false
        when (action) {
            ACTION_COMPLETE_ITEM -> {
                val now = System.currentTimeMillis()
                if (now - prefs.lastCollapsedCompleteAt < COLLAPSED_COOLDOWN_MS) {
                    return
                }
                val key = intent.getStringExtra(EXTRA_ITEM_KEY) ?: return
                prefs.lastCollapsedCompleteAt = now
                repo.completeItemByKey(key, todayStr)
                mutated = true
            }
            ACTION_TOGGLE_ITEM, ACTION_WIDGET_TOGGLE_ITEM -> {
                val key = intent.getStringExtra(EXTRA_ITEM_KEY) ?: return
                val item = repo.loadTodayItems().firstOrNull { it.key == key }
                if (item != null) {
                    repo.toggleItem(item)
                } else {
                    repo.db.toggleCompletion(key, todayStr)
                }
                mutated = true
            }
            ACTION_ENABLE_PRIVACY -> {
                prefs.privacyMode = true
            }
            ACTION_PREV_PAGE -> {
                if (prefs.notifPage > 0) prefs.notifPage -= 1
            }
            ACTION_NEXT_PAGE -> {
                prefs.notifPage += 1
            }
            else -> return
        }

        LockDisplayCoordinator.sync(context)
        notifyUi(context)

        if (mutated) {
            SyncScheduler.schedulePendingUpload(context)
        }
    }

    private fun notifyUi(context: Context) {
        val notifyUi = Intent(ACTION_DATA_CHANGED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(notifyUi)
    }

    companion object {
        const val ACTION_COMPLETE_ITEM = "com.spike.lockschedule.ACTION_COMPLETE_ITEM"
        const val ACTION_TOGGLE_ITEM = "com.spike.lockschedule.ACTION_TOGGLE_ITEM"
        const val ACTION_WIDGET_TOGGLE_ITEM = "com.spike.lockschedule.ACTION_WIDGET_TOGGLE_ITEM"
        const val ACTION_ENABLE_PRIVACY = "com.spike.lockschedule.ACTION_ENABLE_PRIVACY"
        const val ACTION_PREV_PAGE = "com.spike.lockschedule.ACTION_PREV_PAGE"
        const val ACTION_NEXT_PAGE = "com.spike.lockschedule.ACTION_NEXT_PAGE"
        const val ACTION_SYNC_NOW = "com.spike.lockschedule.ACTION_SYNC_NOW"
        const val ACTION_DATA_CHANGED = "com.spike.lockschedule.ACTION_DATA_CHANGED"
        const val EXTRA_ITEM_KEY = "extra_item_key"
        const val EXTRA_TARGET_DATE = "extra_target_date"
        private const val COLLAPSED_COOLDOWN_MS = 600L
    }
}
