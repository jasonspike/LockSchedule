package com.spike.lockschedule.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class CalendarEventItem(
    val key: String,
    val title: String,
    val timeLabel: String
)

class CalendarRepository(private val context: Context) {
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    fun hasCalendarPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun getEventsForDate(date: LocalDate): List<CalendarEventItem> {
        if (!hasCalendarPermission()) return emptyList()

        val zone = ZoneId.systemDefault()
        val localStartMillis = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val localEndMillis = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val utcStartMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val utcEndMillis = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        // Query wide enough range to cover both local and UTC day boundaries for all-day events
        val queryStart = minOf(localStartMillis, utcStartMillis) - 24L * 3600_000L
        val queryEnd = maxOf(localEndMillis, utcEndMillis) + 24L * 3600_000L

        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, queryStart)
        ContentUris.appendId(uriBuilder, queryEnd)

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.VISIBLE,
            CalendarContract.Instances.SELF_ATTENDEE_STATUS
        )

        val items = mutableListOf<CalendarEventItem>()
        val seenKeys = mutableSetOf<String>()

        try {
            context.contentResolver.query(
                uriBuilder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val eventId = c.getLong(0)
                    val title = c.getString(1)?.trim().orEmpty()
                    if (title.isEmpty()) continue

                    val begin = c.getLong(2)
                    val end = c.getLong(3)
                    val allDay = c.getInt(4) == 1
                    val visible = c.getInt(5)
                    val attendeeStatus = c.getInt(6)

                    if (visible == 0) continue
                    if (attendeeStatus == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue

                    if (allDay) {
                        val beginUtcDate = Instant.ofEpochMilli(begin).atZone(ZoneOffset.UTC).toLocalDate()
                        val endUtcDate = Instant.ofEpochMilli(maxOf(end, begin + 1)).atZone(ZoneOffset.UTC).toLocalDate()
                        val matches = !beginUtcDate.isAfter(date) && endUtcDate.isAfter(date)
                        if (!matches) continue
                    } else {
                        val matches = begin < localEndMillis && maxOf(end, begin + 1) > localStartMillis
                        if (!matches) continue
                    }

                    val key = "cal:$eventId:$begin"
                    if (!seenKeys.add(key)) continue

                    val timeLabel = if (allDay) {
                        "全天"
                    } else {
                        Instant.ofEpochMilli(begin).atZone(zone).toLocalTime().format(timeFormatter)
                    }
                    items.add(CalendarEventItem(key = key, title = title, timeLabel = timeLabel))
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: Exception) {
            return emptyList()
        }

        return items
    }
}
