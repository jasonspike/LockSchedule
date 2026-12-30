package com.spike.lockschedule.data

import android.content.Context
import com.spike.lockschedule.security.TokenStore
import java.util.UUID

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

    // Preserves legacy SharedPreferences key so existing users keep their dismissed banner state.
    var lockNotifTipDismissed: Boolean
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

    var lockCardMotto: String
        get() = prefs.getString(KEY_LOCK_CARD_MOTTO, "").orEmpty()
        set(value) {
            val cleaned = value.trim().replace(Regex("\\s+"), " ").take(36)
            prefs.edit().putString(KEY_LOCK_CARD_MOTTO, cleaned).apply()
        }

    // 0 = manual / insertion order (default), 1 = sort by time automatically
    var taskSortMode: Int
        get() = prefs.getInt(KEY_TASK_SORT_MODE, SORT_MANUAL)
        set(value) = prefs.edit().putInt(KEY_TASK_SORT_MODE, value).apply()

    // --- Agent Sync (Local PC Bridge [default] or optional GitHub Private Repo) ---

    var syncEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply()

    var syncTransportMode: Int
        get() {
            if (prefs.contains(KEY_SYNC_TRANSPORT_MODE)) {
                return prefs.getInt(KEY_SYNC_TRANSPORT_MODE, SYNC_MODE_BRIDGE)
            }
            // Existing GitHub-configured installs keep GitHub mode transparently.
            return if (prefs.getString(KEY_SYNC_REPO, "").orEmpty().isNotBlank()) {
                SYNC_MODE_GITHUB
            } else {
                SYNC_MODE_BRIDGE
            }
        }
        set(value) = prefs.edit().putInt(KEY_SYNC_TRANSPORT_MODE, value).apply()

    var syncBridgeUrl: String
        get() = prefs.getString(KEY_SYNC_BRIDGE_URL, "").orEmpty().trim().trimEnd('/')
        set(value) = prefs.edit().putString(KEY_SYNC_BRIDGE_URL, value.trim().trimEnd('/')).apply()

    var syncBridgeHost: String
        get() = prefs.getString(KEY_SYNC_BRIDGE_HOST, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_BRIDGE_HOST, value.trim()).apply()

    var syncSpaceId: String
        get() = prefs.getString(KEY_SYNC_SPACE_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_SPACE_ID, value.trim()).apply()

    val syncDeviceId: String
        get() {
            val existing = prefs.getString(KEY_SYNC_DEVICE_ID, "").orEmpty()
            if (existing.isNotBlank()) return existing
            val created = "android-" + UUID.randomUUID().toString().take(12)
            prefs.edit().putString(KEY_SYNC_DEVICE_ID, created).apply()
            return created
        }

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

    // 0 = manual only, -1 = on app open only, 15 / 30 / 60 / 180 = periodic minutes
    var syncIntervalMinutes: Int
        get() = prefs.getInt(KEY_SYNC_INTERVAL_MINUTES, 30)
        set(value) = prefs.edit().putInt(KEY_SYNC_INTERVAL_MINUTES, value).apply()

    var syncEtag: String
        get() = prefs.getString(KEY_SYNC_ETAG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_ETAG, value).apply()

    var syncEtagScope: String
        get() = prefs.getString(KEY_SYNC_ETAG_SCOPE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_ETAG_SCOPE, value).apply()

    var syncPairedScope: String
        get() = prefs.getString(KEY_SYNC_PAIRED_SCOPE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_PAIRED_SCOPE, value).apply()

    var syncOversizedScope: String
        get() = prefs.getString(KEY_SYNC_OVERSIZED_SCOPE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_OVERSIZED_SCOPE, value).apply()

    var syncOversizedSha: String
        get() = prefs.getString(KEY_SYNC_OVERSIZED_SHA, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_OVERSIZED_SHA, value).apply()

    var syncOversizedSize: Long
        get() = prefs.getLong(KEY_SYNC_OVERSIZED_SIZE, 0L)
        set(value) = prefs.edit().putLong(KEY_SYNC_OVERSIZED_SIZE, value.coerceAtLeast(0L)).apply()

    var syncOversizedReason: String
        get() = prefs.getString(KEY_SYNC_OVERSIZED_REASON, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SYNC_OVERSIZED_REASON, value).apply()

    var syncOversizedDetectedAt: Long
        get() = prefs.getLong(KEY_SYNC_OVERSIZED_DETECTED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_SYNC_OVERSIZED_DETECTED_AT, value.coerceAtLeast(0L)).apply()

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

    fun isSyncConfigured(context: Context): Boolean {
        if (!syncEnabled || !TokenStore.hasToken(context)) return false
        return if (syncTransportMode == SYNC_MODE_BRIDGE) {
            syncBridgeUrl.isNotBlank() && syncSpaceId.isNotBlank()
        } else {
            syncRepo.isNotBlank()
        }
    }

    fun currentSyncScope(): String {
        return if (syncTransportMode == SYNC_MODE_BRIDGE) {
            "bridge|$syncBridgeUrl|$syncSpaceId"
        } else {
            "$syncRepo|$syncBranch|$syncPath"
        }
    }

    fun clearOversizedState() {
        prefs.edit()
            .remove(KEY_SYNC_OVERSIZED_SCOPE)
            .remove(KEY_SYNC_OVERSIZED_SHA)
            .remove(KEY_SYNC_OVERSIZED_SIZE)
            .remove(KEY_SYNC_OVERSIZED_REASON)
            .remove(KEY_SYNC_OVERSIZED_DETECTED_AT)
            .apply()
    }

    fun resetPairingStateForScopeChange() {
        prefs.edit()
            .putString(KEY_SYNC_ETAG, "")
            .putString(KEY_SYNC_ETAG_SCOPE, "")
            .putLong(KEY_LAST_SYNC_AT, 0L)
            .putString(KEY_LAST_SYNC_ERROR, "")
            .putString(KEY_SYNC_PAIRED_SCOPE, "")
            .remove(KEY_SYNC_OVERSIZED_SCOPE)
            .remove(KEY_SYNC_OVERSIZED_SHA)
            .remove(KEY_SYNC_OVERSIZED_SIZE)
            .remove(KEY_SYNC_OVERSIZED_REASON)
            .remove(KEY_SYNC_OVERSIZED_DETECTED_AT)
            .apply()
    }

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
        private const val KEY_LOCK_CARD_MOTTO = "lock_card_motto"
        private const val KEY_TASK_SORT_MODE = "task_sort_mode"

        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_SYNC_TRANSPORT_MODE = "sync_transport_mode"
        private const val KEY_SYNC_BRIDGE_URL = "sync_bridge_url"
        private const val KEY_SYNC_BRIDGE_HOST = "sync_bridge_host"
        private const val KEY_SYNC_SPACE_ID = "sync_space_id"
        private const val KEY_SYNC_DEVICE_ID = "sync_device_id"
        private const val KEY_SYNC_REPO = "sync_repo"
        private const val KEY_SYNC_BRANCH = "sync_branch"
        private const val KEY_SYNC_PATH = "sync_path"
        private const val KEY_SYNC_TASKS_ENABLED = "sync_tasks_enabled"
        private const val KEY_SYNC_NOTES_ENABLED = "sync_notes_enabled"
        private const val KEY_SYNC_AGENT_SUMMARY_ENABLED = "sync_agent_summary_enabled"
        private const val KEY_SYNC_INTERVAL_MINUTES = "sync_interval_minutes"
        private const val KEY_SYNC_ETAG = "sync_etag"
        private const val KEY_SYNC_ETAG_SCOPE = "sync_etag_scope"
        private const val KEY_SYNC_PAIRED_SCOPE = "sync_paired_scope"
        private const val KEY_SYNC_OVERSIZED_SCOPE = "sync_oversized_scope"
        private const val KEY_SYNC_OVERSIZED_SHA = "sync_oversized_sha"
        private const val KEY_SYNC_OVERSIZED_SIZE = "sync_oversized_size"
        private const val KEY_SYNC_OVERSIZED_REASON = "sync_oversized_reason"
        private const val KEY_SYNC_OVERSIZED_DETECTED_AT = "sync_oversized_detected_at"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_ERROR = "last_sync_error"
        private const val KEY_HAS_SEEDED_SYNC_BOOTSTRAP = "has_seeded_sync_bootstrap"
        private const val KEY_HAS_SEEDED_NOTE_BOOTSTRAP = "has_seeded_note_bootstrap"

        const val SORT_MANUAL = 0
        const val SORT_BY_TIME = 1

        const val SYNC_MODE_BRIDGE = 0
        const val SYNC_MODE_GITHUB = 1
    }
}
