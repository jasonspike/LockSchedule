package com.spike.lockschedule.lockscreen

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.notification.LockCardKeepAliveService
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.widget.ScheduleWidgetProvider

object LockDisplayCoordinator {

    enum class BannerState {
        HIDDEN,
        NEEDS_NOTIFICATION_PERMISSION,
        LOCK_NOTIF_TIP
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    fun hasVisibleLockContent(
        totalItems: Int,
        remainingItems: Int,
        autoHideWhenAllDone: Boolean
    ): Boolean {
        return totalItems > 0 && (!autoHideWhenAllDone || remainingItems > 0)
    }

    fun shouldRequestNotificationPermissionOnLaunch(
        masterEnabled: Boolean,
        sdkInt: Int,
        tiramisuSdkInt: Int,
        hasNotificationPermission: Boolean
    ): Boolean {
        return masterEnabled && sdkInt >= tiramisuSdkInt && !hasNotificationPermission
    }

    fun resolveBannerState(
        masterEnabled: Boolean,
        needsNotificationPermission: Boolean,
        tipDismissed: Boolean
    ): BannerState {
        if (!masterEnabled) return BannerState.HIDDEN
        return when {
            needsNotificationPermission -> BannerState.NEEDS_NOTIFICATION_PERMISSION
            !tipDismissed -> BannerState.LOCK_NOTIF_TIP
            else -> BannerState.HIDDEN
        }
    }

    fun isMasterEnabled(context: Context): Boolean {
        return PrefsStore(context).lockCardEnabled
    }

    fun setMasterEnabled(context: Context, enabled: Boolean) {
        val appCtx = context.applicationContext
        PrefsStore(appCtx).lockCardEnabled = enabled
        if (enabled) {
            sync(appCtx, forceRepost = true, allowStartForeground = true)
        } else {
            revokeAll(appCtx)
        }
    }

    fun revokeAll(context: Context) {
        val appCtx = context.applicationContext
        runOnMain {
            LockCardKeepAliveService.syncState(appCtx, allowStartForeground = false)
            LockNotificationManager.cancel(appCtx)
            ScheduleWidgetProvider.refreshAll(appCtx)
        }
    }

    fun sync(
        context: Context,
        forceRepost: Boolean = false,
        allowStartForeground: Boolean = false
    ) {
        val appCtx = context.applicationContext
        val action = Runnable {
            val prefs = PrefsStore(appCtx)
            if (!prefs.lockCardEnabled) {
                LockCardKeepAliveService.syncState(appCtx, allowStartForeground = false)
                LockNotificationManager.cancel(appCtx)
            } else {
                LockNotificationManager.refresh(appCtx, forceRepost = forceRepost)
                LockCardKeepAliveService.syncState(appCtx, allowStartForeground = allowStartForeground)
            }
            ScheduleWidgetProvider.refreshAll(appCtx)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
