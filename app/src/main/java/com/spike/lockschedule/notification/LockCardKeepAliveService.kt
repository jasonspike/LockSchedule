package com.spike.lockschedule.notification

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Lightweight single-ID foreground service attached directly to [LockNotificationManager.NOTIFICATION_ID].
 * Creates NO extra notification and requires NO AccessibilityService or NotificationListener permission.
 * Its sole purpose is to silently refresh the existing schedule card notification on ACTION_SCREEN_OFF
 * (and ACTION_SCREEN_ON while locked) so Android 15/16 & ColorOS OriginalUnseenKeyguardCoordinator
 * keeps the card visible across app switches and re-locks.
 */
class LockCardKeepAliveService : Service() {

    private var receiverRegistered = false
    private var lastRefreshAtMs = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> refreshIfNeeded()
                Intent.ACTION_SCREEN_ON -> {
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    val now = SystemClock.elapsedRealtime()
                    if (km?.isKeyguardLocked == true && now - lastRefreshAtMs >= SCREEN_ON_DEBOUNCE_MS) {
                        refreshIfNeeded()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!promoteForegroundOrStop()) return
        registerScreenReceiver()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!promoteForegroundOrStop()) {
            return START_NOT_STICKY
        }
        if (!receiverRegistered) {
            registerScreenReceiver()
        }
        isRunning = true
        return START_STICKY
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteForegroundOrStop(): Boolean {
        LockNotificationManager.ensureChannel(this)
        val notif = LockNotificationManager.buildNotification(this)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        val toPost = notif ?: LockNotificationManager.buildTransientForegroundNotification(this)
        val started = runCatching {
            ServiceCompat.startForeground(this, LockNotificationManager.NOTIFICATION_ID, toPost, fgsType)
            true
        }.getOrDefault(false)

        if (!started || notif == null) {
            stopSelfCleanly()
            return false
        }
        lastRefreshAtMs = SystemClock.elapsedRealtime()
        return true
    }

    private fun refreshIfNeeded() {
        val notif = LockNotificationManager.buildNotification(this)
        if (notif == null) {
            stopSelfCleanly()
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(LockNotificationManager.NOTIFICATION_ID, notif)
            lastRefreshAtMs = SystemClock.elapsedRealtime()
        } catch (_: SecurityException) {
            stopSelfCleanly()
        }
    }

    private fun stopSelfCleanly() {
        isRunning = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        LockNotificationManager.cancel(this)
        stopSelf()
    }

    private fun registerScreenReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
    }

    companion object {
        private const val SCREEN_ON_DEBOUNCE_MS = 1_500L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun syncState(context: Context, allowStartForeground: Boolean) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, LockCardKeepAliveService::class.java)
            if (LockNotificationManager.shouldKeepAlive(appCtx)) {
                if (!isRunning && allowStartForeground) {
                    runCatching { ContextCompat.startForegroundService(appCtx, intent) }
                }
            } else {
                runCatching { appCtx.stopService(intent) }
            }
        }
    }
}
