package com.spike.lockschedule.lockscreen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
    private val handler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    suppressedByTransientUi = false
                    reconcile()
                    handler.postDelayed({ reconcile() }, 150L)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    dismissedForCurrentLock = false
                    suppressedByTransientUi = false
                    hideOverlay()
                }
                Intent.ACTION_USER_PRESENT -> {
                    dismissedForCurrentLock = false
                    suppressedByTransientUi = false
                    hideOverlay()
                }
                NotificationActionReceiver.ACTION_DATA_CHANGED -> {
                    if (overlayView != null && !isPreviewMode) {
                        cardBinder?.bind(isPreview = false)
                    } else {
                        reconcile()
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(NotificationActionReceiver.ACTION_DATA_CHANGED)
            }
            ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        LockNotificationManager.refresh(this)
        reconcile()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.lowercase().orEmpty()
        val cls = event.className?.toString()?.lowercase().orEmpty()
        val combined = "$pkg $cls"
        val isSuppress = SUPPRESS_KEYWORDS.any { combined.contains(it) }
        if (isSuppress) {
            suppressedByTransientUi = true
            if (!isPreviewMode) hideOverlay()
        } else if (suppressedByTransientUi) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked && pkg.contains("systemui")) {
                suppressedByTransientUi = false
                reconcile()
            }
        }
    }

    override fun onInterrupt() {
        hideOverlay()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    fun showPreview(durationMs: Long = 5000L) {
        handler.removeCallbacksAndMessages(null)
        isPreviewMode = true
        showOrUpdateOverlay(preview = true)
        handler.postDelayed({
            isPreviewMode = false
            hideOverlay()
            reconcile()
        }, durationMs)
    }

    fun refreshLayoutPosition() {
        val view = overlayView ?: return
        val wm = windowManager ?: return
        val lp = buildLayoutParams()
        runCatching { wm.updateViewLayout(view, lp) }
        cardBinder?.bind(isPreview = isPreviewMode)
    }

    fun reconcile() {
        if (isPreviewMode) return
        val prefs = PrefsStore(this)
        if (prefs.lockDisplayMode != PrefsStore.MODE_ACCESSIBILITY_OVERLAY) {
            hideOverlay()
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
            hideOverlay()
            return
        }

        val items = ScheduleRepository(this).loadTodayItems()
        val remaining = items.count { !it.isCompleted }
        val hasVisibleContent = items.isNotEmpty() && (!prefs.autoHideWhenAllDone || remaining > 0)
        if (!hasVisibleContent) {
            hideOverlay()
            return
        }

        showOrUpdateOverlay(preview = false)
    }

    private fun showOrUpdateOverlay(preview: Boolean) {
        val wm = windowManager ?: return
        if (overlayView != null) {
            cardBinder?.bind(isPreview = preview)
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
                } else {
                    dismissedForCurrentLock = true
                }
                hideOverlay()
            },
            onAllDoneDismiss = {
                if (!isPreviewMode) {
                    dismissedForCurrentLock = true
                    hideOverlay()
                }
            },
            onRequestUnlock = {
                hideOverlay()
                val launch = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                runCatching { startActivity(launch) }
            }
        )
        binder.bind(isPreview = preview)

        view.alpha = 0f
        view.translationY = -18f
        val added = runCatching {
            wm.addView(view, buildLayoutParams())
            true
        }.getOrDefault(false)

        if (added) {
            overlayView = view
            cardBinder = binder
            view.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        } else {
            binder.release()
        }
    }

    private fun hideOverlay() {
        val view = overlayView ?: return
        cardBinder?.release()
        cardBinder = null
        overlayView = null
        runCatching { windowManager?.removeViewImmediate(view) }
    }

    private fun buildLayoutParams(): WindowManager.LayoutParams {
        val prefs = PrefsStore(this)
        val dm = resources.displayMetrics
        val horizontalMarginPx = (20 * dm.density).toInt()
        val widthPx = (dm.widthPixels - horizontalMarginPx * 2).coerceAtLeast(240)
        val yPx = (dm.heightPixels * prefs.lockCardTopPercent) / 100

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

    private fun teardown() {
        activeInstance = null
        handler.removeCallbacksAndMessages(null)
        hideOverlay()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
    }

    companion object {
        @Volatile
        var activeInstance: LockOverlayAccessibilityService? = null
            private set

        fun isRunning(): Boolean = activeInstance != null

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
