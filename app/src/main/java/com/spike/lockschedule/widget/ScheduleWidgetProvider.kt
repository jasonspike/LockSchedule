package com.spike.lockschedule.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.spike.lockschedule.R
import com.spike.lockschedule.data.ScheduleRepository
import com.spike.lockschedule.notification.NotificationActionReceiver
import com.spike.lockschedule.ui.MainActivity
import java.time.DayOfWeek
import java.time.LocalDate

class ScheduleWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val views = buildViews(context)
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    companion object {
        private const val MAX_ROWS = 4
        private val ROW_IDS = intArrayOf(
            R.id.widget_row_0, R.id.widget_row_1, R.id.widget_row_2, R.id.widget_row_3
        )
        private val CHECK_IDS = intArrayOf(
            R.id.widget_check_0, R.id.widget_check_1, R.id.widget_check_2, R.id.widget_check_3
        )
        private val TITLE_IDS = intArrayOf(
            R.id.widget_title_0, R.id.widget_title_1, R.id.widget_title_2, R.id.widget_title_3
        )
        private val TIME_IDS = intArrayOf(
            R.id.widget_time_0, R.id.widget_time_1, R.id.widget_time_2, R.id.widget_time_3
        )

        fun refreshAll(context: Context) {
            runCatching {
                val appCtx = context.applicationContext
                val mgr = AppWidgetManager.getInstance(appCtx) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(appCtx, ScheduleWidgetProvider::class.java))
                if (ids.isEmpty()) return
                val views = buildViews(appCtx)
                for (id in ids) {
                    mgr.updateAppWidget(id, views)
                }
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_schedule_card)
            val repo = ScheduleRepository(context)
            val prefs = repo.prefs
            val today = LocalDate.now()
            val todayStr = repo.todayKey()
            val items = repo.loadTodayItems()
            val total = items.size
            val remaining = items.count { !it.isCompleted }
            val done = total - remaining
            val privacy = prefs.privacyMode

            val week = when (today.dayOfWeek) {
                DayOfWeek.MONDAY -> "周一"
                DayOfWeek.TUESDAY -> "周二"
                DayOfWeek.WEDNESDAY -> "周三"
                DayOfWeek.THURSDAY -> "周四"
                DayOfWeek.FRIDAY -> "周五"
                DayOfWeek.SATURDAY -> "周六"
                DayOfWeek.SUNDAY -> "周日"
                else -> ""
            }
            rv.setTextViewText(R.id.tv_widget_date, "${today.monthValue}月${today.dayOfMonth}日 $week")

            val motto = if (privacy) "" else prefs.lockCardMotto.trim()
            if (motto.isNotEmpty()) {
                rv.setViewVisibility(R.id.tv_widget_motto, View.VISIBLE)
                rv.setTextViewText(R.id.tv_widget_motto, motto)
            } else {
                rv.setViewVisibility(R.id.tv_widget_motto, View.GONE)
            }

            val countText = when {
                total == 0 -> context.getString(R.string.widget_count_empty)
                remaining == 0 -> context.getString(R.string.widget_count_done)
                else -> context.getString(R.string.widget_count_remaining, remaining)
            }
            rv.setTextViewText(R.id.tv_widget_count, countText)
            rv.setTextColor(
                R.id.tv_widget_count,
                ContextCompat.getColor(
                    context,
                    if (total > 0 && remaining == 0) R.color.done_green else R.color.text_secondary
                )
            )

            val progressPercent = if (total > 0) ((done * 100f) / total).toInt().coerceIn(0, 100) else 0
            rv.setProgressBar(R.id.pb_widget_progress, 100, progressPercent, false)

            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPi = PendingIntent.getActivity(
                context,
                500,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            rv.setOnClickPendingIntent(R.id.widget_root, openAppPi)
            rv.setOnClickPendingIntent(R.id.btn_widget_add, openAppPi)

            if (prefs.isSyncConfigured(context)) {
                rv.setViewVisibility(R.id.btn_widget_sync, View.VISIBLE)
                val syncIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_SYNC_NOW
                    data = Uri.parse("lockschedule://widget/sync")
                }
                val syncPi = PendingIntent.getBroadcast(
                    context,
                    501,
                    syncIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                rv.setOnClickPendingIntent(R.id.btn_widget_sync, syncPi)
            } else {
                rv.setViewVisibility(R.id.btn_widget_sync, View.GONE)
            }

            if (privacy) {
                rv.setViewVisibility(R.id.layout_widget_rows, View.GONE)
                rv.setViewVisibility(R.id.tv_widget_empty, View.VISIBLE)
                rv.setTextViewText(R.id.tv_widget_empty, context.getString(R.string.widget_privacy))
                return rv
            }

            if (items.isEmpty()) {
                rv.setViewVisibility(R.id.layout_widget_rows, View.GONE)
                rv.setViewVisibility(R.id.tv_widget_empty, View.VISIBLE)
                rv.setTextViewText(R.id.tv_widget_empty, context.getString(R.string.widget_empty))
                return rv
            }

            rv.setViewVisibility(R.id.tv_widget_empty, View.GONE)
            rv.setViewVisibility(R.id.layout_widget_rows, View.VISIBLE)

            val ordered = items.sortedBy { it.isCompleted }.take(MAX_ROWS)
            val primaryColor = ContextCompat.getColor(context, R.color.text_primary)
            val completedColor = ContextCompat.getColor(context, R.color.text_completed)

            for (i in 0 until MAX_ROWS) {
                if (i < ordered.size) {
                    val item = ordered[i]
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
                        rv.setTextColor(TITLE_IDS[i], completedColor)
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

                    val toggleIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                        action = NotificationActionReceiver.ACTION_WIDGET_TOGGLE_ITEM
                        data = Uri.parse("lockschedule://widget/toggle/$todayStr/${Uri.encode(item.key)}")
                        putExtra(NotificationActionReceiver.EXTRA_TARGET_DATE, todayStr)
                        putExtra(NotificationActionReceiver.EXTRA_ITEM_KEY, item.key)
                    }
                    val togglePi = PendingIntent.getBroadcast(
                        context,
                        600 + i,
                        toggleIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    rv.setOnClickPendingIntent(ROW_IDS[i], togglePi)
                } else {
                    rv.setViewVisibility(ROW_IDS[i], View.GONE)
                }
            }

            return rv
        }
    }
}
