package com.spike.lockschedule.data

import android.content.Context
import java.time.LocalDate
import java.time.format.DateTimeFormatter

class ScheduleRepository(context: Context) {
    private val appContext = context.applicationContext
    val prefs = PrefsStore(appContext)
    val db = ScheduleDbHelper.getInstance(appContext)
    private val calendarRepo = CalendarRepository(appContext)

    fun todayKey(): String = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)

    fun loadTodayItems(): List<TodayItem> = loadItemsForDate(LocalDate.now())

    fun loadItemsForDate(date: LocalDate): List<TodayItem> {
        val today = LocalDate.now()
        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        db.seedIfNeeded(prefs, today.format(DateTimeFormatter.ISO_LOCAL_DATE))

        val completions = db.getCompletionsForDate(dateStr)
        val combined = mutableListOf<TodayItem>()
        val includedKeys = mutableSetOf<String>()

        for (task in db.getTasksForDate(dateStr)) {
            val key = ScheduleDbHelper.taskSyncKey(task.syncId)
            val comp = completions[key]
            combined.add(
                TodayItem(
                    key = key,
                    localTaskId = task.id,
                    syncId = task.syncId,
                    title = task.title,
                    timeLabel = task.timeLabel,
                    isDaily = task.isDaily,
                    isFromCalendar = false,
                    isCompleted = comp?.done == true,
                    sortOrder = task.sortOrder
                )
            )
            includedKeys.add(key)
        }

        // Preserve completed history for tasks later archived/stopped or orphaned from v1
        for ((key, comp) in completions) {
            if (!comp.done || includedKeys.contains(key)) continue
            if (key.startsWith("cal:")) continue
            val archivedTask = if (key.startsWith(ScheduleDbHelper.TASK_KEY_PREFIX)) {
                db.getTaskBySyncId(key.removePrefix(ScheduleDbHelper.TASK_KEY_PREFIX))
            } else {
                null
            }
            val title = archivedTask?.title?.ifBlank { comp.titleSnapshot }
                ?: comp.titleSnapshot.ifBlank { "已完成的历史任务" }
            val time = archivedTask?.timeLabel?.ifBlank { comp.timeSnapshot }
                ?: comp.timeSnapshot
            combined.add(
                TodayItem(
                    key = key,
                    localTaskId = archivedTask?.id,
                    syncId = archivedTask?.syncId,
                    title = title,
                    timeLabel = time,
                    isDaily = archivedTask?.isDaily ?: false,
                    isFromCalendar = false,
                    isCompleted = true,
                    isHistoricalArchive = true
                )
            )
            includedKeys.add(key)
        }

        if (prefs.calendarSyncEnabled && calendarRepo.hasCalendarPermission()) {
            for (event in calendarRepo.getEventsForDate(date)) {
                val comp = completions[event.key]
                combined.add(
                    TodayItem(
                        key = event.key,
                        localTaskId = null,
                        syncId = null,
                        title = event.title,
                        timeLabel = event.timeLabel,
                        isDaily = false,
                        isFromCalendar = true,
                        isCompleted = comp?.done == true
                    )
                )
            }
        }

        val comparator = if (prefs.taskSortMode == PrefsStore.SORT_BY_TIME) {
            compareBy<TodayItem> { it.isCompleted }
                .thenBy { timeSortRank(it.timeLabel) }
                .thenBy { it.timeLabel }
                .thenBy { it.isFromCalendar }
                .thenBy { it.sortOrder }
                .thenBy { it.syncId ?: it.key }
                .thenBy { it.title }
        } else {
            compareBy<TodayItem> { it.isCompleted }
                .thenBy { it.isFromCalendar }
                .thenBy { it.sortOrder }
                .thenBy { it.syncId ?: it.key }
                .thenBy { it.title }
        }
        return combined.sortedWith(comparator)
    }

    fun saveManualOrder(orderedSyncIds: List<String>) {
        db.updateTaskSortOrders(orderedSyncIds)
    }

    fun toggleItem(item: TodayItem, date: LocalDate = LocalDate.now()): Boolean {
        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        return db.toggleCompletion(item.key, dateStr, item.title, item.timeLabel)
    }

    fun completeItemByKey(itemKey: String, dateStr: String = todayKey()) {
        val task = if (itemKey.startsWith(ScheduleDbHelper.TASK_KEY_PREFIX)) {
            db.getTaskBySyncId(itemKey.removePrefix(ScheduleDbHelper.TASK_KEY_PREFIX))
        } else {
            null
        }
        db.setCompleted(
            itemKey = itemKey,
            dateStr = dateStr,
            completed = true,
            titleSnapshot = task?.title.orEmpty(),
            timeSnapshot = task?.timeLabel.orEmpty(),
            enqueueSync = true
        )
    }

    fun addLocalTask(
        title: String,
        timeLabel: String,
        isDaily: Boolean,
        targetDate: LocalDate = LocalDate.now()
    ): LocalTask? {
        val dateStr = targetDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val id = db.insertTask(title, timeLabel, isDaily, dateStr, startDate = dateStr, enqueueSync = true)
        return db.getTaskById(id)
    }

    fun updateLocalTask(id: Long, title: String, timeLabel: String, isDaily: Boolean) {
        val existing = db.getTaskById(id) ?: return
        db.updateTask(id, title, timeLabel, isDaily, existing.targetDate)
    }

    fun postponeLocalTaskToNextDay(id: Long, baseDate: LocalDate = LocalDate.now()): Boolean {
        val existing = db.getTaskById(id) ?: return false
        if (existing.isDaily) return false
        val nextDay = baseDate.plusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE)
        db.postponeTaskToDate(id, nextDay)
        return true
    }

    fun archiveLocalTask(id: Long, stopFromDate: LocalDate): LocalTask? {
        val endDateStr = stopFromDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
        return db.archiveTask(id, endDateStr)
    }

    fun isTaskCompletedOnDate(task: LocalTask, date: LocalDate): Boolean {
        val dateStr = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val key = ScheduleDbHelper.taskSyncKey(task.syncId)
        return db.getCompletionsForDate(dateStr)[key]?.done == true
    }

    fun restoreArchivedTask(task: LocalTask) {
        db.restoreTaskFromArchive(task)
    }

    fun getDailyNote(date: LocalDate): DailyNote {
        return db.getDailyNote(date.format(DateTimeFormatter.ISO_LOCAL_DATE))
    }

    fun saveUserNote(date: LocalDate, text: String) {
        db.saveUserNote(date.format(DateTimeFormatter.ISO_LOCAL_DATE), text, enqueueSync = true)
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
