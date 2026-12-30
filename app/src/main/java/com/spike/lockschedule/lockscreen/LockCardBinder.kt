package com.spike.lockschedule.lockscreen

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.spike.lockschedule.R
import com.spike.lockschedule.data.PrefsStore
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.data.TodayItem
import com.spike.lockschedule.notification.LockNotificationManager
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.sync.SyncScheduler
import java.time.LocalDate
import kotlin.math.abs

class LockCardBinder(
    private val context: Context,
    private val rootView: View,
    private val onUserDismiss: () -> Unit,
    private val onAllDoneDismiss: () -> Unit,
    private val onRequestUnlock: () -> Unit,
    private val onToggleCompact: ((Boolean) -> Unit)? = null,
    private val onRequestRefresh: (() -> Unit)? = null
) {
    private val handler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(12f * density)
    private val mediumTf = LockGlassMaterial.mediumTypeface()
    private val semiboldTf = LockGlassMaterial.semiboldTypeface()

    // Safe for both direct inflation and <include android:id="@+id/glassCard"> root ID overrides
    private val cardRoot: LinearLayout = (rootView as? LinearLayout)
        ?: requireNotNull(rootView.findViewById(R.id.cardGlassRoot))
    private val tvMotto: TextView = rootView.findViewById(R.id.tvGlassMotto)
    private val dividerMotto: View = rootView.findViewById(R.id.dividerGlassMotto)

    // Compact single-task views
    private val compactLayout: LinearLayout = rootView.findViewById(R.id.layoutGlassCompact)
    private val btnCompactCheck: FrameLayout = rootView.findViewById(R.id.btnCompactCheck)
    private val ivCompactCheck: ImageView = rootView.findViewById(R.id.ivCompactCheck)
    private val tvCompactTitle: TextView = rootView.findViewById(R.id.tvCompactTitle)
    private val tvCompactTime: TextView = rootView.findViewById(R.id.tvCompactTime)
    private val tvCompactMore: TextView = rootView.findViewById(R.id.tvCompactMore)
    private val ivCompactExpand: ImageView = rootView.findViewById(R.id.ivCompactExpand)

    // Expanded list views
    private val expandedLayout: LinearLayout = rootView.findViewById(R.id.layoutGlassExpanded)
    private val headerLayout: View = rootView.findViewById(R.id.layoutGlassHeader)
    private val tvTitle: TextView = rootView.findViewById(R.id.tvGlassTitle)
    private val tvCount: TextView = rootView.findViewById(R.id.tvGlassCount)
    private val btnSync: ImageView = rootView.findViewById(R.id.btnGlassSync)
    private val btnPrivacy: ImageView = rootView.findViewById(R.id.btnGlassPrivacy)
    private val btnCollapse: ImageView = rootView.findViewById(R.id.btnGlassCollapse)
    private val btnClose: ImageView = rootView.findViewById(R.id.btnGlassClose)
    private val pbProgress: ProgressBar = rootView.findViewById(R.id.pbGlassProgress)
    private val tvPrivacy: TextView = rootView.findViewById(R.id.tvGlassPrivacy)
    private val tvAllDone: TextView = rootView.findViewById(R.id.tvGlassAllDone)
    private val scrollView: ScrollView = rootView.findViewById(R.id.scrollGlassTasks)
    private val rowsContainer: LinearLayout = rootView.findViewById(R.id.containerGlassRows)

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragging = false
    private var currentCornerPx = 22f * density
    private var lastCompactCompleteAt = 0L
    private var isPreviewBound = false
    private var lastIsCompact = true
    private var lastMaxListHeightPx = -1
    private var allDoneRunnable: Runnable? = null
    private var advanceTaskRunnable: Runnable? = null

    init {
        cardRoot.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, currentCornerPx)
            }
        }
        cardRoot.clipToOutline = true
        cardRoot.elevation = 3f * density

        tvMotto.typeface = mediumTf
        tvCompactTitle.typeface = semiboldTf
        tvCompactTime.typeface = mediumTf
        tvCompactMore.typeface = semiboldTf
        tvTitle.typeface = semiboldTf
        tvCount.typeface = semiboldTf
        tvAllDone.typeface = mediumTf

        headerLayout.isClickable = true
        headerLayout.setOnClickListener {
            if (onToggleCompact != null) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggleCompact.invoke(true)
            }
        }
        attachSwipeToDismiss(headerLayout)
        attachSwipeToDismiss(compactLayout)

        btnClose.setOnClickListener {
            rootView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onUserDismiss()
        }
        btnSync.setOnClickListener {
            if (isPreviewBound) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            it.animate().rotationBy(360f).setDuration(600L).start()
            SyncScheduler.schedulePendingUpload(context, delayMs = 0L)
        }
        btnCollapse.setOnClickListener {
            if (onToggleCompact != null) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggleCompact.invoke(true)
            }
        }
        btnCollapse.visibility = if (onToggleCompact != null) View.VISIBLE else View.GONE
        ivCompactExpand.visibility = if (onToggleCompact != null) View.VISIBLE else View.GONE
    }

    fun bind(
        isPreview: Boolean = false,
        compact: Boolean = false,
        itemsSnapshot: List<TodayItem>? = null,
        snapshotDateKey: String? = null,
        maxListHeightPx: Int = -1
    ): Int {
        isPreviewBound = isPreview
        lastIsCompact = compact
        lastMaxListHeightPx = maxListHeightPx

        val repo = ScheduleRepository(context)
        val prefs = repo.prefs
        val boundDateKey = snapshotDateKey ?: repo.todayKey()
        val isDarkGlass = prefs.lockCardGlassStyle == PrefsStore.GLASS_DARK
        val cornerDp = if (compact) 22f else 26f
        currentCornerPx = cornerDp * density
        cardRoot.invalidateOutline()

        cardRoot.background = LockGlassMaterial.buildCardBackground(
            isDark = isDarkGlass,
            opacityPercent = prefs.lockCardOpacityPercent,
            cornerDp = cornerDp,
            density = density
        )

        val titleColor = if (isDarkGlass) Color.parseColor("#F7F8FA") else Color.parseColor("#191B20")
        val mutedColor = if (isDarkGlass) Color.parseColor("#C2C6CF") else Color.parseColor("#535B68")
        val doneColor = if (isDarkGlass) Color.parseColor("#8E95A3") else Color.parseColor("#7D8593")
        val accentColor = if (isDarkGlass) Color.parseColor("#73E2BD") else Color.parseColor("#087C60")
        val hairlineColor = if (isDarkGlass) Color.argb(0x1E, 0xFF, 0xFF, 0xFF) else Color.argb(0x14, 0x0F, 0x17, 0x2A)
        val privacy = prefs.privacyMode && !isPreview

        tvCompactMore.background = LockGlassMaterial.buildPillBadge(isDarkGlass, density)
        tvCompactMore.setTextColor(mutedColor)
        tvCount.background = LockGlassMaterial.buildPillBadge(isDarkGlass, density)
        tvCount.setTextColor(accentColor)
        pbProgress.progressDrawable = LockGlassMaterial.buildProgressDrawable(isDarkGlass, density)

        tvTitle.setTextColor(titleColor)
        tvPrivacy.setTextColor(mutedColor)
        tvMotto.setTextColor(mutedColor)
        dividerMotto.setBackgroundColor(hairlineColor)
        ivCompactExpand.setColorFilter(mutedColor)
        btnCollapse.setColorFilter(mutedColor)
        btnSync.setColorFilter(mutedColor)
        btnPrivacy.setColorFilter(if (privacy) accentColor else mutedColor)
        btnClose.setColorFilter(mutedColor)
        btnSync.visibility = if (prefs.syncEnabled && !isPreview) View.VISIBLE else View.GONE

        val realItems = itemsSnapshot ?: repo.loadTodayItems()
        val displayItems: List<TodayItem> = when {
            realItems.isNotEmpty() -> realItems
            isPreview -> listOf(
                TodayItem("preview:1", null, null, "完成数值分析第三章", "15:00", false, false, false),
                TodayItem("preview:2", null, null, "整理项目开发记录", "19:30", false, false, false),
                TodayItem("preview:3", null, null, "晚间运动打卡", "21:00", true, false, false)
            )
            else -> emptyList()
        }
        val total = displayItems.size
        val remaining = displayItems.count { !it.isCompleted }
        val completedCount = (total - remaining).coerceAtLeast(0)

        // Cancel stale pending completion/advance timers ONLY if task state no longer warrants them
        if (remaining > 0 || !prefs.autoHideWhenAllDone) {
            cancelAllDoneTimer()
        }

        // Optional personal motto: hidden cleanly in privacy mode or when empty
        val motto = prefs.lockCardMotto.trim()
        if (motto.isNotEmpty() && !privacy) {
            tvMotto.visibility = View.VISIBLE
            dividerMotto.visibility = View.VISIBLE
            tvMotto.text = motto
            tvMotto.maxLines = if (compact) 1 else 2
        } else {
            tvMotto.visibility = View.GONE
            dividerMotto.visibility = View.GONE
        }

        if (compact) {
            compactLayout.visibility = View.VISIBLE
            expandedLayout.visibility = View.GONE
            bindCompact(
                repo = repo,
                prefs = prefs,
                displayItems = displayItems,
                remaining = remaining,
                privacy = privacy,
                isPreview = isPreview,
                isDarkGlass = isDarkGlass,
                titleColor = titleColor,
                mutedColor = mutedColor,
                accentColor = accentColor,
                boundDateKey = boundDateKey
            )
            return total
        }

        cancelAdvanceTimer()
        compactLayout.visibility = View.GONE
        expandedLayout.visibility = View.VISIBLE

        tvCount.text = if (total > 0) "$completedCount / $total" else "0"
        tvCount.visibility = if (total > 0 || isPreview) View.VISIBLE else View.GONE
        updateProgressLine(total, remaining, privacy)

        btnPrivacy.setImageResource(if (privacy) R.drawable.ic_eye_off else R.drawable.ic_eye)
        btnPrivacy.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (isPreview) return@setOnClickListener
            if (prefs.privacyMode) {
                onRequestUnlock()
            } else {
                prefs.privacyMode = true
                LockNotificationManager.refresh(context)
                bind(
                    isPreview = false,
                    compact = false,
                    itemsSnapshot = realItems,
                    snapshotDateKey = boundDateKey,
                    maxListHeightPx = maxListHeightPx
                )
            }
        }

        if (privacy) {
            scrollView.visibility = View.GONE
            tvAllDone.visibility = View.GONE
            tvPrivacy.visibility = View.VISIBLE
            tvPrivacy.text = context.getString(R.string.lock_card_privacy)
            tvPrivacy.setOnClickListener { onRequestUnlock() }
            return total
        }

        tvPrivacy.visibility = View.GONE
        if (!isPreview && total > 0 && remaining == 0 && !prefs.autoHideWhenAllDone) {
            tvAllDone.visibility = View.VISIBLE
            tvAllDone.setTextColor(accentColor)
        } else {
            tvAllDone.visibility = View.GONE
        }
        scrollView.visibility = View.VISIBLE
        applyMaxListHeight(maxListHeightPx)

        rowsContainer.removeAllViews()
        val inflater = LayoutInflater.from(context)
        displayItems.forEachIndexed { index, item ->
            val row = inflater.inflate(R.layout.item_lock_glass_row, rowsContainer, false)
            val btnRowCheck = row.findViewById<FrameLayout>(R.id.btnRowCheck)
            val ivCheck = row.findViewById<ImageView>(R.id.ivGlassCheck)
            val tvRowTitle = row.findViewById<TextView>(R.id.tvGlassRowTitle)
            val tvRowTime = row.findViewById<TextView>(R.id.tvGlassRowTime)
            val divider = row.findViewById<View>(R.id.viewGlassRowDivider)

            tvRowTitle.typeface = mediumTf
            tvRowTime.typeface = mediumTf
            tvRowTitle.text = item.title
            divider.setBackgroundColor(hairlineColor)
            divider.visibility = if (index == displayItems.lastIndex) View.GONE else View.VISIBLE

            var rowCompleted = item.isCompleted
            if (item.timeLabel.isNotEmpty()) {
                tvRowTime.visibility = View.VISIBLE
                tvRowTime.text = item.timeLabel
                tvRowTime.setTextColor(if (rowCompleted) doneColor else mutedColor)
            } else {
                tvRowTime.visibility = View.GONE
            }

            applyRowStyle(ivCheck, tvRowTitle, rowCompleted, titleColor, doneColor, isDarkGlass, animate = false)

            val onClickTask = View.OnClickListener {
                if (isPreview || item.key.startsWith("preview:")) return@OnClickListener
                if (boundDateKey != repo.todayKey()) {
                    onRequestRefresh?.invoke()
                    return@OnClickListener
                }
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val nowDone = repo.toggleItem(item, LocalDate.parse(boundDateKey))
                rowCompleted = nowDone
                applyRowStyle(ivCheck, tvRowTitle, nowDone, titleColor, doneColor, isDarkGlass, animate = true)
                if (item.timeLabel.isNotEmpty()) {
                    tvRowTime.setTextColor(if (nowDone) doneColor else mutedColor)
                }

                val updatedItems = repo.loadTodayItems()
                val newRemaining = updatedItems.count { t -> !t.isCompleted }
                val newDone = (updatedItems.size - newRemaining).coerceAtLeast(0)
                tvCount.text = "$newDone / ${updatedItems.size}"
                updateProgressLine(updatedItems.size, newRemaining, prefs.privacyMode)
                if (!prefs.autoHideWhenAllDone && newRemaining == 0 && updatedItems.isNotEmpty()) {
                    tvAllDone.visibility = View.VISIBLE
                    tvAllDone.setTextColor(accentColor)
                } else {
                    tvAllDone.visibility = View.GONE
                }

                LockNotificationManager.refresh(context)
                SyncScheduler.schedulePendingUpload(context)
                context.sendBroadcast(
                    Intent(NotificationActionReceiver.ACTION_DATA_CHANGED).setPackage(context.packageName)
                )

                if (prefs.autoHideWhenAllDone && newRemaining == 0 && updatedItems.isNotEmpty()) {
                    scheduleAllDoneDismiss(280L)
                } else {
                    cancelAllDoneTimer()
                }
            }
            row.setOnClickListener(onClickTask)
            btnRowCheck.setOnClickListener(onClickTask)

            rowsContainer.addView(row)
        }

        return total
    }

    fun updateMaxListHeight(maxListHeightPx: Int) {
        lastMaxListHeightPx = maxListHeightPx
        if (!lastIsCompact) {
            applyMaxListHeight(maxListHeightPx)
        }
    }

    private fun applyMaxListHeight(maxListHeightPx: Int) {
        val effectiveMaxHeight = if (maxListHeightPx > 0) maxListHeightPx else (240 * density).toInt()
        rowsContainer.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                rowsContainer.removeOnLayoutChangeListener(this)
                val lp = scrollView.layoutParams ?: return
                val measuredH = bottom - top
                val targetH = if (measuredH > effectiveMaxHeight) effectiveMaxHeight else LinearLayout.LayoutParams.WRAP_CONTENT
                if (lp.height != targetH) {
                    lp.height = targetH
                    scrollView.layoutParams = lp
                }
            }
        })
        if (rowsContainer.height > 0) {
            val lp = scrollView.layoutParams ?: return
            val targetH = if (rowsContainer.height > effectiveMaxHeight) effectiveMaxHeight else LinearLayout.LayoutParams.WRAP_CONTENT
            if (lp.height != targetH) {
                lp.height = targetH
                scrollView.layoutParams = lp
            }
        }
    }

    private fun bindCompact(
        repo: ScheduleRepository,
        prefs: PrefsStore,
        displayItems: List<TodayItem>,
        remaining: Int,
        privacy: Boolean,
        isPreview: Boolean,
        isDarkGlass: Boolean,
        titleColor: Int,
        mutedColor: Int,
        accentColor: Int,
        boundDateKey: String
    ) {
        tvCompactTitle.animate().cancel()
        tvCompactTitle.alpha = 1f
        ivCompactCheck.animate().cancel()
        ivCompactCheck.scaleX = 1f
        ivCompactCheck.scaleY = 1f

        if (privacy) {
            btnCompactCheck.visibility = View.GONE
            tvCompactTime.visibility = View.GONE
            tvCompactMore.visibility = View.GONE
            ivCompactExpand.visibility = View.VISIBLE
            tvCompactTitle.setTextColor(mutedColor)
            tvCompactTitle.paintFlags = tvCompactTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            tvCompactTitle.text = if (remaining > 0) {
                context.getString(R.string.lock_pill_privacy, remaining)
            } else {
                context.getString(R.string.lock_card_privacy_short)
            }
            compactLayout.setPadding((16 * density).toInt(), (5 * density).toInt(), (14 * density).toInt(), (5 * density).toInt())
            compactLayout.setOnClickListener { onRequestUnlock() }
            return
        }

        compactLayout.setPadding((4 * density).toInt(), (5 * density).toInt(), (14 * density).toInt(), (5 * density).toInt())
        btnCompactCheck.visibility = View.VISIBLE
        ivCompactExpand.visibility = if (onToggleCompact != null) View.VISIBLE else View.GONE
        compactLayout.setOnClickListener {
            if (onToggleCompact != null) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggleCompact.invoke(false)
            }
        }

        val current = displayItems.firstOrNull { !it.isCompleted }
        if (current == null) {
            ivCompactCheck.setImageResource(
                if (isDarkGlass) R.drawable.ic_lock_checked_mint else R.drawable.ic_lock_checked_light
            )
            tvCompactTitle.setTextColor(accentColor)
            tvCompactTitle.paintFlags = tvCompactTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            tvCompactTitle.text = context.getString(R.string.lock_card_all_done)
            tvCompactTime.visibility = View.GONE
            tvCompactMore.visibility = View.GONE
            btnCompactCheck.setOnClickListener(null)
            btnCompactCheck.isClickable = false
            return
        }

        ivCompactCheck.setImageResource(
            if (isDarkGlass) R.drawable.ic_lock_circle_dark else R.drawable.ic_lock_circle_light
        )
        tvCompactTitle.setTextColor(titleColor)
        tvCompactTitle.paintFlags = tvCompactTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        tvCompactTitle.text = current.title

        if (current.timeLabel.isNotEmpty()) {
            tvCompactTime.visibility = View.VISIBLE
            tvCompactTime.text = current.timeLabel
            tvCompactTime.setTextColor(mutedColor)
        } else {
            tvCompactTime.visibility = View.GONE
        }

        if (remaining > 1) {
            tvCompactMore.visibility = View.VISIBLE
            tvCompactMore.text = "+${remaining - 1}"
        } else {
            tvCompactMore.visibility = View.GONE
        }

        val boundKey = current.key
        btnCompactCheck.isClickable = true
        btnCompactCheck.setOnClickListener {
            if (isPreview || boundKey.startsWith("preview:")) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                return@setOnClickListener
            }
            if (boundDateKey != repo.todayKey()) {
                onRequestRefresh?.invoke()
                return@setOnClickListener
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastCompactCompleteAt < 350L) return@setOnClickListener
            lastCompactCompleteAt = now

            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            ivCompactCheck.setImageResource(
                if (isDarkGlass) R.drawable.ic_lock_checked_mint else R.drawable.ic_lock_checked_light
            )
            ivCompactCheck.scaleX = 0.72f
            ivCompactCheck.scaleY = 0.72f
            ivCompactCheck.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(130L)
                .setInterpolator(OvershootInterpolator(2.2f))
                .start()
            tvCompactTitle.animate().alpha(0.35f).setDuration(120L).start()

            repo.completeItemByKey(boundKey, boundDateKey)
            val updatedItems = repo.loadTodayItems()
            val newRemaining = updatedItems.count { t -> !t.isCompleted }

            LockNotificationManager.refresh(context)
            SyncScheduler.schedulePendingUpload(context)
            context.sendBroadcast(
                Intent(NotificationActionReceiver.ACTION_DATA_CHANGED).setPackage(context.packageName)
            )

            if (prefs.autoHideWhenAllDone && newRemaining == 0 && updatedItems.isNotEmpty()) {
                scheduleAllDoneDismiss(200L)
            } else {
                cancelAdvanceTimer()
                val r = Runnable {
                    advanceTaskRunnable = null
                    bind(
                        isPreview = isPreviewBound,
                        compact = lastIsCompact,
                        itemsSnapshot = updatedItems,
                        snapshotDateKey = boundDateKey,
                        maxListHeightPx = lastMaxListHeightPx
                    )
                }
                advanceTaskRunnable = r
                handler.postDelayed(r, 150L)
            }
        }
    }

    private fun scheduleAllDoneDismiss(delayMs: Long) {
        cancelAllDoneTimer()
        val r = Runnable {
            allDoneRunnable = null
            onAllDoneDismiss()
        }
        allDoneRunnable = r
        handler.postDelayed(r, delayMs)
    }

    private fun cancelAllDoneTimer() {
        allDoneRunnable?.let { handler.removeCallbacks(it) }
        allDoneRunnable = null
    }

    private fun cancelAdvanceTimer() {
        advanceTaskRunnable?.let { handler.removeCallbacks(it) }
        advanceTaskRunnable = null
    }

    fun release() {
        allDoneRunnable = null
        advanceTaskRunnable = null
        handler.removeCallbacksAndMessages(null)
        cardRoot.animate().cancel()
        tvCompactTitle.animate().cancel()
        ivCompactCheck.animate().cancel()
        btnSync.animate().cancel()
    }

    private fun updateProgressLine(total: Int, remaining: Int, privacy: Boolean) {
        if (total > 1 && !privacy) {
            pbProgress.visibility = View.VISIBLE
            pbProgress.max = total
            pbProgress.progress = (total - remaining).coerceIn(0, total)
        } else {
            pbProgress.visibility = View.GONE
        }
    }

    private fun applyRowStyle(
        ivCheck: ImageView,
        tvRowTitle: TextView,
        completed: Boolean,
        titleColor: Int,
        doneColor: Int,
        isDarkGlass: Boolean,
        animate: Boolean
    ) {
        if (completed) {
            ivCheck.setImageResource(
                if (isDarkGlass) R.drawable.ic_lock_checked_mint else R.drawable.ic_lock_checked_light
            )
            tvRowTitle.paintFlags = tvRowTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            tvRowTitle.setTextColor(doneColor)
        } else {
            ivCheck.setImageResource(
                if (isDarkGlass) R.drawable.ic_lock_circle_dark else R.drawable.ic_lock_circle_light
            )
            tvRowTitle.paintFlags = tvRowTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            tvRowTitle.setTextColor(titleColor)
        }
        if (animate) {
            ivCheck.animate().cancel()
            ivCheck.scaleX = 0.78f
            ivCheck.scaleY = 0.78f
            ivCheck.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(OvershootInterpolator(2.1f))
                .start()
        }
    }

    private fun attachSwipeToDismiss(handleView: View) {
        val thresholdPx = 76f * density
        handleView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartX
                    val dy = event.rawY - dragStartY
                    if (!dragging && abs(dx) > touchSlopPx && abs(dx) > abs(dy) * 1.35f) {
                        dragging = true
                        v.isPressed = false
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        cardRoot.translationX = dx
                        cardRoot.alpha = (1f - (abs(dx) / (thresholdPx * 2.1f))).coerceIn(0.32f, 1f)
                    }
                    dragging
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) return@setOnTouchListener false
                    val dx = event.rawX - dragStartX
                    if (abs(dx) >= thresholdPx) {
                        val dir = if (dx > 0) 1f else -1f
                        cardRoot.animate()
                            .translationX(dir * cardRoot.width.coerceAtLeast(300))
                            .alpha(0f)
                            .setDuration(150L)
                            .withEndAction {
                                cardRoot.translationX = 0f
                                cardRoot.alpha = 1f
                                onUserDismiss()
                            }
                            .start()
                    } else {
                        cardRoot.animate().translationX(0f).alpha(1f).setDuration(150L).start()
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        cardRoot.animate().translationX(0f).alpha(1f).setDuration(150L).start()
                        dragging = false
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }
}
