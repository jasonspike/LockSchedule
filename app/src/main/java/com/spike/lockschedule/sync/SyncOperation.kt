package com.spike.lockschedule.sync

import org.json.JSONArray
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
        const val PROTOCOL_VERSION = SyncProtocol.PROTOCOL_VERSION
        const val ACTOR_PHONE = SyncProtocol.ACTOR_PHONE

        const val TYPE_TASK_CREATE = SyncProtocol.TYPE_TASK_CREATE
        const val TYPE_TASK_PATCH = SyncProtocol.TYPE_TASK_PATCH
        const val TYPE_TASK_ARCHIVE = SyncProtocol.TYPE_TASK_ARCHIVE
        const val TYPE_TASK_RESTORE = SyncProtocol.TYPE_TASK_RESTORE
        const val TYPE_COMPLETION_SET = SyncProtocol.TYPE_COMPLETION_SET
        const val TYPE_NOTE_SET = SyncProtocol.TYPE_NOTE_SET
        const val TYPE_SUMMARY_SET = SyncProtocol.TYPE_SUMMARY_SET

        fun newOpId(): String = UUID.randomUUID().toString()

        fun fromJsonLine(line: String): SyncOperation? {
            return SyncProtocol.validateOperationLine(line).getOrNull()?.let { fromParsedOp(it) }
        }

        fun fromParsedOp(op: ParsedSyncOp): SyncOperation {
            return SyncOperation(
                opId = op.opId,
                v = op.v,
                actor = op.actor,
                type = op.type,
                at = op.at,
                taskId = op.taskId,
                date = op.date,
                data = toJsonObject(op.data)
            )
        }

        private fun toJsonObject(map: Map<String, JsonValue>): JSONObject {
            val obj = JSONObject()
            for ((k, v) in map) {
                obj.put(k, toJsonAny(v))
            }
            return obj
        }

        private fun toJsonAny(value: JsonValue): Any = when (value) {
            is JsonValue.Obj -> toJsonObject(value.entries)
            is JsonValue.Arr -> JSONArray().apply {
                for (item in value.items) put(toJsonAny(item))
            }
            is JsonValue.Str -> value.value
            is JsonValue.IntNum -> value.value
            is JsonValue.DecNum -> value.raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: JSONObject.NULL
            is JsonValue.Bool -> value.value
            is JsonValue.Null -> JSONObject.NULL
        }
    }
}
