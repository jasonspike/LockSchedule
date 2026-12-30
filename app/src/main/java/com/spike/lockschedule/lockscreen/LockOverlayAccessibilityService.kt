package com.spike.lockschedule.lockscreen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.ui.MainActivity

class LockOverlayAccessibilityService : AccessibilityService() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var cardBinder: LockCardBinder? = null
    private var dismissedForCurrentLock = false
    private var suppressedByTransientUi = false
    private var isPreviewMode = false
    private var userExpandedOverride: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())
    private var systemReceiverRegistered = false
    private var internalReceiverRegistered = false
    private var pendingReconcileRunnable: Runnable? = null
    private var previewTimeoutRunnable: Runnable? = null
    private var watchdogRunning = false

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            runCatching {
                if (overlayView == null || isPreviewMode) {
                    watchdogRunning = false
                    return
                }
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                if (!pm.isInteractive || !km.isKeyguardLocked) {
                    dismissedForCurrentLock = false
                    suppressedByTransientUi = false
                    userExpandedOverride = null
                    hideOverlay(cancelPendingRetry = true)
                    return
                }
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }.onFailure { recordError(it) }
        }
    }

    private val systemScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runCatching {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        suppressedByTransientUi = false
                        reconcile()
                        scheduleWakeRetries(intArrayOf(120, 320))
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        dismissedForCurrentLock = false
                        suppressedByTransientUi = false
                        userExpandedOverride = null
                        hideOverlay(cancelPendingRetry = true)
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        dismissedForCurrentLock = false
                        suppressedByTransientUi = false
                        userExpandedOverride = null
                        hideOverlay(cancelPendingRetry = true)
                    }
                }
            }.onFailure { recordError(it) }
        }
    }

    private val internalDataReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != NotificationActionReceiver.ACTION_DATA_CHANGED) return
            runCatching {
                if (overlayView != null && !isPreviewMode) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    if (!pm.isInteractive || !km.isKeyguardLocked) {
                        hideOverlay(cancelPendingRetry = true)
                    } else {
                        cardBinder?.bind(isPreview = false, compactPill = shouldUseCompactPill())
                        reconcile()
                    }
                } else if (!isPreviewMode) {
                    reconcile()
                }
            }.onFailure { recordError(it) }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            activeInstance = this
            PrefsStore(this).lastLockError = ""
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

            if (!systemReceiverRegistered) {
                val sysFilter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                ContextCompat.registerReceiver(
                    this,
                    systemScreenReceiver,
                    sysFilter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                systemReceiverRegistered = true
            }

            if (!internalReceiverRegistered) {
                ContextCompat.registerReceiver(
                    this,
                    internalDataReceiver,
                    IntentFilter(NotificationActionReceiver.ACTION_DATA_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                internalReceiverRegistered = true
            }

            // Do NOT call startForegroundService from AccessibilityService callback (Android 14/15 restriction)
            LockNotificationManager.refresh(this)
            reconcile()
        }.onFailure { recordError(it) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (isPreviewMode) return

        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

            if (!pm.isInteractive || !km.isKeyguardLocked) {
                dismissedForCurrentLock = false
                suppressedByTransientUi = false
                userExpandedOverride = null
                hideOverlay(cancelPendingRetry = !pm.isInteractive)
                return
            }

            val pkg = event.packageName?.toString()?.lowercase().orEmpty()
            val cls = event.className?.toString()?.lowercase().orEmpty()

            if (pkg == packageName.lowercase() && overlayView != null) {
                return
            }

            val combined = "$pkg $cls"
            if (SUPPRESS_KEYWORDS.any { combined.contains(it) }) {
                suppressedByTransientUi = true
                hideOverlay(cancelPendingRetry = true)
                return
            }

            if (suppressedByTransientUi) {
                val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val inCall = audio.mode == AudioManager.MODE_RINGTONE ||
                    audio.mode == AudioManager.MODE_IN_CALL ||
                    audio.mode == AudioManager.MODE_IN_COMMUNICATION
                if (!inCall && (pkg.contains("systemui") || pkg.contains("keyguard"))) {
                    suppressedByTransientUi = false
                }
            }
            reconcile()
        }.onFailure { recordError(it) }
    }

    override fun onInterrupt() {
        hideOverlay(cancelPendingRetry = true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    fun onExternalNotificationsChanged(@Suppress("UNUSED_PARAMETER") count: Int) {
        handler.post {
            if (overlayView != null && !isPreviewMode) {
                cardBinder?.bind(isPreview = false, compactPill = shouldUseCompactPill())
                runCatching { windowManager?.updateViewLayout(overlayView, buildLayoutParams()) }
            }
        }
    }

    fun showPreview(durationMs: Long = 5000L) {
        runCatching {
            cancelPendingReconcile()
            stopWatchdog()
            previewTimeoutRunnable?.let { handler.removeCallbacks(it) }
            isPreviewMode = true
            userExpandedOverride = true
            showOrUpdateOverlay(preview = true)
            val r = Runnable {
                isPreviewMode = false
                userExpandedOverride = null
                hideOverlay(cancelPendingRetry = true)
                reconcile()
            }
            previewTimeoutRunnable = r
            handler.postDelayed(r, durationMs)
        }.onFailure { recordError(it) }
    }

    fun refreshLayoutPosition() {
        val view = overlayView ?: return
        val wm = windowManager ?: return
        runCatching {
            cardBinder?.bind(isPreview = isPreviewMode, compactPill = shouldUseCompactPill())
            wm.updateViewLayout(view, buildLayoutParams())
        }.onFailure { recordError(it) }
    }

    fun reconcile() {
        if (isPreviewMode) return
        runCatching {
            val prefs = PrefsStore(this)
            if (prefs.lockDisplayMode != PrefsStore.MODE_ACCESSIBILITY_OVERLAY) {
                hideOverlay(cancelPendingRetry = true)
                return
            }
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager

            val inCall = audio.mode == AudioManager.MODE_RINGTONE ||
                audio.mode == AudioManager.MODE_IN_CALL ||
                audio.mode == AudioManager.MODE_IN_COMMUNICATION

            val shouldCheckTasks = pm.isInteractive &&
                km.isKeyguardLocked &&
                !dismissedForCurrentLock &&
                !suppressedByTransientUi &&
                !inCall

            if (!shouldCheckTasks) {
                hideOverlay(cancelPendingRetry = !pm.isInteractive)
                return
            }

            val items = ScheduleRepository(this).loadTodayItems()
            val remaining = items.count { !it.isCompleted }
            val hasVisibleContent = items.isNotEmpty() && (!prefs.autoHideWhenAllDone || remaining > 0)
            if (!hasVisibleContent) {
                hideOverlay(cancelPendingRetry = true)
                return
            }

            showOrUpdateOverlay(preview = false)
            startWatchdog()
        }.onFailure { recordError(it) }
    }

    private fun shouldUseCompactPill(): Boolean {
        if (isPreviewMode) return false
        userExpandedOverride?.let { return !it }
        return LockNotifObserverService.isRunning() && LockNotifObserverService.otherNotifCount >= 2
    }

    private fun showOrUpdateOverlay(preview: Boolean) {
        val wm = windowManager ?: return
        val compact = shouldUseCompactPill()
        if (overlayView != null) {
            cardBinder?.bind(isPreview = preview, compactPill = compact)
            runCatching { wm.updateViewLayout(overlayView, buildLayoutParams()) }
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.view_lock_glass_card, null)
        val binder = LockCardBinder(
            context = this,
            rootView = view,
            onUserDismiss = {
                if (isPreviewMode) {
                    isPreviewMode = false
                    previewTimeoutRunnable?.let { handler.removeCallbacks(it) }
                    previewTimeoutRunnable = null
                } else {
                    dismissedForCurrentLock = true
                }
                userExpandedOverride = null
                hideOverlay(cancelPendingRetry = true)
            },
            onAllDoneDismiss = {
                if (!isPreviewMode) {
                    dismissedForCurrentLock = true
                    userExpandedOverride = null
                    hideOverlay(cancelPendingRetry = true)
                }
            },
            onRequestUnlock = {
                hideOverlay(cancelPendingRetry = true)
                val launch = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                runCatching { startActivity(launch) }
            },
            onToggleCompact = { targetCompact ->
                userExpandedOverride = !targetCompact
                cardBinder?.bind(isPreview = isPreviewMode, compactPill = targetCompact)
                runCatching { windowManager?.updateViewLayout(overlayView, buildLayoutParams()) }
            }
        )
        binder.bind(isPreview = preview, compactPill = compact)

        view.alpha = 0f
        view.translationY = -14f
        val added = runCatching {
            wm.addView(view, buildLayoutParams())
            true
        }.getOrElse { err ->
            recordError(err)
            false
        }

        if (added) {
            overlayView = view
            cardBinder = binder
            view.animate().alpha(1f).translationY(0f).setDuration(170L).start()
        } else {
            binder.release()
        }
    }

    private fun hideOverlay(cancelPendingRetry: Boolean = true) {
        if (cancelPendingRetry) cancelPendingReconcile()
        stopWatchdog()
        val view = overlayView ?: return
        cardBinder?.release()
        cardBinder = null
        overlayView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun scheduleWakeRetries(delaysMs: IntArray) {
        cancelPendingReconcile()
        var idx = 0
        val retry = object : Runnable {
            override fun run() {
                pendingReconcileRunnable = null
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isInteractive || dismissedForCurrentLock) return
                reconcile()
                if (overlayView == null && idx < delaysMs.size) {
                    val delay = delaysMs[idx].toLong()
                    idx++
                    pendingReconcileRunnable = this
                    handler.postDelayed(this, delay)
                }
            }
        }
        if (delaysMs.isNotEmpty()) {
            val first = delaysMs[idx].toLong()
            idx++
            pendingReconcileRunnable = retry
            handler.postDelayed(retry, first)
        }
    }

    private fun cancelPendingReconcile() {
        pendingReconcileRunnable?.let { handler.removeCallbacks(it) }
        pendingReconcileRunnable = null
    }

    private fun startWatchdog() {
        if (watchdogRunning || isPreviewMode) return
        watchdogRunning = true
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
    }

    private fun stopWatchdog() {
        if (!watchdogRunning) return
        watchdogRunning = false
        handler.removeCallbacks(watchdogRunnable)
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val prefs = PrefsStore(this)
        val dm = resources.displayMetrics
        val horizontalMarginPx = (20 * dm.density).toInt()
        val compact = shouldUseCompactPill()
        val widthPx = if (compact) {
            WindowManager.LayoutParams.WRAP_CONTENT
        } else {
            (dm.widthPixels - horizontalMarginPx * 2).coerceAtLeast(240)
        }

        // Dynamic Y-shift when Notification Listener detects active notifications from other apps
        val notifCount = if (!isPreviewMode && LockNotifObserverService.isRunning()) {
            LockNotifObserverService.otherNotifCount
        } else {
            0
        }
        val baseY = (dm.heightPixels * prefs.lockCardTopPercent) / 100
        val maxSafeY = (dm.heightPixels * 60) / 100
        val minBelowOneNotifY = (dm.heightPixels * 41) / 100
        val minBelowMultiNotifY = (dm.heightPixels * 53) / 100
        val yPx = when {
            compact -> maxSafeY
            notifCount == 1 -> maxOf(baseY + (112 * dm.density).toInt(), minBelowOneNotifY).coerceAtMost(maxSafeY)
            notifCount >= 2 -> maxOf(baseY + (196 * dm.density).toInt(), minBelowMultiNotifY).coerceAtMost(maxSafeY)
            else -> baseY
        }

        return WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = yPx
        }
    }

    private fun recordError(err: Throwable) {
        runCatching {
            PrefsStore(this).lastLockError = "${err.javaClass.simpleName}: ${err.message ?: ""}".take(160)
        }
    }

    private fun teardown() {
        activeInstance = null
        handler.removeCallbacksAndMessages(null)
        pendingReconcileRunnable = null
        previewTimeoutRunnable = null
        watchdogRunning = false
        hideOverlay(cancelPendingRetry = true)
        if (systemReceiverRegistered) {
            runCatching { unregisterReceiver(systemScreenReceiver) }
            systemReceiverRegistered = false
        }
        if (internalReceiverRegistered) {
            runCatching { unregisterReceiver(internalDataReceiver) }
            internalReceiverRegistered = false
        }
    }

    companion object {
        private const val WATCHDOG_INTERVAL_MS = 350L

        @Volatile
        var activeInstance: LockOverlayAccessibilityService? = null
            private set

        fun isRunning(): Boolean = activeInstance != null

        fun isOverlayAttached(): Boolean = activeInstance?.overlayView != null

        fun isAccessibilityPermissionEnabled(context: Context): Boolean {
            val expected = ComponentName(context, LockOverlayAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }

        private val SUPPRESS_KEYWORDS = listOf(
            "incallui",
            "telecom",
            "dialer",
            "alarm",
            "deskclock",
            "camera",
            "bouncer",
            "keyguardpassword",
            "keyguardpin",
            "keyguardpattern",
            "securitycontainer",
            "biometric"
        )
    }
}
