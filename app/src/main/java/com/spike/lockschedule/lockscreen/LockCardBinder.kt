package com.spike.lockschedule.lockscreen

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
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
import kotlin.math.abs

class LockCardBinder(
    private val context: Context,
    private val rootView: View,
    private val onUserDismiss: () -> Unit,
    private val onAllDoneDismiss: () -> Unit,
    private val onRequestUnlock: () -> Unit,
    private val onToggleCompact: ((Boolean) -> Unit)? = null
) {
    private val handler = Handler(Looper.getMainLooper())
    private val cardRoot: LinearLayout = rootView.findViewById(R.id.cardGlassRoot)
    private val pillLayout: LinearLayout = rootView.findViewById(R.id.layoutGlassPill)
    private val tvPillText: TextView = rootView.findViewById(R.id.tvGlassPillText)
    private val ivPillArrow: ImageView = rootView.findViewById(R.id.ivGlassPillArrow)
    private val headerLayout: View = rootView.findViewById(R.id.layoutGlassHeader)
    private val tvTitle: TextView = rootView.findViewById(R.id.tvGlassTitle)
    private val tvCount: TextView = rootView.findViewById(R.id.tvGlassCount)
    private val btnSync: ImageView = rootView.findViewById(R.id.btnGlassSync)
    private val btnPrivacy: ImageView = rootView.findViewById(R.id.btnGlassPrivacy)
    private val btnClose: ImageView = rootView.findViewById(R.id.btnGlassClose)
    private val pbProgress: ProgressBar = rootView.findViewById(R.id.pbGlassProgress)
    private val tvPrivacy: TextView = rootView.findViewById(R.id.tvGlassPrivacy)
    private val tvAllDone: TextView = rootView.findViewById(R.id.tvGlassAllDone)
    private val scrollView: ScrollView = rootView.findViewById(R.id.scrollGlassTasks)
    private val rowsContainer: LinearLayout = rootView.findViewById(R.id.containerGlassRows)

    private var dragStartX = 0f
    private var dragging = false
    private var allDoneRunnable: Runnable? = null

    init {
        attachSwipeToDismiss(headerLayout)
        btnClose.setOnClickListener {
            rootView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onUserDismiss()
        }
        btnSync.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            it.animate().rotationBy(360f).setDuration(600L).start()
            SyncScheduler.schedulePendingUpload(context, delayMs = 0L)
        }
        tvTitle.setOnClickListener {
            if (onToggleCompact != null) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggleCompact.invoke(true)
            }
        }
        pillLayout.setOnClickListener {
            if (onToggleCompact != null) {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggleCompact.invoke(false)
            }
        }
    }

    fun bind(isPreview: Boolean = false, compactPill: Boolean = false): Int {
        allDoneRunnable?.let { handler.removeCallbacks(it) }
        allDoneRunnable = null

        val repo = ScheduleRepository(context)
        val prefs = repo.prefs
        val isDarkGlass = prefs.lockCardGlassStyle == PrefsStore.GLASS_DARK
        val density = context.resources.displayMetrics.density
        val alpha = ((prefs.lockCardOpacityPercent.coerceIn(35, 92) / 100f) * 255f).toInt().coerceIn(85, 240)
        val glassBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 26f * density
            if (isDarkGlass) {
                setColor(Color.argb(alpha, 0x16, 0x1C, 0x28))
                setStroke((1f * density).toInt().coerceAtLeast(1), Color.argb(0x38, 0xFF, 0xFF, 0xFF))
            } else {
                setColor(Color.argb(alpha, 0xF5, 0xF7, 0xFB))
                setStroke((1f * density).toInt().coerceAtLeast(1), Color.argb(0x33, 0x19, 0x1C, 0x20))
            }
        }
        cardRoot.background = glassBg
        val titleColor = if (isDarkGlass) Color.parseColor("#F5F7FA") else Color.parseColor("#191C20")
        val mutedColor = if (isDarkGlass) Color.parseColor("#9AA6BA") else Color.parseColor("#626B78")
        val doneColor = if (isDarkGlass) Color.parseColor("#6F7C91") else Color.parseColor("#A0A8B5")
        val countTextColor = if (isDarkGlass) Color.parseColor("#83E2C2") else Color.parseColor("#15803D")

        tvTitle.setTextColor(titleColor)
        tvCount.setTextColor(countTextColor)
        tvPrivacy.setTextColor(mutedColor)
        tvPillText.setTextColor(titleColor)
        ivPillArrow.setColorFilter(mutedColor)
        btnSync.setColorFilter(mutedColor)
        btnPrivacy.setColorFilter(if (prefs.privacyMode && !isPreview) countTextColor else mutedColor)
        btnClose.setColorFilter(mutedColor)
        btnSync.visibility = if (prefs.syncEnabled) View.VISIBLE else View.GONE

        val items = repo.loadTodayItems()
        val remaining = items.count { !it.isCompleted }
        val total = items.size

        if (compactPill && !isPreview) {
            cardRoot.setPadding(0, 0, 0, 0)
            pillLayout.visibility = View.VISIBLE
            headerLayout.visibility = View.GONE
            pbProgress.visibility = View.GONE
            tvPrivacy.visibility = View.GONE
            tvAllDone.visibility = View.GONE
            scrollView.visibility = View.GONE
            tvPillText.text = when {
                prefs.privacyMode && remaining > 0 -> context.getString(R.string.lock_pill_privacy, remaining)
                remaining > 0 -> context.getString(R.string.lock_pill_remaining, remaining)
                else -> context.getString(R.string.lock_pill_done)
            }
            return total
        }

        val padH = (18 * density).toInt()
        val padTop = (16 * density).toInt()
        val padBot = (14 * density).toInt()
        cardRoot.setPadding(padH, padTop, padH, padBot)
        pillLayout.visibility = View.GONE
        headerLayout.visibility = View.VISIBLE

        tvCount.text = if (remaining > 0) "$remaining" else "✓"
        tvCount.visibility = if (total > 0 || isPreview) View.VISIBLE else View.GONE
        updateProgressLine(total, remaining, prefs.privacyMode && !isPreview)

        val privacy = prefs.privacyMode && !isPreview
        btnPrivacy.setImageResource(if (privacy) R.drawable.ic_eye_off else R.drawable.ic_eye)
        btnPrivacy.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (prefs.privacyMode) {
                // Never reveal hidden titles without unlocking
                onRequestUnlock()
            } else {
                prefs.privacyMode = true
                LockNotificationManager.refresh(context)
                bind(isPreview = false)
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
            tvAllDone.setTextColor(countTextColor)
        } else {
            tvAllDone.visibility = View.GONE
        }
        scrollView.visibility = View.VISIBLE

        val maxListHeight = (228 * density).toInt()
        scrollView.post {
            val lp = scrollView.layoutParams
            if (rowsContainer.height > maxListHeight) {
                lp.height = maxListHeight
            } else {
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            }
            scrollView.layoutParams = lp
        }

        val displayItems: List<TodayItem> = if (items.isNotEmpty()) {
            items
        } else if (isPreview) {
            listOf(
                TodayItem("preview:1", null, null, "预览：早间阅读 30 分钟", "08:00", true, false, false),
                TodayItem("preview:2", null, null, "预览：提交项目进度", "14:30", false, false, false),
                TodayItem("preview:3", null, null, "预览：晚间运动打卡", "20:00", true, false, false)
            )
        } else {
            emptyList()
        }

        rowsContainer.removeAllViews()
        val inflater = LayoutInflater.from(context)
        for (item in displayItems) {
            val row = inflater.inflate(R.layout.item_lock_glass_row, rowsContainer, false)
            val ivCheck = row.findViewById<ImageView>(R.id.ivGlassCheck)
            val tvRowTitle = row.findViewById<TextView>(R.id.tvGlassRowTitle)
            val tvRowTime = row.findViewById<TextView>(R.id.tvGlassRowTime)

            tvRowTitle.text = item.title
            if (item.timeLabel.isNotEmpty()) {
                tvRowTime.visibility = View.VISIBLE
                tvRowTime.text = item.timeLabel
                tvRowTime.setTextColor(if (item.isCompleted) doneColor else mutedColor)
            } else {
                tvRowTime.visibility = View.GONE
            }

            applyRowStyle(ivCheck, tvRowTitle, item.isCompleted, titleColor, doneColor, isDarkGlass, animate = false)

            row.setOnClickListener {
                if (item.key.startsWith("preview:")) return@setOnClickListener
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                val nowDone = repo.toggleItem(item)
                applyRowStyle(ivCheck, tvRowTitle, nowDone, titleColor, doneColor, isDarkGlass, animate = true)
                if (item.timeLabel.isNotEmpty()) {
                    tvRowTime.setTextColor(if (nowDone) doneColor else mutedColor)
                }

                val updatedItems = repo.loadTodayItems()
                val newRemaining = updatedItems.count { t -> !t.isCompleted }
                tvCount.text = if (newRemaining > 0) "$newRemaining" else "✓"
                updateProgressLine(updatedItems.size, newRemaining, prefs.privacyMode)
                if (!prefs.autoHideWhenAllDone && newRemaining == 0 && updatedItems.isNotEmpty()) {
                    tvAllDone.visibility = View.VISIBLE
                    tvAllDone.setTextColor(countTextColor)
                } else {
                    tvAllDone.visibility = View.GONE
                }

                LockNotificationManager.refresh(context)
                SyncScheduler.schedulePendingUpload(context)
                context.sendBroadcast(
                    Intent(NotificationActionReceiver.ACTION_DATA_CHANGED).setPackage(context.packageName)
                )

                if (prefs.autoHideWhenAllDone && newRemaining == 0 && updatedItems.isNotEmpty()) {
                    val r = Runnable { onAllDoneDismiss() }
                    allDoneRunnable = r
                    handler.postDelayed(r, 340L)
                } else {
                    allDoneRunnable?.let { prev -> handler.removeCallbacks(prev) }
                    allDoneRunnable = null
                }
            }

            rowsContainer.addView(row)
        }

        return total
    }

    fun release() {
        allDoneRunnable?.let { handler.removeCallbacks(it) }
        allDoneRunnable = null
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
            ivCheck.setImageResource(R.drawable.ic_lock_checked_mint)
            tvRowTitle.paintFlags = tvRowTitle.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            tvRowTitle.setTextColor(doneColor)
            tvRowTitle.alpha = 0.72f
        } else {
            ivCheck.setImageResource(if (isDarkGlass) R.drawable.ic_lock_circle_dark else R.drawable.ic_circle_outline)
            tvRowTitle.paintFlags = tvRowTitle.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            tvRowTitle.setTextColor(titleColor)
            tvRowTitle.alpha = 1f
        }
        if (animate) {
            ivCheck.animate().cancel()
            ivCheck.scaleX = 0.78f
            ivCheck.scaleY = 0.78f
            ivCheck.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(200L)
                .setInterpolator(OvershootInterpolator(2.2f))
                .start()
        }
    }

    private fun attachSwipeToDismiss(handleView: View) {
        val thresholdPx = 72f * context.resources.displayMetrics.density
        handleView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartX
                    if (abs(dx) > 16f) dragging = true
                    if (dragging) {
                        cardRoot.translationX = dx
                        cardRoot.alpha = (1f - (abs(dx) / (thresholdPx * 2.2f))).coerceIn(0.35f, 1f)
                    }
                    dragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return@setOnTouchListener false
                    val dx = event.rawX - dragStartX
                    if (abs(dx) >= thresholdPx) {
                        val dir = if (dx > 0) 1f else -1f
                        cardRoot.animate()
                            .translationX(dir * cardRoot.width.coerceAtLeast(300))
                            .alpha(0f)
                            .setDuration(160L)
                            .withEndAction {
                                cardRoot.translationX = 0f
                                cardRoot.alpha = 1f
                                onUserDismiss()
                            }
                            .start()
                    } else {
                        cardRoot.animate().translationX(0f).alpha(1f).setDuration(160L).start()
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }
}
