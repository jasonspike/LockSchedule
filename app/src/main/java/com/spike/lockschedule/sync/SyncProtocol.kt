package com.spike.lockschedule.sync

import java.time.LocalDate
import java.util.Locale

data class ParsedSyncOp(
    val opId: String,
    val v: Int,
    val actor: String,
    val type: String,
    val at: Long,
    val taskId: String? = null,
    val date: String? = null,
    val data: LinkedHashMap<String, JsonValue> = LinkedHashMap()
) {
    fun toJsonLine(): String {
        val obj = LinkedHashMap<String, JsonValue>()
        obj["op_id"] = JsonValue.Str(opId)
        obj["v"] = JsonValue.IntNum(v.toLong())
        obj["actor"] = JsonValue.Str(actor)
        obj["type"] = JsonValue.Str(type)
        obj["at"] = JsonValue.IntNum(at)
        if (!taskId.isNullOrEmpty()) obj["task_id"] = JsonValue.Str(taskId)
        if (!date.isNullOrEmpty()) obj["date"] = JsonValue.Str(date)
        obj["data"] = JsonValue.Obj(data)
        return StrictJson.stringifyObject(obj)
    }

    fun semanticallyEquals(other: ParsedSyncOp): Boolean {
        return opId == other.opId &&
            v == other.v &&
            actor == other.actor &&
            type == other.type &&
            at == other.at &&
            taskId == other.taskId &&
            date == other.date &&
            StrictJson.deepEquals(JsonValue.Obj(data), JsonValue.Obj(other.data))
    }
}

/**
 * Pure-JVM JSONL v1 protocol validation and serialization helpers.
 * Never includes user data values (titles, diary notes, summaries, tokens) in error messages.
 */
object SyncProtocol {
    const val PROTOCOL_VERSION = 1
    const val ACTOR_PHONE = "android-phone"

    const val TYPE_TASK_CREATE = "task.create"
    const val TYPE_TASK_PATCH = "task.patch"
    const val TYPE_TASK_ARCHIVE = "task.archive"
    const val TYPE_TASK_RESTORE = "task.restore"
    const val TYPE_COMPLETION_SET = "completion.set"
    const val TYPE_NOTE_SET = "note.set"
    const val TYPE_SUMMARY_SET = "summary.set"

    const val MAX_SYNC_FILE_BYTES = 1_048_576L // 1 MiB
    const val MAX_CONTENTS_RESPONSE_BYTES = 8L * 1024L * 1024L
    const val MAX_ERROR_RESPONSE_BYTES = 16L * 1024L
    const val MAX_BLOB_EXPORT_BYTES = 100L * 1024L * 1024L

    const val REASON_REMOTE_OVERSIZED = "remote_oversized"
    const val REASON_APPEND_WOULD_EXCEED = "append_would_exceed"

    private const val MAX_ID_LEN = 128
    private val REPO_SEGMENT_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val DATE_REGEX = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")

    val KNOWN_TYPES: Set<String> = setOf(
        TYPE_TASK_CREATE,
        TYPE_TASK_PATCH,
        TYPE_TASK_ARCHIVE,
        TYPE_TASK_RESTORE,
        TYPE_COMPLETION_SET,
        TYPE_NOTE_SET,
        TYPE_SUMMARY_SET
    )

    fun isValidRepo(repo: String): Boolean {
        if (repo.isEmpty() || repo != repo.trim()) return false
        val parts = repo.split("/")
        if (parts.size != 2) return false
        return parts.all { seg ->
            seg.isNotEmpty() && seg != "." && seg != ".." && REPO_SEGMENT_REGEX.matches(seg)
        }
    }

    fun isValidPath(path: String): Boolean {
        if (path.isEmpty() || path != path.trim()) return false
        if (path.startsWith("/") || path.endsWith("/") || path.contains("\\")) return false
        if (path.any { it.code < 0x20 || it.code == 0x7F }) return false
        val segments = path.split("/")
        return segments.all { seg -> seg.isNotEmpty() && seg != "." && seg != ".." }
    }

    fun isValidBranch(branch: String): Boolean {
        if (branch.isEmpty() || branch != branch.trim()) return false
        if (branch.startsWith("/") || branch.endsWith("/")) return false
        if (branch.startsWith(".") || branch.endsWith(".") || branch.endsWith(".lock")) return false
        if (branch.contains("..") || branch.contains("//") || branch.contains("@{")) return false
        return branch.none { ch ->
            ch.code <= 0x20 || ch.code == 0x7F || ch in "~^:?*[\\]"
        }
    }

    fun isValidDate(date: String): Boolean {
        val m = DATE_REGEX.matchEntire(date) ?: return false
        val year = m.groupValues[1].toIntOrNull() ?: return false
        val month = m.groupValues[2].toIntOrNull() ?: return false
        val day = m.groupValues[3].toIntOrNull() ?: return false
        return try {
            LocalDate.of(year, month, day)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun parsePairingConfig(raw: String): Result<PairingConfig> {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("LS2:")) {
            return Result.failure(IllegalArgumentException("配置串应以 LS2: 开头"))
        }
        val b64 = trimmed.removePrefix("LS2:").trim()
        if (b64.isEmpty()) {
            return Result.failure(IllegalArgumentException("配置串内容为空"))
        }
        val decoded = StrictBase64.decodeStrict(b64, maxBytes = 64L * 1024L).getOrElse {
            return Result.failure(IllegalArgumentException("配置串 Base64 无效"))
        }
        val jsonStr = StrictUtf8.decodeStrict(decoded).getOrElse {
            return Result.failure(IllegalArgumentException("配置串 UTF-8 无效"))
        }
        val obj = StrictJson.parseObject(jsonStr).getOrElse {
            return Result.failure(IllegalArgumentException("配置串 JSON 无效"))
        }
        val versionVal = obj["version"]
        if (versionVal != null) {
            if (versionVal !is JsonValue.IntNum || versionVal.value != 2L) {
                return Result.failure(IllegalArgumentException("配置串版本不支持"))
            }
        }
        val repo = (obj["repo"] as? JsonValue.Str)?.value
            ?: return Result.failure(IllegalArgumentException("配置串缺少有效的 repo"))
        if (!isValidRepo(repo)) {
            return Result.failure(IllegalArgumentException("无效仓库名称"))
        }
        val branch = when (val b = obj["branch"]) {
            null -> "main"
            is JsonValue.Str -> b.value
            else -> return Result.failure(IllegalArgumentException("配置串 branch 字段类型无效"))
        }
        if (!isValidBranch(branch)) {
            return Result.failure(IllegalArgumentException("无效分支名称"))
        }
        val path = when (val p = obj["path"]) {
            null -> "sync/head.jsonl"
            is JsonValue.Str -> p.value
            else -> return Result.failure(IllegalArgumentException("配置串 path 字段类型无效"))
        }
        if (!isValidPath(path)) {
            return Result.failure(IllegalArgumentException("无效同步路径"))
        }
        return Result.success(PairingConfig(repo = repo, branch = branch, path = path))
    }

    fun validateJsonl(text: String): Result<List<ParsedSyncOp>> {
        if (text.isEmpty()) return Result.success(emptyList())
        val lines = splitJsonlLines(text).getOrElse { return Result.failure(it) }
        val ops = ArrayList<ParsedSyncOp>()
        val seenById = HashMap<String, ParsedSyncOp>()
        for (idx in lines.indices) {
            val rawLine = lines[idx]
            if (rawLine.isBlank()) continue
            val lineNo = idx + 1
            val parsed = validateOperationLine(rawLine, lineNo).getOrElse { return Result.failure(it) }
            val existing = seenById[parsed.opId]
            if (existing != null) {
                if (!existing.semanticallyEquals(parsed)) {
                    return Result.failure(IllegalArgumentException("第 $lineNo 行 op_id 重复且内容不一致"))
                }
            } else {
                seenById[parsed.opId] = parsed
                ops.add(parsed)
            }
        }
        return Result.success(ops)
    }

    private fun splitJsonlLines(text: String): Result<List<String>> {
        val result = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\n') {
                val end = if (i > start && text[i - 1] == '\r') i - 1 else i
                result.add(text.substring(start, end))
                start = i + 1
            } else if (c == '\r') {
                if (i + 1 >= text.length || text[i + 1] != '\n') {
                    return Result.failure(IllegalArgumentException("第 ${result.size + 1} 行包含非法裸回车符"))
                }
            }
            i++
        }
        if (start < text.length) {
            result.add(text.substring(start))
        }
        return Result.success(result)
    }

    fun validateOperationLine(line: String, lineNumber: Int? = null): Result<ParsedSyncOp> {
        val prefix = if (lineNumber != null) "第 $lineNumber 行" else "操作记录"
        fun fail(reason: String): Result<ParsedSyncOp> =
            Result.failure(IllegalArgumentException("$prefix$reason"))

        if (line.isBlank()) return fail("为空")
        if (line.contains('\n') || line.contains('\r')) return fail("包含换行符")

        val obj = StrictJson.parseObject(line).getOrElse { err ->
            return fail(" JSON 无效（${err.message ?: "语法错误"}）")
        }

        val opId = requireIdString(obj, "op_id") ?: return fail("缺少有效的 op_id")
        val vNum = obj["v"] as? JsonValue.IntNum ?: return fail("字段 v 必须是整数 1")
        if (vNum.value != PROTOCOL_VERSION.toLong()) return fail("协议版本不受支持（仅支持 v1）")

        val actor = requireIdString(obj, "actor") ?: return fail("缺少有效的 actor")
        val type = (obj["type"] as? JsonValue.Str)?.value ?: return fail("字段 type 缺失或类型无效")
        if (type !in KNOWN_TYPES) return fail("包含未知操作类型")

        val atNum = obj["at"] as? JsonValue.IntNum ?: return fail("字段 at 必须是非负整数")
        if (atNum.value < 0L) return fail("字段 at 不能为负数")

        val taskId = when (val rawTaskId = obj["task_id"]) {
            null, is JsonValue.Null -> null
            is JsonValue.Str -> {
                if (!isValidIdentifier(rawTaskId.value)) return fail("字段 task_id 格式无效")
                rawTaskId.value
            }
            else -> return fail("字段 task_id 类型无效")
        }

        val date = when (val rawDate = obj["date"]) {
            null, is JsonValue.Null -> null
            is JsonValue.Str -> {
                if (!isValidDate(rawDate.value)) return fail("字段 date 不是有效 YYYY-MM-DD")
                rawDate.value
            }
            else -> return fail("字段 date 类型无效")
        }

        val dataObj = obj["data"] as? JsonValue.Obj ?: return fail("字段 data 必须是对象")
        val d = dataObj.entries

        when (type) {
            TYPE_TASK_CREATE -> {
                if (taskId == null) return fail(" task.create 缺少 task_id")
                val title = requireNonBlankString(d, "title") ?: return fail(" task.create 缺少有效的 data.title")
                if (title.isBlank()) return fail(" task.create 的 data.title 为空")
                if (!checkOptionalString(d, "time_label")) return fail("字段 data.time_label 类型无效")
                if (!checkOptionalBoolean(d, "is_daily")) return fail("字段 data.is_daily 类型无效")
                if (!checkOptionalDate(d, "target_date")) return fail("字段 data.target_date 日期无效")
                if (!checkOptionalDate(d, "start_date")) return fail("字段 data.start_date 日期无效")
                if (!checkOptionalInt(d, "sort_order", nonNegative = false)) return fail("字段 data.sort_order 类型无效")
                if (date == null && d["target_date"] !is JsonValue.Str) {
                    return fail(" task.create 缺少 date 或 data.target_date")
                }
            }
            TYPE_TASK_PATCH -> {
                if (taskId == null) return fail(" task.patch 缺少 task_id")
                if (d.containsKey("title") && requireNonBlankString(d, "title") == null) {
                    return fail("字段 data.title 必须是非空字符串")
                }
                if (!checkOptionalString(d, "time_label")) return fail("字段 data.time_label 类型无效")
                if (!checkOptionalBoolean(d, "is_daily")) return fail("字段 data.is_daily 类型无效")
                if (!checkOptionalDate(d, "target_date")) return fail("字段 data.target_date 日期无效")
                if (!checkOptionalDate(d, "start_date")) return fail("字段 data.start_date 日期无效")
                if (!checkOptionalInt(d, "sort_order", nonNegative = false)) return fail("字段 data.sort_order 类型无效")
            }
            TYPE_TASK_ARCHIVE -> {
                if (taskId == null) return fail(" task.archive 缺少 task_id")
                val endDate = (d["end_date_exclusive"] as? JsonValue.Str)?.value
                    ?: return fail(" task.archive 缺少 data.end_date_exclusive")
                if (!isValidDate(endDate)) return fail("字段 data.end_date_exclusive 日期无效")
            }
            TYPE_TASK_RESTORE -> {
                if (taskId == null) return fail(" task.restore 缺少 task_id")
            }
            TYPE_COMPLETION_SET -> {
                if (taskId == null) return fail(" completion.set 缺少 task_id")
                if (date == null) return fail(" completion.set 缺少 date")
                if (d["done"] !is JsonValue.Bool) return fail(" completion.set 缺少布尔字段 data.done")
                if (!checkOptionalInt(d, "completed_at", nonNegative = true)) {
                    return fail("字段 data.completed_at 必须是非负整数")
                }
                if (!checkOptionalString(d, "title_snapshot")) return fail("字段 data.title_snapshot 类型无效")
                if (!checkOptionalString(d, "time_snapshot")) return fail("字段 data.time_snapshot 类型无效")
            }
            TYPE_NOTE_SET -> {
                if (date == null) return fail(" note.set 缺少 date")
                if (d["user_note"] !is JsonValue.Str) return fail(" note.set 缺少字符串字段 data.user_note")
            }
            TYPE_SUMMARY_SET -> {
                if (date == null) return fail(" summary.set 缺少 date")
                if (d["agent_summary"] !is JsonValue.Str) return fail(" summary.set 缺少字符串字段 data.agent_summary")
                if (!checkOptionalString(d, "agent_name")) return fail("字段 data.agent_name 类型无效")
                if (!checkOptionalString(d, "source_rev")) return fail("字段 data.source_rev 类型无效")
            }
        }

        return Result.success(
            ParsedSyncOp(
                opId = opId,
                v = PROTOCOL_VERSION,
                actor = actor,
                type = type,
                at = atNum.value,
                taskId = taskId,
                date = date,
                data = LinkedHashMap(d)
            )
        )
    }

    fun buildAppendPayload(existingText: String, toUpload: List<ParsedSyncOp>): Result<ByteArray> {
        val sb = StringBuilder(existingText.length + toUpload.size * 160)
        if (existingText.isNotEmpty()) {
            sb.append(existingText)
            if (!existingText.endsWith("\n")) sb.append('\n')
        }
        for (op in toUpload) {
            val line = op.toJsonLine()
            val check = validateOperationLine(line)
            if (check.isFailure) {
                return Result.failure(IllegalArgumentException("待上传记录校验失败：${check.exceptionOrNull()?.message}"))
            }
            sb.append(line).append('\n')
        }
        return Result.success(sb.toString().toByteArray(Charsets.UTF_8))
    }

    fun formatSizeBytes(bytes: Long): String {
        val mib = bytes.toDouble() / MAX_SYNC_FILE_BYTES.toDouble()
        return if (bytes >= 1024L * 1024L) {
            String.format(Locale.US, "%.2f MiB（%d 字节）", mib, bytes)
        } else {
            val kib = bytes.toDouble() / 1024.0
            String.format(Locale.US, "%.1f KiB（%d 字节）", kib, bytes)
        }
    }

    fun formatOversizedArchiveGuide(
        repo: String,
        branch: String,
        path: String,
        sha: String,
        sizeBytes: Long,
        reason: String
    ): String {
        val reasonText = if (reason == REASON_APPEND_WOULD_EXCEED) {
            "追加待上传记录后将超过 1 MiB 限制"
        } else {
            "远端同步文件已超过 1 MiB 限制"
        }
        val shaLine = if (GitSha1.isValidSha40(sha)) {
            "当前 Blob SHA：$sha"
        } else {
            "当前 Blob SHA：暂无（远端尚未创建）"
        }
        return buildString {
            appendLine("LockSchedule 归档指引（只读保护，禁止清空原件）")
            appendLine("原因：$reasonText")
            appendLine("目标：$repo @ $branch:$path")
            appendLine("原件大小：${formatSizeBytes(sizeBytes)}")
            appendLine(shaLine)
            appendLine()
            appendLine("建议步骤：")
            appendLine("1. 在 App「云同步设置」中点击「导出完整旧原文（只读）」，按上述同一 Blob SHA 保存并确认完整备份。")
            appendLine("2. 在仓库中保留原文件完整不变，另存或移动归档为新文件名（如 sync/archive/head-YYYYMMDD.jsonl），切勿清空或覆盖原件。")
            appendLine("3. 确认归档备份无误后，再新建同步路径（或通过 CLI 生成新路径的 LS2: 配置重新配对）。")
            appendLine("4. 本地待上传队列已完整保留；完成归档或切换路径后再执行同步。")
        }.trim()
    }

    private fun requireIdString(map: Map<String, JsonValue>, key: String): String? {
        val v = (map[key] as? JsonValue.Str)?.value ?: return null
        return if (isValidIdentifier(v)) v else null
    }

    private fun isValidIdentifier(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_ID_LEN) return false
        if (value != value.trim()) return false
        return value.none { it.code < 0x20 || it.code == 0x7F }
    }

    private fun requireNonBlankString(map: Map<String, JsonValue>, key: String): String? {
        val v = (map[key] as? JsonValue.Str)?.value ?: return null
        return if (v.isNotBlank()) v else null
    }

    private fun checkOptionalString(map: Map<String, JsonValue>, key: String): Boolean {
        val v = map[key] ?: return true
        return v is JsonValue.Str
    }

    private fun checkOptionalBoolean(map: Map<String, JsonValue>, key: String): Boolean {
        val v = map[key] ?: return true
        return v is JsonValue.Bool
    }

    private fun checkOptionalDate(map: Map<String, JsonValue>, key: String): Boolean {
        val v = map[key] ?: return true
        return v is JsonValue.Str && isValidDate(v.value)
    }

    private fun checkOptionalInt(map: Map<String, JsonValue>, key: String, nonNegative: Boolean): Boolean {
        val v = map[key] ?: return true
        if (v !is JsonValue.IntNum) return false
        return !nonNegative || v.value >= 0L
    }
}
