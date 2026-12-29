package com.spike.lockschedule.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.spike.lockschedule.data.ScheduleRepository

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val repo = ScheduleRepository(context)
        val prefs = repo.prefs
        val todayStr = repo.todayKey()
        val intentDate = intent.getStringExtra(EXTRA_TARGET_DATE)

        // Guard against stale notifications left over from a previous day
        if (intentDate != null && intentDate != todayStr) {
            prefs.notifPage = 0
            LockNotificationManager.refresh(context)
            notifyUi(context)
            return
        }

        when (action) {
            ACTION_COMPLETE_ITEM -> {
                val now = System.currentTimeMillis()
                // Cooldown prevents accidental double-tap on collapsed bar completing next item
                if (now - prefs.lastCollapsedCompleteAt < COLLAPSED_COOLDOWN_MS) {
                    return
                }
                val key = intent.getStringExtra(EXTRA_ITEM_KEY) ?: return
                prefs.lastCollapsedCompleteAt = now
                repo.completeItem(key)
            }
            ACTION_TOGGLE_ITEM -> {
                val key = intent.getStringExtra(EXTRA_ITEM_KEY) ?: return
                repo.toggleItem(key)
            }
            ACTION_ENABLE_PRIVACY -> {
                prefs.privacyMode = true
            }
            ACTION_PREV_PAGE -> {
                if (prefs.notifPage > 0) {
                    prefs.notifPage -= 1
                }
            }
            ACTION_NEXT_PAGE -> {
                prefs.notifPage += 1
            }
            else -> return
        }

        LockNotificationManager.refresh(context)
        notifyUi(context)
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
        const val ACTION_ENABLE_PRIVACY = "com.spike.lockschedule.ACTION_ENABLE_PRIVACY"
        const val ACTION_PREV_PAGE = "com.spike.lockschedule.ACTION_PREV_PAGE"
        const val ACTION_NEXT_PAGE = "com.spike.lockschedule.ACTION_NEXT_PAGE"
        const val ACTION_DATA_CHANGED = "com.spike.lockschedule.ACTION_DATA_CHANGED"
        const val EXTRA_ITEM_KEY = "extra_item_key"
        const val EXTRA_TARGET_DATE = "extra_target_date"
        private const val COLLAPSED_COOLDOWN_MS = 600L
    }
}
