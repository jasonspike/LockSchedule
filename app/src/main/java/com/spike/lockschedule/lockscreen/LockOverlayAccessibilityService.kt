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
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.data.TodayItem
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.ui.MainActivity
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class LockOverlayAccessibilityService : AccessibilityService() {

    private enum class CardState { COMPACT, EXPANDED }

    private var windowManager: WindowManager? = null
    private var powerManager: PowerManager? = null
    private var keyguardManager: KeyguardManager? = null
    private var audioManager: AudioManager? = null

    private var overlayView: View? = null
    private var cardBinder: LockCardBinder? = null
    private var cardState: CardState = CardState.COMPACT
    private var dismissedForCurrentLock = false
    private var suppressedByTransientUi = false
    private var isPreviewMode = false

    private var lastItemsSnapshot: List<TodayItem> = emptyList()
    private var lastSnapshotDateKey: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val dataExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val lockSessionId = AtomicLong(1L)
    private var dataRequestId = 0L

    private var systemReceiverRegistered = false
    private var internalReceiverRegistered = false
    private var pendingReconcileRunnable: Runnable? = null
    private var previewTimeoutRunnable: Runnable? = null
    private var watchdogRunning = false

    private var unlockRecheckActive = false
    private var unlockRecheckGen = 0L
    private var unlockRecheckFramesLeft = 0
    private var unlockRecheckFallback: Runnable? = null
    private val unlockFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!unlockRecheckActive) return
            if (hideIfUnlocked("choreographer_frame")) return
            unlockRecheckFramesLeft--
            if (unlockRecheckFramesLeft > 0) {
                Choreographer.getInstance().postFrameCallback(this)
            }
            // Keep unlockRecheckActive=true until the 65ms fallback completes or cancels,
            // preventing a stale fallback from clobbering a newer sequence.
        }
    }

    private var watchdogLastAudioCheckMs = 0L
    private val pendingRemovedViews = ArrayList<View>(2)

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            runCatching {
                if (overlayView == null || isPreviewMode) {
                    watchdogRunning = false
                    return
                }
                if (hideIfUnlocked("watchdog")) return
                val now = SystemClock.uptimeMillis()
                if (now - watchdogLastAudioCheckMs >= AUDIO_CHECK_INTERVAL_MS) {
                    watchdogLastAudioCheckMs = now
                    if (isInCallOrRingtone()) {
                        hideOverlayNow(invalidatePendingFetch = true)
                        return
                    }
                }
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }.onFailure {
                watchdogRunning = false
                recordError(it)
                if (overlayView != null && !isPreviewMode) {
                    handler.postDelayed(this, 350L)
                    watchdogRunning = true
                }
            }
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
                        Log.i(TAG, "vanish trigger=ACTION_SCREEN_OFF t=${SystemClock.uptimeMillis()}")
                        endLockSession()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        Log.i(TAG, "vanish trigger=ACTION_USER_PRESENT t=${SystemClock.uptimeMillis()}")
                        endLockSession()
                    }
                }
            }.onFailure { recordError(it) }
        }
    }

    private val internalDataReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != NotificationActionReceiver.ACTION_DATA_CHANGED) return
            runCatching {
                if (isPreviewMode) return@runCatching
                if (hideIfUnlocked("data_changed")) return@runCatching
                reconcile()
            }.onFailure { recordError(it) }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            activeInstance = this
            PrefsStore(this).lastLockError = ""
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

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
            // Fast path: check unlock/sleep FIRST before any string work or DB access
            if (hideIfUnlocked("a11y_event", event.eventTime)) return

            if (overlayView != null && isInCallOrRingtone()) {
                hideOverlayNow(invalidatePendingFetch = true)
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
                hideOverlayNow(invalidatePendingFetch = true)
                return
            }

            if (suppressedByTransientUi) {
                val inCall = isInCallOrRingtone()
                if (!inCall && (pkg.contains("systemui") || pkg.contains("keyguard"))) {
                    suppressedByTransientUi = false
                }
            }

            if (overlayView != null) {
                // Always run bounded 3-frame + 65ms recheck even for SystemUI events (ColorOS unlock transitions)
                scheduleUnlockRechecks()
            } else {
                reconcile()
            }
        }.onFailure { recordError(it) }
    }

    override fun onInterrupt() {
        hideOverlayNow(invalidatePendingFetch = true)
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
            if (isPreviewMode || overlayView == null) return@post
            if (hideIfUnlocked("notif_changed")) return@post
            val prefs = PrefsStore(this)
            if (prefs.lockCardPositionPolicy == PrefsStore.POSITION_SMART_AVOID) {
                cardBinder?.updateMaxListHeight(computeMaxListHeightPx(prefs))
                runCatching { windowManager?.updateViewLayout(overlayView, buildLayoutParams(prefs)) }
            }
        }
    }

    fun showPreview(durationMs: Long = 8000L) {
        runCatching {
            cancelPendingReconcile()
            stopWatchdog()
            cancelUnlockRechecks()
            cancelPreview()
            dataRequestId++
            isPreviewMode = true
            cardState = CardState.COMPACT
            val session = lockSessionId.get()
            if (dataExecutor.isShutdown) return
            dataExecutor.execute {
                val repo = ScheduleRepository(this)
                val dateKey = repo.todayKey()
                val snapshot = runCatching { repo.loadTodayItems() }.getOrDefault(emptyList())
                handler.post {
                    if (!isPreviewMode || session != lockSessionId.get()) return@post
                    lastItemsSnapshot = snapshot
                    lastSnapshotDateKey = dateKey
                    showOrUpdateOverlay(preview = true, itemsSnapshot = snapshot, snapshotDateKey = dateKey)
                    val r = Runnable {
                        cancelPreview()
                        cardState = CardState.COMPACT
                        hideOverlayNow(invalidatePendingFetch = true)
                        reconcile()
                    }
                    previewTimeoutRunnable = r
                    handler.postDelayed(r, durationMs)
                }
            }
        }.onFailure { recordError(it) }
    }

    fun refreshLayoutPosition() {
        val view = overlayView ?: return
        val wm = windowManager ?: return
        runCatching {
            val prefs = PrefsStore(this)
            cardBinder?.bind(
                isPreview = isPreviewMode,
                compact = cardState == CardState.COMPACT,
                itemsSnapshot = lastItemsSnapshot,
                snapshotDateKey = lastSnapshotDateKey,
                maxListHeightPx = computeMaxListHeightPx(prefs)
            )
            wm.updateViewLayout(view, buildLayoutParams(prefs))
        }.onFailure { recordError(it) }
    }

    fun reconcile() {
        if (isPreviewMode) return
        runCatching {
            val prefs = PrefsStore(this)
            if (prefs.lockDisplayMode != PrefsStore.MODE_ACCESSIBILITY_OVERLAY) {
                endLockSession()
                return
            }
            if (hideIfUnlocked("reconcile")) return

            if (dismissedForCurrentLock || suppressedByTransientUi || isInCallOrRingtone()) {
                hideOverlayNow(invalidatePendingFetch = true)
                return
            }

            val session = lockSessionId.get()
            val request = ++dataRequestId
            if (dataExecutor.isShutdown) return
            dataExecutor.execute {
                val repo = ScheduleRepository(this)
                val dateKey = repo.todayKey()
                val items = runCatching { repo.loadTodayItems() }.getOrElse {
                    emptyList()
                }
                handler.post {
                    if (isPreviewMode || session != lockSessionId.get() || request != dataRequestId) return@post
                    if (hideIfUnlocked("async_snapshot")) return@post
                    if (dismissedForCurrentLock || suppressedByTransientUi || isInCallOrRingtone()) {
                        hideOverlayNow(invalidatePendingFetch = true)
                        return@post
                    }
                    val currentPrefs = PrefsStore(this)
                    if (currentPrefs.lockDisplayMode != PrefsStore.MODE_ACCESSIBILITY_OVERLAY) {
                        endLockSession()
                        return@post
                    }
                    lastItemsSnapshot = items
                    lastSnapshotDateKey = dateKey
                    val remaining = items.count { !it.isCompleted }
                    val hasVisibleContent = items.isNotEmpty() && (!currentPrefs.autoHideWhenAllDone || remaining > 0)
                    if (!hasVisibleContent) {
                        hideOverlayNow(invalidatePendingFetch = false)
                        return@post
                    }
                    showOrUpdateOverlay(preview = false, itemsSnapshot = items, snapshotDateKey = dateKey)
                    startWatchdog()
                }
            }
        }.onFailure { recordError(it) }
    }

    private fun hideIfUnlocked(trigger: String, eventTimeMs: Long = -1L, deferRemoval: Boolean = false): Boolean {
        val pm = powerManager ?: (getSystemService(Context.POWER_SERVICE) as PowerManager).also { powerManager = it }
        val km = keyguardManager ?: (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).also { keyguardManager = it }
        if (!pm.isInteractive || !km.isKeyguardLocked) {
            if (overlayView != null || isPreviewMode) {
                val now = SystemClock.uptimeMillis()
                val lag = if (eventTimeMs > 0L) now - eventTimeMs else -1L
                Log.i(TAG, "vanish trigger=$trigger t=$now eventLagMs=$lag")
            }
            endLockSession(deferRemoval = deferRemoval)
            return true
        }
        return false
    }

    private fun cancelPreview() {
        previewTimeoutRunnable?.let { handler.removeCallbacks(it) }
        previewTimeoutRunnable = null
        isPreviewMode = false
    }

    private fun endLockSession(deferRemoval: Boolean = false) {
        lockSessionId.incrementAndGet()
        dataRequestId++
        cancelPreview()
        dismissedForCurrentLock = false
        suppressedByTransientUi = false
        cardState = CardState.COMPACT
        hideOverlayNow(invalidatePendingFetch = false, deferRemoval = deferRemoval)
    }

    private fun isInCallOrRingtone(): Boolean {
        val audio = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as AudioManager).also { audioManager = it }
        return when (audio.mode) {
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION -> true
            else -> false
        }
    }

    private fun showOrUpdateOverlay(preview: Boolean, itemsSnapshot: List<TodayItem>, snapshotDateKey: String?) {
        val wm = windowManager ?: return
        val prefs = PrefsStore(this)
        val isCompact = cardState == CardState.COMPACT
        val maxListH = computeMaxListHeightPx(prefs)
        if (overlayView != null) {
            cardBinder?.bind(
                isPreview = preview,
                compact = isCompact,
                itemsSnapshot = itemsSnapshot,
                snapshotDateKey = snapshotDateKey,
                maxListHeightPx = maxListH
            )
            runCatching { wm.updateViewLayout(overlayView, buildLayoutParams(prefs)) }
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.view_lock_glass_card, null)
        val binder = LockCardBinder(
            context = this,
            rootView = view,
            onUserDismiss = {
                if (isPreviewMode) {
                    cancelPreview()
                } else {
                    dismissedForCurrentLock = true
                }
                cardState = CardState.COMPACT
                hideOverlayNow(invalidatePendingFetch = true)
            },
            onAllDoneDismiss = {
                if (!isPreviewMode) {
                    dismissedForCurrentLock = true
                    cardState = CardState.COMPACT
                    hideOverlayNow(invalidatePendingFetch = true)
                }
            },
            onRequestUnlock = {
                hideOverlayNow(invalidatePendingFetch = true)
                val launch = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                runCatching { startActivity(launch) }
            },
            onToggleCompact = { targetCompact ->
                cardState = if (targetCompact) CardState.COMPACT else CardState.EXPANDED
                val currentPrefs = PrefsStore(this)
                cardBinder?.bind(
                    isPreview = isPreviewMode,
                    compact = targetCompact,
                    itemsSnapshot = lastItemsSnapshot,
                    snapshotDateKey = lastSnapshotDateKey,
                    maxListHeightPx = computeMaxListHeightPx(currentPrefs)
                )
                runCatching { windowManager?.updateViewLayout(overlayView, buildLayoutParams(currentPrefs)) }
            },
            onRequestRefresh = {
                reconcile()
            }
        )
        binder.bind(
            isPreview = preview,
            compact = isCompact,
            itemsSnapshot = itemsSnapshot,
            snapshotDateKey = snapshotDateKey,
            maxListHeightPx = maxListH
        )

        // Catch ColorOS unlock resize/insets wakeup before delayed ACTION_USER_PRESENT (~328ms).
        // Hide visually immediately and defer physical removeViewImmediate until after traversal.
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (!isPreviewMode && overlayView === v) {
                hideIfUnlocked("overlay_insets", deferRemoval = true)
            }
            insets
        }
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (!isPreviewMode && overlayView === v) {
                hideIfUnlocked("overlay_layout", deferRemoval = true)
            }
        }

        view.alpha = 0f
        view.translationY = -8f
        val added = runCatching {
            wm.addView(view, buildLayoutParams(prefs))
            true
        }.getOrElse { err ->
            recordError(err)
            false
        }

        if (added) {
            overlayView = view
            cardBinder = binder
            view.animate().alpha(1f).translationY(0f).setDuration(140L).start()
        } else {
            binder.release()
        }
    }

    private fun hideOverlayNow(invalidatePendingFetch: Boolean, deferRemoval: Boolean = false) {
        if (invalidatePendingFetch) {
            dataRequestId++
        }
        cancelPendingReconcile()
        stopWatchdog()
        cancelUnlockRechecks()
        val view = overlayView ?: return
        val t0 = SystemClock.uptimeMillis()
        view.animate().cancel()
        view.alpha = 0f
        view.visibility = View.GONE
        overlayView = null
        cardBinder?.release()
        cardBinder = null
        pendingRemovedViews.add(view)
        val removeWindow = Runnable {
            if (!pendingRemovedViews.remove(view)) return@Runnable
            runCatching { windowManager?.removeViewImmediate(view) }
                .onFailure { recordError(it) }
            Log.i(TAG, "hideOverlayNow removed in ${SystemClock.uptimeMillis() - t0}ms defer=$deferRemoval")
        }
        if (deferRemoval) {
            handler.postAtFrontOfQueue(removeWindow)
        } else {
            removeWindow.run()
        }
    }

    private fun scheduleUnlockRechecks() {
        if (unlockRecheckActive || isPreviewMode || overlayView == null) return
        unlockRecheckActive = true
        val gen = ++unlockRecheckGen
        unlockRecheckFramesLeft = 3
        Choreographer.getInstance().postFrameCallback(unlockFrameCallback)
        val fallback = Runnable {
            if (gen != unlockRecheckGen) return@Runnable
            unlockRecheckFallback = null
            unlockRecheckActive = false
            Choreographer.getInstance().removeFrameCallback(unlockFrameCallback)
            if (overlayView != null && !isPreviewMode) {
                hideIfUnlocked("recheck_65ms")
            }
        }
        unlockRecheckFallback = fallback
        handler.postDelayed(fallback, 65L)
    }

    private fun cancelUnlockRechecks() {
        unlockRecheckGen++
        unlockRecheckActive = false
        unlockRecheckFramesLeft = 0
        Choreographer.getInstance().removeFrameCallback(unlockFrameCallback)
        unlockRecheckFallback?.let { handler.removeCallbacks(it) }
        unlockRecheckFallback = null
    }

    private fun scheduleWakeRetries(delaysMs: IntArray) {
        cancelPendingReconcile()
        var idx = 0
        val retry = object : Runnable {
            override fun run() {
                pendingReconcileRunnable = null
                val pm = powerManager ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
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

    private fun computeYPositionPx(prefs: PrefsStore): Int {
        val dm = resources.displayMetrics
        val baseY = (dm.heightPixels * prefs.lockCardTopPercent) / 100
        if (isPreviewMode || prefs.lockCardPositionPolicy == PrefsStore.POSITION_PIN_TOP) {
            return baseY
        }
        val notifCount = if (LockNotifObserverService.isRunning()) {
            LockNotifObserverService.otherNotifCount
        } else {
            0
        }
        val maxSafeY = (dm.heightPixels * 56) / 100
        val minBelowOneNotifY = (dm.heightPixels * 39) / 100
        val minBelowMultiNotifY = (dm.heightPixels * 51) / 100
        return when {
            notifCount == 1 -> maxOf(baseY + (98 * dm.density).toInt(), minBelowOneNotifY).coerceAtMost(maxSafeY)
            notifCount >= 2 -> maxOf(baseY + (186 * dm.density).toInt(), minBelowMultiNotifY).coerceAtMost(maxSafeY)
            else -> baseY
        }
    }

    private fun computeMaxListHeightPx(prefs: PrefsStore): Int {
        val dm = resources.displayMetrics
        val yPx = computeYPositionPx(prefs)
        val safeBottomPx = (dm.heightPixels * 82) / 100
        val mottoExtraPx = if (prefs.lockCardMotto.isNotBlank() && !prefs.privacyMode) (36 * dm.density).toInt() else 0
        val chromePx = (92 * dm.density).toInt() + mottoExtraPx
        val available = safeBottomPx - yPx - chromePx
        return available.coerceIn((64 * dm.density).toInt(), (320 * dm.density).toInt())
    }

    private fun buildLayoutParams(prefs: PrefsStore): WindowManager.LayoutParams {
        val dm = resources.displayMetrics
        val horizontalMarginPx = (20 * dm.density).toInt()
        val widthPx = (dm.widthPixels - horizontalMarginPx * 2).coerceAtLeast(240)
        val yPx = computeYPositionPx(prefs)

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
            windowAnimations = 0
        }
    }

    private fun recordError(err: Throwable) {
        runCatching {
            PrefsStore(this).lastLockError = "${err.javaClass.simpleName}: ${err.message ?: ""}".take(160)
        }
    }

    private fun teardown() {
        activeInstance = null
        lockSessionId.incrementAndGet()
        dataRequestId++
        cancelPreview()
        handler.removeCallbacksAndMessages(null)
        pendingReconcileRunnable = null
        watchdogRunning = false
        hideOverlayNow(invalidatePendingFetch = true, deferRemoval = false)
        if (pendingRemovedViews.isNotEmpty()) {
            val copy = ArrayList(pendingRemovedViews)
            pendingRemovedViews.clear()
            for (v in copy) {
                runCatching { windowManager?.removeViewImmediate(v) }
            }
        }
        dataExecutor.shutdownNow()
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
        private const val TAG = "LockOverlay"
        // Runs ONLY while overlayView is mounted & screen is awake; stops immediately on unlock/sleep.
        private const val WATCHDOG_INTERVAL_MS = 40L
        private const val AUDIO_CHECK_INTERVAL_MS = 350L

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
