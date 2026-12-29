package com.spike.lockschedule.data

data class LocalTask(
    val id: Long,
    val title: String,
    val timeLabel: String,
    val isDaily: Boolean,
    val targetDate: String,
    val createdAt: Long
)

data class TodayItem(
    val key: String,
    val localTaskId: Long?,
    val title: String,
    val timeLabel: String,
    val isDaily: Boolean,
    val isFromCalendar: Boolean,
    val isCompleted: Boolean
)

sealed class ScheduleListRow {
    abstract val rowId: String

    data class TaskRow(val item: TodayItem) : ScheduleListRow() {
        override val rowId: String = item.key
    }

    data class CompletedHeader(val count: Int, val expanded: Boolean) : ScheduleListRow() {
        override val rowId: String = "__completed_header__"
    }
}
