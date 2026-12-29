package com.spike.lockschedule.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class ScheduleDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_TASKS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                time_label TEXT NOT NULL DEFAULT '',
                is_daily INTEGER NOT NULL DEFAULT 0,
                target_date TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_COMPLETIONS (
                item_key TEXT NOT NULL,
                comp_date TEXT NOT NULL,
                completed_at INTEGER NOT NULL,
                PRIMARY KEY (item_key, comp_date)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun seedIfNeeded(prefs: PrefsStore, todayStr: String) {
        if (prefs.hasSeeded) return
        val now = System.currentTimeMillis()
        insertTask("点一下前面圆圈，体验划掉日程", "", false, todayStr, now)
        insertTask("去通知设置开启「锁屏显示详情」", "", false, todayStr, now + 1)
        prefs.hasSeeded = true
    }

    fun getTasksForDate(dateStr: String): List<LocalTask> {
        val result = mutableListOf<LocalTask>()
        val db = readableDatabase
        db.query(
            TABLE_TASKS,
            arrayOf("id", "title", "time_label", "is_daily", "target_date", "created_at"),
            "is_daily = 1 OR target_date = ?",
            arrayOf(dateStr),
            null,
            null,
            "created_at ASC"
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    LocalTask(
                        id = c.getLong(0),
                        title = c.getString(1),
                        timeLabel = c.getString(2),
                        isDaily = c.getInt(3) == 1,
                        targetDate = c.getString(4),
                        createdAt = c.getLong(5)
                    )
                )
            }
        }
        return result
    }

    fun getTaskById(id: Long): LocalTask? {
        val db = readableDatabase
        db.query(
            TABLE_TASKS,
            arrayOf("id", "title", "time_label", "is_daily", "target_date", "created_at"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { c ->
            if (c.moveToFirst()) {
                return LocalTask(
                    id = c.getLong(0),
                    title = c.getString(1),
                    timeLabel = c.getString(2),
                    isDaily = c.getInt(3) == 1,
                    targetDate = c.getString(4),
                    createdAt = c.getLong(5)
                )
            }
        }
        return null
    }

    fun insertTask(
        title: String,
        timeLabel: String,
        isDaily: Boolean,
        targetDate: String,
        createdAt: Long = System.currentTimeMillis()
    ): Long {
        val cv = ContentValues().apply {
            put("title", title.trim())
            put("time_label", timeLabel.trim())
            put("is_daily", if (isDaily) 1 else 0)
            put("target_date", targetDate)
            put("created_at", createdAt)
        }
        return writableDatabase.insert(TABLE_TASKS, null, cv)
    }

    fun updateTask(id: Long, title: String, timeLabel: String, isDaily: Boolean, targetDate: String) {
        val cv = ContentValues().apply {
            put("title", title.trim())
            put("time_label", timeLabel.trim())
            put("is_daily", if (isDaily) 1 else 0)
            put("target_date", targetDate)
        }
        writableDatabase.update(TABLE_TASKS, cv, "id = ?", arrayOf(id.toString()))
    }

    fun postponeTaskToDate(id: Long, nextDateStr: String) {
        val cv = ContentValues().apply {
            put("target_date", nextDateStr)
        }
        writableDatabase.update(TABLE_TASKS, cv, "id = ? AND is_daily = 0", arrayOf(id.toString()))
    }

    fun deleteTask(id: Long): LocalTask? {
        val existing = getTaskById(id) ?: return null
        writableDatabase.delete(TABLE_TASKS, "id = ?", arrayOf(id.toString()))
        writableDatabase.delete(TABLE_COMPLETIONS, "item_key = ?", arrayOf(localTaskKey(id)))
        return existing
    }

    fun restoreTask(task: LocalTask, wasCompletedDate: String?) {
        val cv = ContentValues().apply {
            put("id", task.id)
            put("title", task.title)
            put("time_label", task.timeLabel)
            put("is_daily", if (task.isDaily) 1 else 0)
            put("target_date", task.targetDate)
            put("created_at", task.createdAt)
        }
        writableDatabase.insertWithOnConflict(TABLE_TASKS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (wasCompletedDate != null) {
            setCompleted(localTaskKey(task.id), wasCompletedDate, true)
        }
    }

    fun getCompletedKeys(dateStr: String): Set<String> {
        val set = mutableSetOf<String>()
        readableDatabase.query(
            TABLE_COMPLETIONS,
            arrayOf("item_key"),
            "comp_date = ?",
            arrayOf(dateStr),
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                set.add(c.getString(0))
            }
        }
        return set
    }

    fun setCompleted(itemKey: String, dateStr: String, completed: Boolean) {
        if (completed) {
            val cv = ContentValues().apply {
                put("item_key", itemKey)
                put("comp_date", dateStr)
                put("completed_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict(
                TABLE_COMPLETIONS, null, cv, SQLiteDatabase.CONFLICT_REPLACE
            )
        } else {
            writableDatabase.delete(
                TABLE_COMPLETIONS,
                "item_key = ? AND comp_date = ?",
                arrayOf(itemKey, dateStr)
            )
        }
    }

    fun toggleCompletion(itemKey: String, dateStr: String): Boolean {
        val already = readableDatabase.query(
            TABLE_COMPLETIONS,
            arrayOf("item_key"),
            "item_key = ? AND comp_date = ?",
            arrayOf(itemKey, dateStr),
            null,
            null,
            null
        ).use { it.moveToFirst() }
        val next = !already
        setCompleted(itemKey, dateStr, next)
        return next
    }

    fun pruneOldCompletions(cutoffDateStr: String) {
        writableDatabase.delete(
            TABLE_COMPLETIONS,
            "comp_date < ?",
            arrayOf(cutoffDateStr)
        )
    }

    companion object {
        private const val DB_NAME = "lock_schedule.db"
        private const val DB_VERSION = 1
        private const val TABLE_TASKS = "tasks"
        private const val TABLE_COMPLETIONS = "task_completions"

        fun localTaskKey(id: Long): String = "local:$id"
    }
}
