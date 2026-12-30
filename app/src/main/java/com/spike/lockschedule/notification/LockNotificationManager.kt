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
import com.spike.lockschedule.lockscreen.LockDisplayCoordinator
import com.spike.lockschedule.ui.MainActivity
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil

object LockNotificationManager {
    private const val LEGACY_CHANNEL_ID = "lock_schedule_card_v1"
    const val CHANNEL_ID = "lock_schedule_card_v2"
    const val NOTIFICATION_ID = 1001
    private const val PAGE_SIZE = 4

    private val ROW_IDS = intArrayOf(R.id.row_0, R.id.row_1, R.id.row_2, R.id.row_3)
    private val CHECK_IDS = intArrayOf(R.id.check_0, R.id.check_1, R.id.check_2, R.id.check_3)
    private val TITLE_IDS = intArrayOf(R.id.title_0, R.id.title_1, R.id.title_2, R.id.title_3)
    private val TIME_IDS = intArrayOf(R.id.time_0, R.id.time_1, R.id.time_2, R.id.time_3)

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Remove legacy v1 channel so upgraded installs receive non-silent high-visibility defaults.
        if (nm.getNotificationChannel(LEGACY_CHANNEL_ID) != null) {
            runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        }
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
            setBypassDnd(false)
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
        return ch.importance >= NotificationManager.IMPORTANCE_DEFAULT &&
            ch.lockscreenVisibility != Notification.VISIBILITY_SECRET
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID)
    }

    fun shouldKeepAlive(context: Context): Boolean {
        val repo = ScheduleRepository(context)
        val prefs = repo.prefs
        if (!prefs.lockCardEnabled || !hasNotificationPermission(context)) return false
        val items = repo.loadTodayItems()
        val total = items.size
        val remaining = items.count { !it.isCompleted }
        return LockDisplayCoordinator.hasVisibleLockContent(total, remaining, prefs.autoHideWhenAllDone)
    }

    fun refresh(context: Context, forceRepost: Boolean = false) {
        val notif = buildNotification(context)
        if (notif == null) {
            cancel(context)
            return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            if (forceRepost && !LockCardKeepAliveService.isRunning) {
                nm.cancel(NOTIFICATION_ID)
            }
            nm.notify(NOTIFICATION_ID, notif)
        } catch (_: SecurityException) {
            // Permission revoked mid-call
        }
    }

    fun buildTransientForegroundNotification(context: Context): Notification {
        ensureChannel(context)
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_check)
            .setContentTitle(context.getString(R.string.app_name))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    fun buildNotification(context: Context): Notification? {
        val repo = ScheduleRepository(context)
        val prefs = repo.prefs

        if (!prefs.lockCardEnabled) {
            return null
        }

        ensureChannel(context)
        if (!hasNotificationPermission(context)) {
            return null
        }

        val todayStr = repo.todayKey()
        val items = repo.loadTodayItems()
        val total = items.size
        val remaining = items.count { !it.isCompleted }

        if (!LockDisplayCoordinator.hasVisibleLockContent(total, remaining, prefs.autoHideWhenAllDone)) {
            return null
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
        val motto = if (privacy) "" else prefs.lockCardMotto.trim()
        val showSyncBtn = prefs.isSyncConfigured(context)
        val collapsed = buildCollapsedView(
            context, items, remaining, total, privacy, motto, todayStr, contentPendingIntent
        )
        val expanded = buildExpandedView(
            context, items, remaining, total, currentPage, totalPages, privacy, motto, showSyncBtn, todayStr, contentPendingIntent
        )

        val nextMidnightMs = LocalDate.now()
            .plusDays(1)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val timeoutMs = (nextMidnightMs - System.currentTimeMillis()).coerceAtLeast(60_000L)

        // Intentionally omit setSilent(true) and use CATEGORY_REMINDER + sortKey="0000"
        // so OEM lock screens (e.g. ColorOS) keep the card elevated instead of folding it into Silent.
        // Sound and vibration remain completely off at the NotificationChannel level.
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_check)
            .setColor(ContextCompat.getColor(context, R.color.accent))
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(false)
            .setAutoCancel(false)
            .setSortKey("0000")
            .setTimeoutAfter(timeoutMs)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
    }

    private fun buildCollapsedView(
        context: Context,
        items: List<TodayItem>,
        remaining: Int,
        total: Int,
        privacy: Boolean,
        motto: String,
        todayStr: String,
        openAppPendingIntent: PendingIntent
    ): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.notif_schedule_collapsed)

        if (motto.isNotEmpty()) {
            rv.setViewVisibility(R.id.tv_collapsed_motto, View.VISIBLE)
            rv.setTextViewText(R.id.tv_collapsed_motto, motto)
        } else {
            rv.setViewVisibility(R.id.tv_collapsed_motto, View.GONE)
        }

        if (privacy) {
            rv.setViewVisibility(R.id.btn_collapsed_check, View.GONE)
            rv.setViewVisibility(R.id.tv_collapsed_time, View.GONE)
            rv.setViewVisibility(R.id.tv_collapsed_count_pill, View.GONE)
            rv.setTextViewText(
                R.id.tv_collapsed_title,
                if (remaining > 0) {
                    context.getString(R.string.notif_privacy_title_remaining, remaining)
                } else {
                    context.getString(R.string.notif_header_all_done_short, total)
                }
            )
            rv.setTextColor(R.id.tv_collapsed_title, ContextCompat.getColor(context, R.color.notif_text_primary))
            rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.VISIBLE)
            rv.setTextViewText(R.id.tv_collapsed_subtitle, context.getString(R.string.notif_privacy_unlock_hint))
            rv.setOnClickPendingIntent(R.id.layout_collapsed_text, openAppPendingIntent)
            rv.setImageViewResource(R.id.btn_collapsed_privacy, R.drawable.ic_eye_off)
            rv.setOnClickPendingIntent(R.id.btn_collapsed_privacy, openAppPendingIntent)
            return rv
        }

        rv.setImageViewResource(R.id.btn_collapsed_privacy, R.drawable.ic_eye)
        rv.setOnClickPendingIntent(
            R.id.btn_collapsed_privacy,
            actionPendingIntent(context, NotificationActionReceiver.ACTION_ENABLE_PRIVACY, todayStr, "privacy_collapsed", 202)
        )
        rv.setOnClickPendingIntent(R.id.layout_collapsed_text, openAppPendingIntent)

        val firstPending = items.firstOrNull { !it.isCompleted }
        if (firstPending != null) {
            rv.setViewVisibility(R.id.btn_collapsed_check, View.VISIBLE)
            rv.setImageViewResource(R.id.btn_collapsed_check, R.drawable.ic_circle_outline)
            rv.setOnClickPendingIntent(
                R.id.btn_collapsed_check,
                actionPendingIntent(
                    context,
                    NotificationActionReceiver.ACTION_COMPLETE_ITEM,
                    todayStr,
                    firstPending.key,
                    220
                )
            )
            rv.setTextViewText(R.id.tv_collapsed_title, firstPending.title)
            rv.setTextColor(R.id.tv_collapsed_title, ContextCompat.getColor(context, R.color.notif_text_primary))

            if (firstPending.timeLabel.isNotBlank()) {
                rv.setViewVisibility(R.id.tv_collapsed_time, View.VISIBLE)
                rv.setTextViewText(R.id.tv_collapsed_time, firstPending.timeLabel)
            } else {
                rv.setViewVisibility(R.id.tv_collapsed_time, View.GONE)
            }

            if (remaining > 1) {
                rv.setViewVisibility(R.id.tv_collapsed_count_pill, View.VISIBLE)
                rv.setTextViewText(R.id.tv_collapsed_count_pill, "+${remaining - 1}")
            } else {
                rv.setViewVisibility(R.id.tv_collapsed_count_pill, View.GONE)
            }

            rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.GONE)
        } else {
            rv.setViewVisibility(R.id.btn_collapsed_check, View.VISIBLE)
            rv.setImageViewResource(R.id.btn_collapsed_check, R.drawable.ic_check_circle_filled)
            rv.setOnClickPendingIntent(R.id.btn_collapsed_check, openAppPendingIntent)
            rv.setTextViewText(R.id.tv_collapsed_title, context.getString(R.string.notif_header_all_done_short, total))
            rv.setTextColor(R.id.tv_collapsed_title, ContextCompat.getColor(context, R.color.done_green))
            rv.setViewVisibility(R.id.tv_collapsed_time, View.GONE)
            rv.setViewVisibility(R.id.tv_collapsed_count_pill, View.GONE)
            rv.setViewVisibility(R.id.tv_collapsed_subtitle, View.VISIBLE)
            rv.setTextViewText(R.id.tv_collapsed_subtitle, context.getString(R.string.notif_all_done_sub))
        }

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
        motto: String,
        showSyncBtn: Boolean,
        todayStr: String,
        openAppPendingIntent: PendingIntent
    ): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.notif_schedule_expanded)
        val done = total - remaining
        val progressPercent = if (total > 0) ((done * 100f) / total).toInt().coerceIn(0, 100) else 0

        if (motto.isNotEmpty()) {
            rv.setViewVisibility(R.id.tv_expanded_motto, View.VISIBLE)
            rv.setTextViewText(R.id.tv_expanded_motto, motto)
        } else {
            rv.setViewVisibility(R.id.tv_expanded_motto, View.GONE)
        }

        val headerText = if (remaining > 0) {
            context.getString(R.string.notif_expanded_header_clean, remaining)
        } else {
            context.getString(R.string.notif_header_all_done_short, total)
        }
        rv.setTextViewText(R.id.tv_expanded_header, headerText)
        rv.setTextColor(
            R.id.tv_expanded_header,
            ContextCompat.getColor(context, if (remaining == 0) R.color.done_green else R.color.notif_text_muted)
        )

        if (total > 0) {
            rv.setViewVisibility(R.id.tv_expanded_fraction, View.VISIBLE)
            rv.setTextViewText(R.id.tv_expanded_fraction, "$done/$total")
        } else {
            rv.setViewVisibility(R.id.tv_expanded_fraction, View.GONE)
        }

        rv.setProgressBar(R.id.pb_notif_progress, 100, progressPercent, false)

        if (showSyncBtn) {
            rv.setViewVisibility(R.id.btn_notif_sync, View.VISIBLE)
            rv.setOnClickPendingIntent(
                R.id.btn_notif_sync,
                actionPendingIntent(context, NotificationActionReceiver.ACTION_SYNC_NOW, todayStr, "sync", 205)
            )
        } else {
            rv.setViewVisibility(R.id.btn_notif_sync, View.GONE)
        }

        if (privacy) {
            rv.setImageViewResource(R.id.btn_privacy, R.drawable.ic_eye_off)
            rv.setOnClickPendingIntent(R.id.btn_privacy, openAppPendingIntent)
            rv.setViewVisibility(R.id.tv_privacy_placeholder, View.VISIBLE)
            rv.setOnClickPendingIntent(R.id.tv_privacy_placeholder, openAppPendingIntent)
            rv.setViewVisibility(R.id.layout_rows, View.GONE)
            rv.setViewVisibility(R.id.layout_pager, View.GONE)
            return rv
        }

        rv.setImageViewResource(R.id.btn_privacy, R.drawable.ic_eye)
        rv.setOnClickPendingIntent(
            R.id.btn_privacy,
            actionPendingIntent(context, NotificationActionReceiver.ACTION_ENABLE_PRIVACY, todayStr, "privacy_expanded", 201)
        )
        rv.setViewVisibility(R.id.tv_privacy_placeholder, View.GONE)
        rv.setViewVisibility(R.id.layout_rows, View.VISIBLE)

        val start = page * PAGE_SIZE
        val pageItems = items.drop(start).take(PAGE_SIZE)

        val primaryColor = ContextCompat.getColor(context, R.color.notif_text_primary)
        val mutedColor = ContextCompat.getColor(context, R.color.notif_text_muted)

        for (i in 0 until PAGE_SIZE) {
            if (i < pageItems.size) {
                val item = pageItems[i]
                rv.setViewVisibility(ROW_IDS[i], View.VISIBLE)
                rv.setImageViewResource(
                    CHECK_IDS[i],
                    if (item.isCompleted) R.drawable.ic_check_circle_filled else R.drawable.ic_circle_outline
                )
                if (item.isCompleted) {
                    val span = SpannableString(item.title).apply {
                        setSpan(StrikethroughSpan(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    rv.setTextViewText(TITLE_IDS[i], span)
                    rv.setTextColor(TITLE_IDS[i], mutedColor)
                } else {
                    rv.setTextViewText(TITLE_IDS[i], item.title)
                    rv.setTextColor(TITLE_IDS[i], primaryColor)
                }

                if (item.timeLabel.isNotBlank()) {
                    rv.setViewVisibility(TIME_IDS[i], View.VISIBLE)
                    rv.setTextViewText(TIME_IDS[i], item.timeLabel)
                } else {
                    rv.setViewVisibility(TIME_IDS[i], View.GONE)
                }

                rv.setOnClickPendingIntent(
                    ROW_IDS[i],
                    actionPendingIntent(
                        context,
                        NotificationActionReceiver.ACTION_TOGGLE_ITEM,
                        todayStr,
                        item.key,
                        300 + start + i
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
