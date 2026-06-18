package com.danielalonge.callrecorder

import android.content.Context
import android.content.SharedPreferences

/**
 * Thin wrapper around SharedPreferences for the handful of settings this app needs:
 * whether the background recording service should be active, where files get written,
 * and whether mic/caller audio should be split into two files or mixed into one.
 */
class PrefsManager(context: Context) {

    enum class RecordMode {
        SINGLE_MIXED,
        SPLIT_TWO_FILES;

        companion object {
            fun fromOrdinalSafe(ordinal: Int): RecordMode =
                values().getOrElse(ordinal) { SINGLE_MIXED }
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serviceEnabled: Boolean
        get() = prefs.getBoolean(KEY_SERVICE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SERVICE_ENABLED, value).apply()

    var recordLocation: String
        get() = prefs.getString(KEY_RECORD_LOCATION, DEFAULT_RECORD_LOCATION) ?: DEFAULT_RECORD_LOCATION
        set(value) = prefs.edit().putString(KEY_RECORD_LOCATION, value).apply()

    var recordMode: RecordMode
        get() = RecordMode.fromOrdinalSafe(prefs.getInt(KEY_RECORD_MODE, RecordMode.SINGLE_MIXED.ordinal))
        set(value) = prefs.edit().putInt(KEY_RECORD_MODE, value.ordinal).apply()

    companion object {
        private const val PREFS_NAME = "call_recorder_prefs"
        private const val KEY_SERVICE_ENABLED = "service_enabled"
        private const val KEY_RECORD_LOCATION = "record_location"
        private const val KEY_RECORD_MODE = "record_mode"
        const val DEFAULT_RECORD_LOCATION = "/sdcard/CallRecordings"
    }
}
