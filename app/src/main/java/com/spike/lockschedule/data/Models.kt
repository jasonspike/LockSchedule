package com.spike.lockschedule.data

data class LocalTask(
    val id: Long,
    val syncId: String,
    val title: String,
    val timeLabel: String,
    val isDaily: Boolean,
    val targetDate: String,
    val startDate: String,
    val endDateExclusive: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long?,
    val sortOrder: Long = 0L
)

data class TodayItem(
    val key: String,
    val localTaskId: Long?,
    val syncId: String?,
    val title: String,
    val timeLabel: String,
    val isDaily: Boolean,
    val isFromCalendar: Boolean,
    val isCompleted: Boolean,
    val isHistoricalArchive: Boolean = false,
    val sortOrder: Long = 0L
)

data class DailyNote(
    val date: String,
    val userNote: String = "",
    val userUpdatedAt: Long = 0L,
    val agentSummary: String = "",
    val agentName: String = "",
    val agentUpdatedAt: Long = 0L,
    val summarySourceRev: String = ""
)

sealed class ScheduleListRow {
    abstract val rowId: String

    data class TaskRow(val item: TodayItem) : ScheduleListRow() {
        override val rowId: String = item.key
    }

    data class CompletedHeader(val count: Int, val expanded: Boolean) : ScheduleListRow() {
        override val rowId: String = "__completed_header__"
    }

    data class DiaryCardRow(val note: DailyNote, val isToday: Boolean, val isFuture: Boolean) : ScheduleListRow() {
        override val rowId: String = "__diary_card_${note.date}__"
    }
}
