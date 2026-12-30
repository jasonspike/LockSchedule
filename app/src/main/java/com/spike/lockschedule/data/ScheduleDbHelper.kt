package com.spike.lockschedule.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.spike.lockschedule.sync.SyncOperation
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

data class CompletionRecord(
    val itemKey: String,
    val compDate: String,
    val completedAt: Long,
    val done: Boolean,
    val titleSnapshot: String,
    val timeSnapshot: String
)

class ScheduleDbHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_TASKS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sync_id TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                time_label TEXT NOT NULL DEFAULT '',
                is_daily INTEGER NOT NULL DEFAULT 0,
                target_date TEXT NOT NULL,
                start_date TEXT NOT NULL,
                end_date_exclusive TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER,
                sort_order INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_tasks_target_date ON $TABLE_TASKS(target_date)")

        db.execSQL(
            """
            CREATE TABLE $TABLE_COMPLETIONS (
                item_key TEXT NOT NULL,
                comp_date TEXT NOT NULL,
                completed_at INTEGER NOT NULL,
                done INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL DEFAULT 0,
                last_op_id TEXT,
                title_snapshot TEXT NOT NULL DEFAULT '',
                time_snapshot TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (item_key, comp_date)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_completions_date ON $TABLE_COMPLETIONS(comp_date)")

        createV2SupportTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            migrateV1ToV2(db)
        }
        if (oldVersion < 3) {
            migrateV2ToV3(db)
        }
    }

    private fun migrateV2ToV3(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
        val ids = mutableListOf<Long>()
        db.query(
            TABLE_TASKS,
            arrayOf("id"),
            null,
            null,
            null,
            null,
            "created_at ASC, id ASC"
        ).use { c ->
            while (c.moveToNext()) ids.add(c.getLong(0))
        }
        ids.forEachIndexed { idx, id ->
            db.execSQL(
                "UPDATE $TABLE_TASKS SET sort_order = ? WHERE id = ?",
                arrayOf<Any>((idx + 1L) * 1000L, id)
            )
        }
    }

    private fun createV2SupportTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NOTES (
                note_date TEXT PRIMARY KEY,
                user_note TEXT NOT NULL DEFAULT '',
                user_updated_at INTEGER NOT NULL DEFAULT 0,
                agent_summary TEXT NOT NULL DEFAULT '',
                agent_name TEXT NOT NULL DEFAULT '',
                agent_updated_at INTEGER NOT NULL DEFAULT 0,
                summary_source_rev TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_OUTBOX (
                op_id TEXT PRIMARY KEY,
                payload TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_APPLIED (
                op_id TEXT PRIMARY KEY,
                applied_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun migrateV1ToV2(db: SQLiteDatabase) {
        // SQLiteOpenHelper.onUpgrade already runs inside a transaction
        db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN sync_id TEXT")
        db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN start_date TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN end_date_exclusive TEXT")
        db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN deleted_at INTEGER")

        db.execSQL("ALTER TABLE $TABLE_COMPLETIONS ADD COLUMN done INTEGER NOT NULL DEFAULT 1")
        db.execSQL("ALTER TABLE $TABLE_COMPLETIONS ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE $TABLE_COMPLETIONS ADD COLUMN last_op_id TEXT")
        db.execSQL("ALTER TABLE $TABLE_COMPLETIONS ADD COLUMN title_snapshot TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE $TABLE_COMPLETIONS ADD COLUMN time_snapshot TEXT NOT NULL DEFAULT ''")

        createV2SupportTables(db)

        val zone = ZoneId.systemDefault()
        val legacyTasks = mutableListOf<Triple<Long, Boolean, Pair<String, Long>>>()
        db.query(
            TABLE_TASKS,
            arrayOf("id", "is_daily", "target_date", "created_at", "title", "time_label"),
            null,
            null,
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val isDaily = c.getInt(1) == 1
                val targetDate = c.getString(2).orEmpty()
                val createdAt = c.getLong(3)
                legacyTasks.add(Triple(id, isDaily, targetDate to createdAt))
            }
        }

        val todayStr = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        for ((id, isDaily, meta) in legacyTasks) {
            val (targetDate, createdAt) = meta
            val syncId = UUID.randomUUID().toString()
            val oldKey = "local:$id"
            val newKey = taskSyncKey(syncId)

            val createdDate = if (createdAt > 0L) {
                Instant.ofEpochMilli(createdAt).atZone(zone).toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
            } else {
                targetDate.ifBlank { todayStr }
            }

            var startDate = if (isDaily) createdDate else targetDate.ifBlank { createdDate }
            if (isDaily) {
                db.rawQuery(
                    "SELECT MIN(comp_date) FROM $TABLE_COMPLETIONS WHERE item_key = ?",
                    arrayOf(oldKey)
                ).use { minC ->
                    if (minC.moveToFirst() && !minC.isNull(0)) {
                        val earliest = minC.getString(0)
                        if (!earliest.isNullOrBlank() && earliest < startDate) {
                            startDate = earliest
                        }
                    }
                }
            }

            db.execSQL(
                "UPDATE $TABLE_TASKS SET sync_id = ?, start_date = ?, updated_at = ? WHERE id = ?",
                arrayOf<Any>(syncId, startDate, createdAt, id)
            )
            // Populate snapshot on completions and migrate key local:<id> -> task:<uuid>
            db.execSQL(
                """
                UPDATE $TABLE_COMPLETIONS
                SET item_key = ?, updated_at = completed_at,
                    title_snapshot = COALESCE((SELECT title FROM $TABLE_TASKS WHERE id = ?), ''),
                    time_snapshot = COALESCE((SELECT time_label FROM $TABLE_TASKS WHERE id = ?), '')
                WHERE item_key = ?
                """.trimIndent(),
                arrayOf<Any>(newKey, id, id, oldKey)
            )
        }

        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_tasks_sync_id ON $TABLE_TASKS(sync_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tasks_target_date ON $TABLE_TASKS(target_date)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_completions_date ON $TABLE_COMPLETIONS(comp_date)")
    }

    fun seedIfNeeded(prefs: PrefsStore, todayStr: String) {
        if (prefs.hasSeeded) return
        val now = System.currentTimeMillis()
        insertTask("点一下前面圆圈，体验划掉日程", "", false, todayStr, now, enqueueSync = false)
        insertTask("去通知设置开启「锁屏显示详情」", "", false, todayStr, now + 1, enqueueSync = false)
        prefs.hasSeeded = true
    }

    fun getTasksForDate(dateStr: String): List<LocalTask> {
        val result = mutableListOf<LocalTask>()
        readableDatabase.query(
            TABLE_TASKS,
            TASK_COLUMNS,
            """
            (
                (is_daily = 1 AND start_date <= ?)
                OR (is_daily = 0 AND target_date = ?)
            )
            AND (end_date_exclusive IS NULL OR ? < end_date_exclusive)
            """.trimIndent(),
            arrayOf(dateStr, dateStr, dateStr),
            null,
            null,
            "sort_order ASC, created_at ASC, id ASC"
        ).use { c ->
            while (c.moveToNext()) {
                result.add(readTask(c))
            }
        }
        return result
    }

    fun getAllTasksIncludingArchived(): List<LocalTask> {
        val result = mutableListOf<LocalTask>()
        readableDatabase.query(
            TABLE_TASKS,
            TASK_COLUMNS,
            null,
            null,
            null,
            null,
            "sort_order ASC, created_at ASC, id ASC"
        ).use { c ->
            while (c.moveToNext()) {
                result.add(readTask(c))
            }
        }
        return result
    }

    fun getTaskById(id: Long): LocalTask? {
        readableDatabase.query(
            TABLE_TASKS,
            TASK_COLUMNS,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { c ->
            if (c.moveToFirst()) return readTask(c)
        }
        return null
    }

    fun getTaskBySyncId(syncId: String): LocalTask? {
        readableDatabase.query(
            TABLE_TASKS,
            TASK_COLUMNS,
            "sync_id = ?",
            arrayOf(syncId),
            null,
            null,
            null
        ).use { c ->
            if (c.moveToFirst()) return readTask(c)
        }
        return null
    }

    fun insertTask(
        title: String,
        timeLabel: String,
        isDaily: Boolean,
        targetDate: String,
        createdAt: Long = System.currentTimeMillis(),
        enqueueSync: Boolean = true,
        syncId: String = UUID.randomUUID().toString(),
        startDate: String = targetDate,
        sortOrder: Long? = null
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val resolvedOrder = sortOrder ?: (getMaxSortOrder(db) + 1000L)
            val cv = ContentValues().apply {
                put("sync_id", syncId)
                put("title", title.trim())
                put("time_label", timeLabel.trim())
                put("is_daily", if (isDaily) 1 else 0)
                put("target_date", targetDate)
                put("start_date", startDate)
                put("created_at", createdAt)
                put("updated_at", createdAt)
                put("sort_order", resolvedOrder)
            }
            val rowId = db.insert(TABLE_TASKS, null, cv)
            if (enqueueSync && rowId > 0L) {
                val op = SyncOperation(
                    opId = SyncOperation.newOpId(),
                    actor = SyncOperation.ACTOR_PHONE,
                    type = SyncOperation.TYPE_TASK_CREATE,
                    at = createdAt,
                    taskId = syncId,
                    date = targetDate,
                    data = JSONObject().apply {
                        put("title", title.trim())
                        put("time_label", timeLabel.trim())
                        put("is_daily", isDaily)
                        put("target_date", targetDate)
                        put("start_date", startDate)
                        put("sort_order", resolvedOrder)
                    }
                )
                enqueueOutbox(db, op)
            }
            db.setTransactionSuccessful()
            return rowId
        } finally {
            db.endTransaction()
        }
    }

    private fun getMaxSortOrder(db: SQLiteDatabase): Long {
        db.rawQuery("SELECT MAX(sort_order) FROM $TABLE_TASKS", null).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        }
    }

    fun updateTaskSortOrders(orderedSyncIds: List<String>) {
        if (orderedSyncIds.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val currentOrders = mutableMapOf<String, Long>()
            for (syncId in orderedSyncIds) {
                db.query(
                    TABLE_TASKS,
                    arrayOf("sort_order"),
                    "sync_id = ?",
                    arrayOf(syncId),
                    null,
                    null,
                    null
                ).use { if (it.moveToFirst()) currentOrders[syncId] = it.getLong(0) }
            }
            val existingIds = orderedSyncIds.filter { currentOrders.containsKey(it) }
            if (existingIds.isEmpty()) return

            // Reuse existing slot values of participating tasks to avoid colliding with completed/other-date tasks
            val slotValues = existingIds.map { currentOrders[it] ?: 0L }.sorted().toMutableList()
            for (i in 1 until slotValues.size) {
                if (slotValues[i] <= slotValues[i - 1]) {
                    slotValues[i] = slotValues[i - 1] + 100L
                }
            }

            existingIds.forEachIndexed { idx, syncId ->
                val newOrder = slotValues[idx]
                val oldOrder = currentOrders[syncId]
                if (oldOrder != newOrder) {
                    val cv = ContentValues().apply {
                        put("sort_order", newOrder)
                        put("updated_at", now)
                    }
                    db.update(TABLE_TASKS, cv, "sync_id = ?", arrayOf(syncId))
                    enqueueOutbox(
                        db,
                        SyncOperation(
                            opId = SyncOperation.newOpId(),
                            actor = SyncOperation.ACTOR_PHONE,
                            type = SyncOperation.TYPE_TASK_PATCH,
                            at = now,
                            taskId = syncId,
                            data = JSONObject().apply {
                                put("sort_order", newOrder)
                            }
                        )
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateTask(id: Long, title: String, timeLabel: String, isDaily: Boolean, targetDate: String) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val existing = getTaskById(id) ?: return
            val nextStart = if (isDaily && !existing.isDaily) targetDate else existing.startDate
            val cv = ContentValues().apply {
                put("title", title.trim())
                put("time_label", timeLabel.trim())
                put("is_daily", if (isDaily) 1 else 0)
                put("target_date", targetDate)
                put("start_date", nextStart)
                put("updated_at", now)
            }
            db.update(TABLE_TASKS, cv, "id = ?", arrayOf(id.toString()))
            val op = SyncOperation(
                opId = SyncOperation.newOpId(),
                actor = SyncOperation.ACTOR_PHONE,
                type = SyncOperation.TYPE_TASK_PATCH,
                at = now,
                taskId = existing.syncId,
                data = JSONObject().apply {
                    put("title", title.trim())
                    put("time_label", timeLabel.trim())
                    put("is_daily", isDaily)
                    put("target_date", targetDate)
                    put("start_date", nextStart)
                }
            )
            enqueueOutbox(db, op)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun postponeTaskToDate(id: Long, nextDateStr: String) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val existing = getTaskById(id) ?: return
            if (existing.isDaily) return
            val cv = ContentValues().apply {
                put("target_date", nextDateStr)
                put("start_date", nextDateStr)
                put("updated_at", now)
            }
            db.update(TABLE_TASKS, cv, "id = ? AND is_daily = 0", arrayOf(id.toString()))
            val op = SyncOperation(
                opId = SyncOperation.newOpId(),
                actor = SyncOperation.ACTOR_PHONE,
                type = SyncOperation.TYPE_TASK_PATCH,
                at = now,
                taskId = existing.syncId,
                data = JSONObject().apply {
                    put("target_date", nextDateStr)
                    put("start_date", nextDateStr)
                }
            )
            enqueueOutbox(db, op)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun archiveTask(id: Long, endDateExclusive: String): LocalTask? {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val existing = getTaskById(id) ?: return null
            val cv = ContentValues().apply {
                put("end_date_exclusive", endDateExclusive)
                put("deleted_at", now)
                put("updated_at", now)
            }
            db.update(TABLE_TASKS, cv, "id = ?", arrayOf(id.toString()))
            val op = SyncOperation(
                opId = SyncOperation.newOpId(),
                actor = SyncOperation.ACTOR_PHONE,
                type = SyncOperation.TYPE_TASK_ARCHIVE,
                at = now,
                taskId = existing.syncId,
                data = JSONObject().apply {
                    put("end_date_exclusive", endDateExclusive)
                }
            )
            enqueueOutbox(db, op)
            db.setTransactionSuccessful()
            return existing
        } finally {
            db.endTransaction()
        }
    }

    fun restoreTaskFromArchive(task: LocalTask) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                putNull("end_date_exclusive")
                putNull("deleted_at")
                put("updated_at", now)
            }
            db.update(TABLE_TASKS, cv, "id = ?", arrayOf(task.id.toString()))
            val op = SyncOperation(
                opId = SyncOperation.newOpId(),
                actor = SyncOperation.ACTOR_PHONE,
                type = SyncOperation.TYPE_TASK_RESTORE,
                at = now,
                taskId = task.syncId,
                data = JSONObject()
            )
            enqueueOutbox(db, op)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getCompletionsForDate(dateStr: String): Map<String, CompletionRecord> {
        val map = mutableMapOf<String, CompletionRecord>()
        readableDatabase.query(
            TABLE_COMPLETIONS,
            arrayOf("item_key", "comp_date", "completed_at", "done", "title_snapshot", "time_snapshot"),
            "comp_date = ?",
            arrayOf(dateStr),
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                val rec = CompletionRecord(
                    itemKey = c.getString(0),
                    compDate = c.getString(1),
                    completedAt = c.getLong(2),
                    done = c.getInt(3) == 1,
                    titleSnapshot = c.getString(4).orEmpty(),
                    timeSnapshot = c.getString(5).orEmpty()
                )
                map[rec.itemKey] = rec
            }
        }
        return map
    }

    fun getAllDoneCompletions(): List<CompletionRecord> {
        val list = mutableListOf<CompletionRecord>()
        readableDatabase.query(
            TABLE_COMPLETIONS,
            arrayOf("item_key", "comp_date", "completed_at", "done", "title_snapshot", "time_snapshot"),
            "done = 1",
            null,
            null,
            null,
            "comp_date ASC"
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    CompletionRecord(
                        itemKey = c.getString(0),
                        compDate = c.getString(1),
                        completedAt = c.getLong(2),
                        done = true,
                        titleSnapshot = c.getString(4).orEmpty(),
                        timeSnapshot = c.getString(5).orEmpty()
                    )
                )
            }
        }
        return list
    }

    fun setCompleted(
        itemKey: String,
        dateStr: String,
        completed: Boolean,
        titleSnapshot: String = "",
        timeSnapshot: String = "",
        enqueueSync: Boolean = true,
        opId: String = SyncOperation.newOpId(),
        timestamp: Long = System.currentTimeMillis()
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("item_key", itemKey)
                put("comp_date", dateStr)
                put("completed_at", timestamp)
                put("done", if (completed) 1 else 0)
                put("updated_at", timestamp)
                put("last_op_id", opId)
                if (titleSnapshot.isNotEmpty()) put("title_snapshot", titleSnapshot)
                put("time_snapshot", timeSnapshot)
            }
            db.insertWithOnConflict(TABLE_COMPLETIONS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            // Only local synced tasks (task:<uuid>) sync to cloud; calendar events stay local
            if (enqueueSync && itemKey.startsWith(TASK_KEY_PREFIX)) {
                val syncId = itemKey.removePrefix(TASK_KEY_PREFIX)
                val op = SyncOperation(
                    opId = opId,
                    actor = SyncOperation.ACTOR_PHONE,
                    type = SyncOperation.TYPE_COMPLETION_SET,
                    at = timestamp,
                    taskId = syncId,
                    date = dateStr,
                    data = JSONObject().apply {
                        put("done", completed)
                        put("completed_at", timestamp)
                        if (titleSnapshot.isNotEmpty()) put("title_snapshot", titleSnapshot)
                        put("time_snapshot", timeSnapshot)
                    }
                )
                enqueueOutbox(db, op)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun toggleCompletion(
        itemKey: String,
        dateStr: String,
        titleSnapshot: String = "",
        timeSnapshot: String = ""
    ): Boolean {
        val alreadyDone = readableDatabase.query(
            TABLE_COMPLETIONS,
            arrayOf("done"),
            "item_key = ? AND comp_date = ?",
            arrayOf(itemKey, dateStr),
            null,
            null,
            null
        ).use { if (it.moveToFirst()) it.getInt(0) == 1 else false }
        val next = !alreadyDone
        setCompleted(itemKey, dateStr, next, titleSnapshot, timeSnapshot, enqueueSync = true)
        return next
    }

    // Daily Notes
    fun getDailyNote(dateStr: String): DailyNote {
        readableDatabase.query(
            TABLE_NOTES,
            arrayOf("note_date", "user_note", "user_updated_at", "agent_summary", "agent_name", "agent_updated_at", "summary_source_rev"),
            "note_date = ?",
            arrayOf(dateStr),
            null,
            null,
            null
        ).use { c ->
            if (c.moveToFirst()) {
                return DailyNote(
                    date = c.getString(0),
                    userNote = c.getString(1).orEmpty(),
                    userUpdatedAt = c.getLong(2),
                    agentSummary = c.getString(3).orEmpty(),
                    agentName = c.getString(4).orEmpty(),
                    agentUpdatedAt = c.getLong(5),
                    summarySourceRev = c.getString(6).orEmpty()
                )
            }
        }
        return DailyNote(date = dateStr)
    }

    fun getAllNotesWithUserText(): List<DailyNote> {
        val list = mutableListOf<DailyNote>()
        readableDatabase.query(
            TABLE_NOTES,
            arrayOf("note_date", "user_note", "user_updated_at", "agent_summary", "agent_name", "agent_updated_at", "summary_source_rev"),
            "user_note != ''",
            null,
            null,
            null,
            "note_date ASC"
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    DailyNote(
                        date = c.getString(0),
                        userNote = c.getString(1).orEmpty(),
                        userUpdatedAt = c.getLong(2),
                        agentSummary = c.getString(3).orEmpty(),
                        agentName = c.getString(4).orEmpty(),
                        agentUpdatedAt = c.getLong(5),
                        summarySourceRev = c.getString(6).orEmpty()
                    )
                )
            }
        }
        return list
    }

    fun saveUserNote(dateStr: String, text: String, enqueueSync: Boolean = true) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val existing = getDailyNote(dateStr)
            val cv = ContentValues().apply {
                put("note_date", dateStr)
                put("user_note", text)
                put("user_updated_at", now)
                put("agent_summary", existing.agentSummary)
                put("agent_name", existing.agentName)
                put("agent_updated_at", existing.agentUpdatedAt)
                put("summary_source_rev", existing.summarySourceRev)
            }
            db.insertWithOnConflict(TABLE_NOTES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            if (enqueueSync && text != existing.userNote) {
                val op = SyncOperation(
                    opId = SyncOperation.newOpId(),
                    actor = SyncOperation.ACTOR_PHONE,
                    type = SyncOperation.TYPE_NOTE_SET,
                    at = now,
                    date = dateStr,
                    data = JSONObject().apply {
                        put("user_note", text)
                    }
                )
                enqueueOutbox(db, op)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // Sync Outbox / Applied Helpers
    fun enqueueOutbox(db: SQLiteDatabase, op: SyncOperation) {
        val cv = ContentValues().apply {
            put("op_id", op.opId)
            put("payload", op.toJsonLine())
            put("created_at", op.at)
        }
        db.insertWithOnConflict(TABLE_OUTBOX, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun enqueueBootstrapOpsIfNeeded(prefs: PrefsStore) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (!prefs.hasSeededSyncBootstrap) {
                for (task in getAllTasksIncludingArchived()) {
                    val createOpId = deterministicOpId("bootstrap:task:${task.syncId}")
                    val createOp = SyncOperation(
                        opId = createOpId,
                        actor = SyncOperation.ACTOR_PHONE,
                        type = SyncOperation.TYPE_TASK_CREATE,
                        at = task.createdAt,
                        taskId = task.syncId,
                        date = task.targetDate,
                        data = JSONObject().apply {
                            put("title", task.title)
                            put("time_label", task.timeLabel)
                            put("is_daily", task.isDaily)
                            put("target_date", task.targetDate)
                            put("start_date", task.startDate)
                            put("sort_order", task.sortOrder)
                        }
                    )
                    enqueueOutbox(db, createOp)
                    if (!task.endDateExclusive.isNullOrEmpty()) {
                        val archOp = SyncOperation(
                            opId = deterministicOpId("bootstrap:arch:${task.syncId}"),
                            actor = SyncOperation.ACTOR_PHONE,
                            type = SyncOperation.TYPE_TASK_ARCHIVE,
                            at = task.deletedAt ?: task.updatedAt,
                            taskId = task.syncId,
                            data = JSONObject().apply {
                                put("end_date_exclusive", task.endDateExclusive)
                            }
                        )
                        enqueueOutbox(db, archOp)
                    }
                }
                for (rec in getAllDoneCompletions()) {
                    if (!rec.itemKey.startsWith(TASK_KEY_PREFIX)) continue
                    val syncId = rec.itemKey.removePrefix(TASK_KEY_PREFIX)
                    val op = SyncOperation(
                        opId = deterministicOpId("bootstrap:comp:$syncId:${rec.compDate}"),
                        actor = SyncOperation.ACTOR_PHONE,
                        type = SyncOperation.TYPE_COMPLETION_SET,
                        at = rec.completedAt,
                        taskId = syncId,
                        date = rec.compDate,
                        data = JSONObject().apply {
                            put("done", true)
                            put("completed_at", rec.completedAt)
                            if (rec.titleSnapshot.isNotEmpty()) put("title_snapshot", rec.titleSnapshot)
                            put("time_snapshot", rec.timeSnapshot)
                        }
                    )
                    enqueueOutbox(db, op)
                }
                prefs.hasSeededSyncBootstrap = true
            }
            if (prefs.syncNotesEnabled && !prefs.hasSeededNoteBootstrap) {
                for (note in getAllNotesWithUserText()) {
                    val op = SyncOperation(
                        opId = deterministicOpId("bootstrap:note:${note.date}:${note.userUpdatedAt}"),
                        actor = SyncOperation.ACTOR_PHONE,
                        type = SyncOperation.TYPE_NOTE_SET,
                        at = note.userUpdatedAt,
                        date = note.date,
                        data = JSONObject().apply {
                            put("user_note", note.userNote)
                        }
                    )
                    enqueueOutbox(db, op)
                }
                prefs.hasSeededNoteBootstrap = true
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getPendingOutboxOps(): List<SyncOperation> {
        val list = mutableListOf<SyncOperation>()
        readableDatabase.query(
            TABLE_OUTBOX,
            arrayOf("payload"),
            null,
            null,
            null,
            null,
            "created_at ASC"
        ).use { c ->
            while (c.moveToNext()) {
                SyncOperation.fromJsonLine(c.getString(0))?.let { list.add(it) }
            }
        }
        return list
    }

    fun getPendingOutboxCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_OUTBOX", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun confirmOutboxOps(opIds: Collection<String>) {
        if (opIds.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            for (id in opIds) {
                db.delete(TABLE_OUTBOX, "op_id = ?", arrayOf(id))
                val cv = ContentValues().apply {
                    put("op_id", id)
                    put("applied_at", now)
                }
                db.insertWithOnConflict(TABLE_APPLIED, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun applyRemoteOpsInTransaction(
        remoteOps: List<SyncOperation>,
        applyAgentSummary: Boolean,
        applyNotes: Boolean
    ): Int {
        if (remoteOps.isEmpty()) return 0
        val db = writableDatabase
        var appliedCount = 0
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            for (op in remoteOps) {
                if (isOpApplied(db, op.opId)) continue
                when (op.type) {
                    SyncOperation.TYPE_TASK_CREATE -> applyRemoteTaskCreate(db, op)
                    SyncOperation.TYPE_TASK_PATCH -> applyRemoteTaskPatch(db, op)
                    SyncOperation.TYPE_TASK_ARCHIVE -> applyRemoteTaskArchive(db, op)
                    SyncOperation.TYPE_TASK_RESTORE -> applyRemoteTaskRestore(db, op)
                    SyncOperation.TYPE_COMPLETION_SET -> applyRemoteCompletionSet(db, op)
                    SyncOperation.TYPE_NOTE_SET -> if (applyNotes) applyRemoteNoteSet(db, op)
                    SyncOperation.TYPE_SUMMARY_SET -> if (applyAgentSummary) applyRemoteSummarySet(db, op)
                }
                val cv = ContentValues().apply {
                    put("op_id", op.opId)
                    put("applied_at", now)
                }
                db.insertWithOnConflict(TABLE_APPLIED, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                appliedCount++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return appliedCount
    }

    private fun isOpApplied(db: SQLiteDatabase, opId: String): Boolean {
        db.query(TABLE_APPLIED, arrayOf("op_id"), "op_id = ?", arrayOf(opId), null, null, null).use {
            return it.moveToFirst()
        }
    }

    private fun applyRemoteTaskCreate(db: SQLiteDatabase, op: SyncOperation) {
        val syncId = op.taskId ?: return
        val exists = db.query(TABLE_TASKS, arrayOf("id"), "sync_id = ?", arrayOf(syncId), null, null, null)
            .use { it.moveToFirst() }
        if (exists) return
        val d = op.data
        val title = d.optString("title", "").trim()
        if (title.isEmpty()) return
        val targetDate = d.optString("target_date", op.date.orEmpty()).ifBlank {
            LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        }
        val isDaily = d.optBoolean("is_daily", false)
        val startDate = d.optString("start_date", targetDate).ifBlank { targetDate }
        val sortOrder = if (d.has("sort_order")) d.optLong("sort_order", 0L) else (getMaxSortOrder(db) + 1000L)
        val cv = ContentValues().apply {
            put("sync_id", syncId)
            put("title", title)
            put("time_label", d.optString("time_label", "").trim())
            put("is_daily", if (isDaily) 1 else 0)
            put("target_date", targetDate)
            put("start_date", startDate)
            put("created_at", op.at)
            put("updated_at", op.at)
            put("sort_order", sortOrder)
        }
        db.insertWithOnConflict(TABLE_TASKS, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun applyRemoteTaskPatch(db: SQLiteDatabase, op: SyncOperation) {
        val syncId = op.taskId ?: return
        val d = op.data
        val cv = ContentValues().apply {
            if (d.has("title")) put("title", d.optString("title", "").trim())
            if (d.has("time_label")) put("time_label", d.optString("time_label", "").trim())
            if (d.has("is_daily")) put("is_daily", if (d.optBoolean("is_daily")) 1 else 0)
            if (d.has("target_date")) put("target_date", d.optString("target_date"))
            if (d.has("start_date")) put("start_date", d.optString("start_date"))
            if (d.has("sort_order")) put("sort_order", d.optLong("sort_order"))
            put("updated_at", op.at)
        }
        db.update(TABLE_TASKS, cv, "sync_id = ?", arrayOf(syncId))
    }

    private fun applyRemoteTaskArchive(db: SQLiteDatabase, op: SyncOperation) {
        val syncId = op.taskId ?: return
        val endDate = op.data.optString("end_date_exclusive", "").ifBlank {
            LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        }
        val cv = ContentValues().apply {
            put("end_date_exclusive", endDate)
            put("deleted_at", op.at)
            put("updated_at", op.at)
        }
        db.update(TABLE_TASKS, cv, "sync_id = ?", arrayOf(syncId))
    }

    private fun applyRemoteTaskRestore(db: SQLiteDatabase, op: SyncOperation) {
        val syncId = op.taskId ?: return
        val cv = ContentValues().apply {
            putNull("end_date_exclusive")
            putNull("deleted_at")
            put("updated_at", op.at)
        }
        db.update(TABLE_TASKS, cv, "sync_id = ?", arrayOf(syncId))
    }

    private fun applyRemoteCompletionSet(db: SQLiteDatabase, op: SyncOperation) {
        val syncId = op.taskId ?: return
        val dateStr = op.date ?: return
        val key = taskSyncKey(syncId)
        val done = op.data.optBoolean("done", true)
        val compAt = op.data.optLong("completed_at", op.at)
        val cv = ContentValues().apply {
            put("item_key", key)
            put("comp_date", dateStr)
            put("completed_at", compAt)
            put("done", if (done) 1 else 0)
            put("updated_at", op.at)
            put("last_op_id", op.opId)
            if (op.data.has("title_snapshot")) put("title_snapshot", op.data.optString("title_snapshot", ""))
            if (op.data.has("time_snapshot")) put("time_snapshot", op.data.optString("time_snapshot", ""))
        }
        db.insertWithOnConflict(TABLE_COMPLETIONS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun applyRemoteNoteSet(db: SQLiteDatabase, op: SyncOperation) {
        val dateStr = op.date ?: return
        val newText = op.data.optString("user_note", "")
        var existingUpdated = 0L
        var agentSummary = ""
        var agentName = ""
        var agentUpdatedAt = 0L
        var summarySourceRev = ""
        db.query(
            TABLE_NOTES,
            arrayOf("user_updated_at", "agent_summary", "agent_name", "agent_updated_at", "summary_source_rev"),
            "note_date = ?",
            arrayOf(dateStr),
            null, null, null
        ).use { c ->
            if (c.moveToFirst()) {
                existingUpdated = c.getLong(0)
                agentSummary = c.getString(1).orEmpty()
                agentName = c.getString(2).orEmpty()
                agentUpdatedAt = c.getLong(3)
                summarySourceRev = c.getString(4).orEmpty()
            }
        }
        if (op.at >= existingUpdated) {
            val cv = ContentValues().apply {
                put("note_date", dateStr)
                put("user_note", newText)
                put("user_updated_at", op.at)
                put("agent_summary", agentSummary)
                put("agent_name", agentName)
                put("agent_updated_at", agentUpdatedAt)
                put("summary_source_rev", summarySourceRev)
            }
            db.insertWithOnConflict(TABLE_NOTES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun applyRemoteSummarySet(db: SQLiteDatabase, op: SyncOperation) {
        val dateStr = op.date ?: return
        val summary = op.data.optString("agent_summary", "")
        val agentName = op.data.optString("agent_name", op.actor)
        val sourceRev = op.data.optString("source_rev", "")
        var userNote = ""
        var userUpdatedAt = 0L
        var existingAgentUpdated = 0L
        db.query(
            TABLE_NOTES,
            arrayOf("user_note", "user_updated_at", "agent_updated_at"),
            "note_date = ?",
            arrayOf(dateStr),
            null, null, null
        ).use { c ->
            if (c.moveToFirst()) {
                userNote = c.getString(0).orEmpty()
                userUpdatedAt = c.getLong(1)
                existingAgentUpdated = c.getLong(2)
            }
        }
        if (op.at >= existingAgentUpdated) {
            val cv = ContentValues().apply {
                put("note_date", dateStr)
                put("user_note", userNote)
                put("user_updated_at", userUpdatedAt)
                put("agent_summary", summary)
                put("agent_name", agentName)
                put("agent_updated_at", op.at)
                put("summary_source_rev", sourceRev)
            }
            db.insertWithOnConflict(TABLE_NOTES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun readTask(c: android.database.Cursor): LocalTask {
        return LocalTask(
            id = c.getLong(0),
            syncId = c.getString(1).orEmpty(),
            title = c.getString(2).orEmpty(),
            timeLabel = c.getString(3).orEmpty(),
            isDaily = c.getInt(4) == 1,
            targetDate = c.getString(5).orEmpty(),
            startDate = c.getString(6).orEmpty(),
            endDateExclusive = if (c.isNull(7)) null else c.getString(7),
            createdAt = c.getLong(8),
            updatedAt = c.getLong(9),
            deletedAt = if (c.isNull(10)) null else c.getLong(10),
            sortOrder = c.getLong(11)
        )
    }

    companion object {
        @Volatile
        private var instance: ScheduleDbHelper? = null

        fun getInstance(context: Context): ScheduleDbHelper {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: ScheduleDbHelper(context.applicationContext).also { instance = it }
            }
        }

        private const val DB_NAME = "lock_schedule.db"
        private const val DB_VERSION = 3
        private const val TABLE_TASKS = "tasks"
        private const val TABLE_COMPLETIONS = "task_completions"
        private const val TABLE_NOTES = "daily_notes"
        private const val TABLE_OUTBOX = "sync_outbox"
        private const val TABLE_APPLIED = "sync_applied"
        const val TASK_KEY_PREFIX = "task:"

        private val TASK_COLUMNS = arrayOf(
            "id", "sync_id", "title", "time_label", "is_daily",
            "target_date", "start_date", "end_date_exclusive",
            "created_at", "updated_at", "deleted_at", "sort_order"
        )

        fun taskSyncKey(syncId: String): String = "$TASK_KEY_PREFIX$syncId"

        fun deterministicOpId(seed: String): String {
            return UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
        }
    }
}
