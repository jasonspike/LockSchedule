package com.spike.lockschedule.sync

import org.json.JSONObject
import java.util.UUID

data class SyncOperation(
    val opId: String,
    val v: Int = PROTOCOL_VERSION,
    val actor: String,
    val type: String,
    val at: Long,
    val taskId: String? = null,
    val date: String? = null,
    val data: JSONObject = JSONObject()
) {
    fun toJsonLine(): String {
        val obj = JSONObject().apply {
            put("op_id", opId)
            put("v", v)
            put("actor", actor)
            put("type", type)
            put("at", at)
            if (!taskId.isNullOrEmpty()) put("task_id", taskId)
            if (!date.isNullOrEmpty()) put("date", date)
            put("data", data)
        }
        return obj.toString()
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        const val ACTOR_PHONE = "oppo-find-x8s"

        const val TYPE_TASK_CREATE = "task.create"
        const val TYPE_TASK_PATCH = "task.patch"
        const val TYPE_TASK_ARCHIVE = "task.archive"
        const val TYPE_TASK_RESTORE = "task.restore"
        const val TYPE_COMPLETION_SET = "completion.set"
        const val TYPE_NOTE_SET = "note.set"
        const val TYPE_SUMMARY_SET = "summary.set"

        fun newOpId(): String = UUID.randomUUID().toString()

        fun fromJsonLine(line: String): SyncOperation? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            return try {
                val obj = JSONObject(trimmed)
                val opId = obj.optString("op_id", "")
                val type = obj.optString("type", "")
                if (opId.isEmpty() || type.isEmpty()) return null
                SyncOperation(
                    opId = opId,
                    v = obj.optInt("v", PROTOCOL_VERSION),
                    actor = obj.optString("actor", "unknown"),
                    type = type,
                    at = obj.optLong("at", 0L),
                    taskId = obj.optString("task_id", "").ifEmpty { null },
                    date = obj.optString("date", "").ifEmpty { null },
                    data = obj.optJSONObject("data") ?: JSONObject()
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
