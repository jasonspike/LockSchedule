package com.spike.lockschedule.data

import android.content.Context
import java.time.LocalDate
import java.time.format.DateTimeFormatter

class ScheduleRepository(context: Context) {
    private val appContext = context.applicationContext
    val prefs = PrefsStore(appContext)
    val db = ScheduleDbHelper(appContext)
    private val calendarRepo = CalendarRepository(appContext)

    fun todayKey(): String = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)

    fun loadTodayItems(): List<TodayItem> {
        val today = LocalDate.now()
        val dateStr = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        db.seedIfNeeded(prefs, dateStr)

        val completedKeys = db.getCompletedKeys(dateStr)
        val combined = mutableListOf<TodayItem>()

        for (task in db.getTasksForDate(dateStr)) {
            val key = ScheduleDbHelper.localTaskKey(task.id)
            combined.add(
                TodayItem(
                    key = key,
                    localTaskId = task.id,
                    title = task.title,
                    timeLabel = task.timeLabel,
                    isDaily = task.isDaily,
                    isFromCalendar = false,
                    isCompleted = completedKeys.contains(key)
                )
            )
        }

        if (prefs.calendarSyncEnabled && calendarRepo.hasCalendarPermission()) {
            for (event in calendarRepo.getEventsForDate(today)) {
                combined.add(
                    TodayItem(
                        key = event.key,
                        localTaskId = null,
                        title = event.title,
                        timeLabel = event.timeLabel,
                        isDaily = false,
                        isFromCalendar = true,
                        isCompleted = completedKeys.contains(event.key)
                    )
                )
            }
        }

        return combined.sortedWith(
            compareBy<TodayItem> { it.isCompleted }
                .thenBy { timeSortRank(it.timeLabel) }
                .thenBy { it.timeLabel }
                .thenBy { it.isFromCalendar }
                .thenBy { it.localTaskId ?: Long.MAX_VALUE }
                .thenBy { it.title }
        )
    }

    fun toggleItem(itemKey: String): Boolean {
        return db.toggleCompletion(itemKey, todayKey())
    }

    fun completeItem(itemKey: String) {
        db.setCompleted(itemKey, todayKey(), true)
    }

    fun addLocalTask(title: String, timeLabel: String, isDaily: Boolean): Long {
        return db.insertTask(title, timeLabel, isDaily, todayKey())
    }

    fun updateLocalTask(id: Long, title: String, timeLabel: String, isDaily: Boolean) {
        db.updateTask(id, title, timeLabel, isDaily, todayKey())
    }

    fun postponeLocalTaskToTomorrow(id: Long): Boolean {
        val existing = db.getTaskById(id) ?: return false
        if (existing.isDaily) return false
        val tomorrow = LocalDate.now().plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        db.postponeTaskToDate(id, tomorrow)
        return true
    }

    fun deleteLocalTask(id: Long): Pair<LocalTask, Boolean>? {
        val dateStr = todayKey()
        val wasCompleted = db.getCompletedKeys(dateStr).contains(ScheduleDbHelper.localTaskKey(id))
        val deleted = db.deleteTask(id) ?: return null
        return deleted to wasCompleted
    }

    fun restoreLocalTask(task: LocalTask, wasCompleted: Boolean) {
        db.restoreTask(task, if (wasCompleted) todayKey() else null)
    }

    fun pruneOldHistory() {
        val cutoff = LocalDate.now().minusDays(30).format(DateTimeFormatter.ISO_LOCAL_DATE)
        db.pruneOldCompletions(cutoff)
    }

    fun hasCalendarPermission(): Boolean = calendarRepo.hasCalendarPermission()

    private fun timeSortRank(label: String): Int = when {
        label == "全天" -> 0
        TIME_REGEX.matches(label) -> 1
        label.isNotEmpty() -> 2
        else -> 3
    }

    companion object {
        private val TIME_REGEX = Regex("^\\d{2}:\\d{2}$")
    }
}
