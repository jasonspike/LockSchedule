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
    }
}
