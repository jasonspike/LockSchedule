package com.spike.lockschedule.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.spike.lockschedule.R
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.data.TodayItem
import com.spike.lockschedule.lockscreen.LockOverlayAccessibilityService
import com.spike.lockschedule.ui.MainActivity
import kotlin.math.ceil

object LockNotificationManager {
    const val CHANNEL_ID = "lock_schedule_card_v1"
    const val NOTIFICATION_ID = 1001
    private const val PAGE_SIZE = 4

    private val ROW_IDS = intArrayOf(R.id.row_0, R.id.row_1, R.id.row_2, R.id.row_3)
    private val CHECK_IDS = intArrayOf(R.id.check_0, R.id.check_1, R.id.check_2, R.id.check_3)
    private val TITLE_IDS = intArrayOf(R.id.title_0, R.id.title_1, R.id.title_2, R.id.title_3)
    private val TIME_IDS = intArrayOf(R.id.time_0, R.id.time_1, R.id.time_2, R.id.time_3)

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_desc)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isChannelHealthy(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = nm.getNotificationChannel(CHANNEL_ID) ?: return false
        return ch.importance >= NotificationManager.IMPORTANCE_LOW
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID)
    }

    fun refresh(context: Context) {
        ensureChannel(context)
        val repo = ScheduleRepository(context)
        val prefs = repo.prefs

        if (!prefs.lockCardEnabled || !hasNotificationPermission(context)) {
            cancel(context)
            return
        }

        // Hide duplicate notification card when an active glass card mode is handling lock screen
        val modeActive = (prefs.lockDisplayMode == com.spike.lockschedule.data.PrefsStore.MODE_ACCESSIBILITY_OVERLAY &&
            LockOverlayAccessibilityService.isRunning()) ||
            prefs.lockDisplayMode == com.spike.lockschedule.data.PrefsStore.MODE_LOCK_ACTIVITY
        if (modeActive && !prefs.lockCardAllowNotifFallback) {
            cancel(context)
            return
        }

        val todayStr = repo.todayKey()
        val items = repo.loadTodayItems()
        val total = items.size
        val remaining = items.count { !it.isCompleted }

        if (total == 0 || (prefs.autoHideWhenAllDone && remaining == 0)) {
            cancel(context)
            return
        }

        val totalPages = ceil(total / PAGE_SIZE.toDouble()).toInt().coerceAtLeast(1)
        val currentPage = prefs.notifPage.coerceIn(0, totalPages - 1)
        if (currentPage != prefs.notifPage) {
            prefs.notifPage = currentPage
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val privacy = prefs.privacyMode
        val showSyncBtn = prefs.syncEnabled
        val collapsed = buildCollapsedView(
            context, items, remaining, total, privacy, todayStr, contentPendingIntent
        )
        val expanded = buildExpandedView(
            context, items, remaining, total, currentPage, totalPages, privacy, showSyncBtn, todayStr, contentPendingIntent
        )

        val nextMidnightMs = java.time.LocalDate.now()
            .plusDays(1)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val timeoutMs = (nextMidnightMs - System.currentTimeMillis()).coerceAtLeast(60_000L)

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_check)
            .setColor(ContextCompat.getColor(context, R.color.accent))
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setAutoCancel(false)
            .setTimeoutAfter(timeoutMs)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked mid-call
        }
    }

    private fun buildCollapsedView(
        context: Context,
        items: List<TodayItem>,
        remaining: Int,
        total: Int,
        privacy: Boolean,
        todayStr: String,
        openAppPendingIntent: PendingIntent
    ): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.notif_schedule_collapsed)

        if (privacy) {
            rv.setViewVisibility(R.id.btn_collapsed_check, View.GONE)
            rv.setTextViewText(
                R.id.tv_collapsed_title,
                if (remaining > 0) {
                    context.getString(R.string.notif_privacy_title_remaining, remaining)
                } else {
                    context.getString(R.string.notif_header_all_done_short, total)
                }
            )
            rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.VISIBLE)
            rv.setTextViewText(R.id.tv_collapsed_subtitle, context.getString(R.string.notif_privacy_unlock_hint))
            rv.setImageViewResource(R.id.btn_collapsed_privacy, R.drawable.ic_eye_off)
            // Unlock required to turn off privacy mode
            rv.setOnClickPendingIntent(R.id.btn_collapsed_privacy, openAppPendingIntent)
            rv.setOnClickPendingIntent(R.id.layout_collapsed_text, openAppPendingIntent)
            return rv
        }

        val next = items.firstOrNull { !it.isCompleted }
        if (next != null) {
            rv.setViewVisibility(R.id.btn_collapsed_check, View.VISIBLE)
            rv.setImageViewResource(R.id.btn_collapsed_check, R.drawable.ic_circle_outline)
            rv.setTextViewText(R.id.tv_collapsed_title, next.title)

            val metaParts = mutableListOf<String>()
            if (next.timeLabel.isNotEmpty()) metaParts.add(next.timeLabel)
            if (remaining > 1) metaParts.add(context.getString(R.string.notif_remaining_short, remaining))
            if (metaParts.isNotEmpty()) {
                rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.VISIBLE)
                rv.setTextViewText(R.id.tv_collapsed_subtitle, metaParts.joinToString(" · "))
            } else {
                rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.GONE)
            }

            rv.setOnClickPendingIntent(
                R.id.btn_collapsed_check,
                actionPendingIntent(
                    context = context,
                    actionName = NotificationActionReceiver.ACTION_COMPLETE_ITEM,
                    todayStr = todayStr,
                    itemKey = next.key,
                    requestCode = 400
                )
            )
            rv.setOnClickPendingIntent(R.id.layout_collapsed_text, openAppPendingIntent)
        } else {
            rv.setViewVisibility(R.id.btn_collapsed_check, View.GONE)
            rv.setTextViewText(
                R.id.tv_collapsed_title,
                context.getString(R.string.notif_header_all_done_short, total)
            )
            rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.VISIBLE)
            rv.setTextViewText(R.id.tv_collapsed_subtitle, context.getString(R.string.notif_all_done_sub))
            rv.setOnClickPendingIntent(R.id.layout_collapsed_text, openAppPendingIntent)
        }

        rv.setImageViewResource(R.id.btn_collapsed_privacy, R.drawable.ic_eye)
        rv.setOnClickPendingIntent(
            R.id.btn_collapsed_privacy,
            actionPendingIntent(context, NotificationActionReceiver.ACTION_ENABLE_PRIVACY, todayStr, "privacy", 201)
        )
        return rv
    }

    private fun buildExpandedView(
        context: Context,
        items: List<TodayItem>,
        remaining: Int,
        total: Int,
        page: Int,
        totalPages: Int,
        privacy: Boolean,
        showSyncBtn: Boolean,
        todayStr: String,
        openAppPendingIntent: PendingIntent
    ): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.notif_schedule_expanded)
        val done = total - remaining
        val header = if (remaining > 0) {
            context.getString(R.string.notif_expanded_header, remaining, done, total)
        } else {
            context.getString(R.string.notif_header_all_done_short, total)
        }
        rv.setTextViewText(R.id.tv_expanded_header, header)
        if (showSyncBtn) {
            rv.setViewVisibility(R.id.btn_notif_sync, View.VISIBLE)
            rv.setOnClickPendingIntent(
                R.id.btn_notif_sync,
                actionPendingIntent(context, NotificationActionReceiver.ACTION_SYNC_NOW, todayStr, "sync", 205)
            )
        } else {
            rv.setViewVisibility(R.id.btn_notif_sync, View.GONE)
        }
        rv.setImageViewResource(
            R.id.btn_privacy,
            if (privacy) R.drawable.ic_eye_off else R.drawable.ic_eye
        )
        rv.setOnClickPendingIntent(
            R.id.btn_privacy,
            if (privacy) {
                openAppPendingIntent
            } else {
                actionPendingIntent(context, NotificationActionReceiver.ACTION_ENABLE_PRIVACY, todayStr, "privacy", 202)
            }
        )

        if (privacy) {
            rv.setViewVisibility(R.id.layout_rows, View.GONE)
            rv.setViewVisibility(R.id.layout_pager, View.GONE)
            rv.setViewVisibility(R.id.tv_privacy_placeholder, View.VISIBLE)
            rv.setOnClickPendingIntent(R.id.tv_privacy_placeholder, openAppPendingIntent)
            return rv
        }

        rv.setViewVisibility(R.id.tv_privacy_placeholder, View.GONE)
        rv.setViewVisibility(R.id.layout_rows, View.VISIBLE)

        val start = page * PAGE_SIZE
        val slice = items.subList(start, minOf(start + PAGE_SIZE, items.size))
        val textPrimary = ContextCompat.getColor(context, R.color.notif_text_primary)
        val textMuted = ContextCompat.getColor(context, R.color.notif_text_muted)

        for (i in 0 until PAGE_SIZE) {
            if (i < slice.size) {
                val item = slice[i]
                rv.setViewVisibility(ROW_IDS[i], View.VISIBLE)
                rv.setImageViewResource(
                    CHECK_IDS[i],
                    if (item.isCompleted) R.drawable.ic_check_circle_filled else R.drawable.ic_circle_outline
                )
                val styledTitle: CharSequence = if (item.isCompleted) {
                    SpannableString(item.title).apply {
                        setSpan(StrikethroughSpan(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else {
                    item.title
                }
                rv.setTextViewText(TITLE_IDS[i], styledTitle)
                rv.setTextColor(TITLE_IDS[i], if (item.isCompleted) textMuted else textPrimary)

                if (item.timeLabel.isNotEmpty()) {
                    rv.setViewVisibility(TIME_IDS[i], View.VISIBLE)
                    rv.setTextViewText(TIME_IDS[i], item.timeLabel)
                    rv.setTextColor(TIME_IDS[i], textMuted)
                } else {
                    rv.setViewVisibility(TIME_IDS[i], View.GONE)
                }

                rv.setOnClickPendingIntent(
                    ROW_IDS[i],
                    actionPendingIntent(
                        context = context,
                        actionName = NotificationActionReceiver.ACTION_TOGGLE_ITEM,
                        todayStr = todayStr,
                        itemKey = item.key,
                        requestCode = 300 + i
                    )
                )
            } else {
                rv.setViewVisibility(ROW_IDS[i], View.GONE)
            }
        }

        if (totalPages > 1) {
            rv.setViewVisibility(R.id.layout_pager, View.VISIBLE)
            rv.setTextViewText(R.id.tv_page_indicator, "${page + 1} / $totalPages")
            rv.setOnClickPendingIntent(
                R.id.btn_prev_page,
                actionPendingIntent(context, NotificationActionReceiver.ACTION_PREV_PAGE, todayStr, "prev_$page", 210)
            )
            rv.setOnClickPendingIntent(
                R.id.btn_next_page,
                actionPendingIntent(context, NotificationActionReceiver.ACTION_NEXT_PAGE, todayStr, "next_$page", 211)
            )
            rv.setInt(R.id.btn_prev_page, "setImageAlpha", if (page > 0) 255 else 85)
            rv.setInt(R.id.btn_next_page, "setImageAlpha", if (page < totalPages - 1) 255 else 85)
        } else {
            rv.setViewVisibility(R.id.layout_pager, View.GONE)
        }

        return rv
    }

    private fun actionPendingIntent(
        context: Context,
        actionName: String,
        todayStr: String,
        itemKey: String,
        requestCode: Int
    ): PendingIntent {
        val safeKey = Uri.encode(itemKey)
        val intent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = actionName
            data = Uri.parse("lockschedule://action/$actionName/$todayStr/$safeKey")
            putExtra(NotificationActionReceiver.EXTRA_TARGET_DATE, todayStr)
            putExtra(NotificationActionReceiver.EXTRA_ITEM_KEY, itemKey)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
