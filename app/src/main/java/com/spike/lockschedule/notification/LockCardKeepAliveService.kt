package com.spike.lockschedule.notification

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Lightweight single-ID foreground service attached directly to [LockNotificationManager.NOTIFICATION_ID].
 * Creates NO extra notification and requires NO AccessibilityService or NotificationListener permission.
 * Uses [DisplayManager.DisplayListener] (Binder path that bypasses OEM BroadcastQueue skipping such as
 * ColorOS `oplus skip sp`) plus a broadcast fallback to silently refresh the existing schedule card
 * notification so Android 15/16 & ColorOS `KeyguardCoordinator` keeps the card visible across app
 * switches and re-locks.
 */
class LockCardKeepAliveService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false
    private var displayListenerRegistered = false
    private var lastDisplayState = Display.STATE_UNKNOWN
    private var lastRefreshAtMs = 0L
    private var refreshedWhileLocked = false
    private var pendingDelayedRefresh: Runnable? = null

    internal var refreshCountForTest = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                handleDisplayStateChanged(currentDisplayState())
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastRefreshAtMs >= SCREEN_OFF_DEBOUNCE_MS) {
                        val lockedNow = isKeyguardLocked()
                        refreshIfNeeded(reason = "broadcast_screen_off")
                        refreshedWhileLocked = lockedNow
                    }
                    if (pendingDelayedRefresh == null) {
                        schedulePostLockConfirm(POST_LOCK_CONFIRM_DELAY_MS, allowTimeoutRetry = true)
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    val now = SystemClock.elapsedRealtime()
                    if (isKeyguardLocked() && (!refreshedWhileLocked || now - lastRefreshAtMs >= SCREEN_ON_DEBOUNCE_MS)) {
                        refreshIfNeeded(reason = "broadcast_screen_on_locked")
                        refreshedWhileLocked = true
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    cancelPendingDelayedRefresh()
                    refreshedWhileLocked = false
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!promoteForegroundOrStop()) return
        registerDisplayListener()
        registerScreenReceiver()
        isRunning = true
        Log.i(TAG, "started displayState=$lastDisplayState displayListener=$displayListenerRegistered")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!promoteForegroundOrStop()) {
            return START_NOT_STICKY
        }
        if (!displayListenerRegistered) {
            registerDisplayListener()
        }
        if (!receiverRegistered) {
            registerScreenReceiver()
        }
        isRunning = true
        Log.i(TAG, "started displayState=$lastDisplayState displayListener=$displayListenerRegistered")
        return START_STICKY
    }

    override fun onDestroy() {
        cancelPendingDelayedRefresh()
        unregisterDisplayListener()
        unregisterScreenReceiver()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    internal fun handleDisplayStateChanged(newState: Int) {
        if (newState == Display.STATE_UNKNOWN || newState == lastDisplayState) return
        val wasOn = lastDisplayState == Display.STATE_ON
        val isOn = newState == Display.STATE_ON
        lastDisplayState = newState

        if (wasOn && !isOn) {
            cancelPendingDelayedRefresh()
            val lockedNow = isKeyguardLocked()
            refreshIfNeeded(reason = "display_off_$newState")
            refreshedWhileLocked = lockedNow
            schedulePostLockConfirm(POST_LOCK_CONFIRM_DELAY_MS, allowTimeoutRetry = true)
        } else if (!wasOn && isOn) {
            cancelPendingDelayedRefresh()
            if (isKeyguardLocked()) {
                val now = SystemClock.elapsedRealtime()
                if (!refreshedWhileLocked || now - lastRefreshAtMs >= SCREEN_ON_DEBOUNCE_MS) {
                    refreshIfNeeded(reason = "display_on_locked")
                    refreshedWhileLocked = true
                }
            } else {
                refreshedWhileLocked = false
            }
        }
    }

    private fun schedulePostLockConfirm(delayMs: Long, allowTimeoutRetry: Boolean) {
        cancelPendingDelayedRefresh()
        val task = Runnable {
            pendingDelayedRefresh = null
            if (currentDisplayState() == Display.STATE_ON) return@Runnable
            if (isKeyguardLocked()) {
                refreshIfNeeded(reason = "post_lock_confirm")
                refreshedWhileLocked = true
            } else if (allowTimeoutRetry) {
                schedulePostLockConfirm(TIMEOUT_LOCK_CONFIRM_DELAY_MS, allowTimeoutRetry = false)
            }
        }
        pendingDelayedRefresh = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelPendingDelayedRefresh() {
        pendingDelayedRefresh?.let { mainHandler.removeCallbacks(it) }
        pendingDelayedRefresh = null
    }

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

    private fun refreshIfNeeded(reason: String) {
        val notif = LockNotificationManager.buildNotification(this)
        if (notif == null) {
            stopSelfCleanly()
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(LockNotificationManager.NOTIFICATION_ID, notif)
            lastRefreshAtMs = SystemClock.elapsedRealtime()
            refreshCountForTest++
            Log.i(TAG, "refresh reason=$reason locked=${isKeyguardLocked()} state=${currentDisplayState()}")
        } catch (_: SecurityException) {
            stopSelfCleanly()
        }
    }

    private fun stopSelfCleanly() {
        cancelPendingDelayedRefresh()
        unregisterDisplayListener()
        unregisterScreenReceiver()
        isRunning = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        LockNotificationManager.cancel(this)
        stopSelf()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        lastDisplayState = currentDisplayState()
        displayListenerRegistered = runCatching {
            dm.registerDisplayListener(displayListener, mainHandler)
            true
        }.getOrDefault(false)
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        runCatching { dm?.unregisterDisplayListener(displayListener) }
        displayListenerRegistered = false
    }

    private fun registerScreenReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
    }

    private fun unregisterScreenReceiver() {
        if (!receiverRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
        receiverRegistered = false
    }

    private fun currentDisplayState(): Int {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return Display.STATE_UNKNOWN
        return dm.getDisplay(Display.DEFAULT_DISPLAY)?.state ?: Display.STATE_UNKNOWN
    }

    private fun isKeyguardLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked == true
    }

    companion object {
        private const val TAG = "LockCardKeepAlive"
        private const val SCREEN_OFF_DEBOUNCE_MS = 500L
        private const val SCREEN_ON_DEBOUNCE_MS = 1_500L
        private const val POST_LOCK_CONFIRM_DELAY_MS = 650L
        private const val TIMEOUT_LOCK_CONFIRM_DELAY_MS = 5_500L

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
