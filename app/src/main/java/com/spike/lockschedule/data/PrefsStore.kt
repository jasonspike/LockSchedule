package com.spike.lockschedule.data

import android.content.Context

class PrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var lockCardEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOCK_CARD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LOCK_CARD_ENABLED, value).apply()

    var autoHideWhenAllDone: Boolean
        get() = prefs.getBoolean(KEY_AUTO_HIDE_ALL_DONE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_HIDE_ALL_DONE, value).apply()

    var calendarSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALENDAR_SYNC, false)
        set(value) = prefs.edit().putBoolean(KEY_CALENDAR_SYNC, value).apply()

    var privacyMode: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_PRIVACY_MODE, value).apply()

    var notifPage: Int
        get() = prefs.getInt(KEY_NOTIF_PAGE, 0)
        set(value) = prefs.edit().putInt(KEY_NOTIF_PAGE, value.coerceAtLeast(0)).apply()

    var lastCollapsedCompleteAt: Long
        get() = prefs.getLong(KEY_LAST_COLLAPSED_COMPLETE_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_COLLAPSED_COMPLETE_AT, value).apply()

    var hasSeeded: Boolean
        get() = prefs.getBoolean(KEY_HAS_SEEDED, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SEEDED, value).apply()

    var colorOsTipDismissed: Boolean
        get() = prefs.getBoolean(KEY_COLOROS_TIP_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_COLOROS_TIP_DISMISSED, value).apply()

    var autoCheckUpdate: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATE, value).apply()

    var lastUpdateCheckAt: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_AT, value).apply()

    var ignoredVersionCode: Int
        get() = prefs.getInt(KEY_IGNORED_VERSION_CODE, 0)
        set(value) = prefs.edit().putInt(KEY_IGNORED_VERSION_CODE, value).apply()

    var updateMirrorPrefix: String
        get() = prefs.getString(KEY_UPDATE_MIRROR_PREFIX, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_UPDATE_MIRROR_PREFIX, value.trim()).apply()

    // Cloud Sync (Agent <-> Phone)
    var syncEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply()

    var syncRepo: String
        get() = prefs.getString(KEY_SYNC_REPO, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_REPO, value.trim()).apply()

    var syncBranch: String
        get() = prefs.getString(KEY_SYNC_BRANCH, "main").orEmpty().ifBlank { "main" }
        set(value) = prefs.edit().putString(KEY_SYNC_BRANCH, value.trim().ifBlank { "main" }).apply()

    var syncPath: String
        get() = prefs.getString(KEY_SYNC_PATH, "sync/head.jsonl").orEmpty().ifBlank { "sync/head.jsonl" }
        set(value) = prefs.edit().putString(KEY_SYNC_PATH, value.trim().ifBlank { "sync/head.jsonl" }).apply()

    var syncTasksEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_TASKS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_TASKS_ENABLED, value).apply()

    // Default OFF for privacy: user explicitly opts in to share diary with Agent
    var syncNotesEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_NOTES_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_NOTES_ENABLED, value).apply()

    var syncAgentSummaryEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_AGENT_SUMMARY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_AGENT_SUMMARY_ENABLED, value).apply()

    // 0 = manual only, -1 = on app open only, 30 / 60 / 180 = periodic minutes
    var syncIntervalMinutes: Int
        get() = prefs.getInt(KEY_SYNC_INTERVAL_MINUTES, 60)
        set(value) = prefs.edit().putInt(KEY_SYNC_INTERVAL_MINUTES, value).apply()

    var syncEtag: String
        get() = prefs.getString(KEY_SYNC_ETAG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_ETAG, value).apply()

    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNC_AT, value).apply()

    var lastSyncError: String
        get() = prefs.getString(KEY_LAST_SYNC_ERROR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_SYNC_ERROR, value).apply()

    var hasSeededSyncBootstrap: Boolean
        get() = prefs.getBoolean(KEY_HAS_SEEDED_SYNC_BOOTSTRAP, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SEEDED_SYNC_BOOTSTRAP, value).apply()

    var hasSeededNoteBootstrap: Boolean
        get() = prefs.getBoolean(KEY_HAS_SEEDED_NOTE_BOOTSTRAP, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SEEDED_NOTE_BOOTSTRAP, value).apply()

    // Lock-screen display mode: 0 = notification, 1 = accessibility overlay (recommended), 2 = fullscreen lock activity
    var lockDisplayMode: Int
        get() = prefs.getInt(KEY_LOCK_DISPLAY_MODE, MODE_NOTIFICATION)
        set(value) = prefs.edit().putInt(KEY_LOCK_DISPLAY_MODE, value).apply()

    var lockCardTopPercent: Int
        get() = prefs.getInt(KEY_LOCK_CARD_TOP_PERCENT, 26).coerceIn(18, 62)
        set(value) = prefs.edit().putInt(KEY_LOCK_CARD_TOP_PERCENT, value.coerceIn(18, 62)).apply()

    // 0 = dark smoked glass, 1 = light frosted glass
    var lockCardGlassStyle: Int
        get() = prefs.getInt(KEY_LOCK_CARD_GLASS_STYLE, GLASS_DARK)
        set(value) = prefs.edit().putInt(KEY_LOCK_CARD_GLASS_STYLE, value).apply()

    // 0 = always pinned at top (below clock), 1 = smartly avoid visible lock-screen notifications
    var lockCardPositionPolicy: Int
        get() = prefs.getInt(KEY_LOCK_CARD_POSITION_POLICY, POSITION_PIN_TOP)
        set(value) = prefs.edit().putInt(KEY_LOCK_CARD_POSITION_POLICY, value).apply()

    var lockCardMotto: String
        get() = prefs.getString(KEY_LOCK_CARD_MOTTO, "").orEmpty()
        set(value) {
            val cleaned = value.trim().replace(Regex("\\s+"), " ").take(36)
            prefs.edit().putString(KEY_LOCK_CARD_MOTTO, cleaned).apply()
        }

    var lockCardAllowNotifFallback: Boolean
        get() = prefs.getBoolean(KEY_LOCK_CARD_ALLOW_NOTIF_FALLBACK, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCK_CARD_ALLOW_NOTIF_FALLBACK, value).apply()

    var lockCardOpacityPercent: Int
        get() = prefs.getInt(KEY_LOCK_CARD_OPACITY_PERCENT, 88).coerceIn(55, 96)
        set(value) = prefs.edit().putInt(KEY_LOCK_CARD_OPACITY_PERCENT, value.coerceIn(55, 96)).apply()

    var lockKeepAliveGuard: Boolean
        get() = prefs.getBoolean(KEY_LOCK_KEEP_ALIVE_GUARD, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCK_KEEP_ALIVE_GUARD, value).apply()

    var lastLockError: String
        get() = prefs.getString(KEY_LAST_LOCK_ERROR, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_LOCK_ERROR, value).apply()

    // 0 = manual / insertion order (default), 1 = sort by time automatically
    var taskSortMode: Int
        get() = prefs.getInt(KEY_TASK_SORT_MODE, SORT_MANUAL)
        set(value) = prefs.edit().putInt(KEY_TASK_SORT_MODE, value).apply()

    companion object {
        private const val PREFS_NAME = "lock_schedule_prefs"
        private const val KEY_LOCK_CARD_ENABLED = "lock_card_enabled"
        private const val KEY_AUTO_HIDE_ALL_DONE = "auto_hide_all_done"
        private const val KEY_CALENDAR_SYNC = "calendar_sync"
        private const val KEY_PRIVACY_MODE = "privacy_mode"
        private const val KEY_NOTIF_PAGE = "notif_page"
        private const val KEY_LAST_COLLAPSED_COMPLETE_AT = "last_collapsed_complete_at"
        private const val KEY_HAS_SEEDED = "has_seeded"
        private const val KEY_COLOROS_TIP_DISMISSED = "coloros_tip_dismissed"
        private const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
        private const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"
        private const val KEY_IGNORED_VERSION_CODE = "ignored_version_code"
        private const val KEY_UPDATE_MIRROR_PREFIX = "update_mirror_prefix"

        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_SYNC_REPO = "sync_repo"
        private const val KEY_SYNC_BRANCH = "sync_branch"
        private const val KEY_SYNC_PATH = "sync_path"
        private const val KEY_SYNC_TASKS_ENABLED = "sync_tasks_enabled"
        private const val KEY_SYNC_NOTES_ENABLED = "sync_notes_enabled"
        private const val KEY_SYNC_AGENT_SUMMARY_ENABLED = "sync_agent_summary_enabled"
        private const val KEY_SYNC_INTERVAL_MINUTES = "sync_interval_minutes"
        private const val KEY_SYNC_ETAG = "sync_etag"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_ERROR = "last_sync_error"
        private const val KEY_HAS_SEEDED_SYNC_BOOTSTRAP = "has_seeded_sync_bootstrap"
        private const val KEY_HAS_SEEDED_NOTE_BOOTSTRAP = "has_seeded_note_bootstrap"
        private const val KEY_LOCK_DISPLAY_MODE = "lock_display_mode"
        private const val KEY_LOCK_CARD_TOP_PERCENT = "lock_card_top_percent"
        private const val KEY_LOCK_CARD_GLASS_STYLE = "lock_card_glass_style"
        private const val KEY_LOCK_CARD_POSITION_POLICY = "lock_card_position_policy"
        private const val KEY_LOCK_CARD_MOTTO = "lock_card_motto"
        private const val KEY_LOCK_CARD_ALLOW_NOTIF_FALLBACK = "lock_card_allow_notif_fallback"
        private const val KEY_LOCK_CARD_OPACITY_PERCENT = "lock_card_opacity_percent"
        private const val KEY_LOCK_KEEP_ALIVE_GUARD = "lock_keep_alive_guard"
        private const val KEY_LAST_LOCK_ERROR = "last_lock_error"
        private const val KEY_TASK_SORT_MODE = "task_sort_mode"

        const val MODE_NOTIFICATION = 0
        const val MODE_ACCESSIBILITY_OVERLAY = 1
        const val MODE_LOCK_ACTIVITY = 2
        const val GLASS_DARK = 0
        const val GLASS_LIGHT = 1
        const val POSITION_PIN_TOP = 0
        const val POSITION_SMART_AVOID = 1
        const val SORT_MANUAL = 0
        const val SORT_BY_TIME = 1
    }
}
