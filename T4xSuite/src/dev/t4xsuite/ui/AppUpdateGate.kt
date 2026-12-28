package dev.t4xsuite.ui

import android.content.Context

/** Persisted 7-day gate for the silent launcher update check; no network code here. */
// Pure due rule: no Android types, shared with the host JVM contract test.
internal object AppUpdateGate {
    const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000L

    /** First run and clock rollback are due; a missing/zero timestamp is never "recent". */
    fun isDue(nowMs: Long, lastCheckMs: Long): Boolean =
        lastCheckMs <= 0L || nowMs < lastCheckMs || nowMs - lastCheckMs >= INTERVAL_MS
}
// End pure update gate.

internal object AppUpdatePrefs {
    private const val STORE = "t4x_app_update"
    private const val LAST_CHECK_KEY = "last_update_check_ms"

    fun isDue(context: Context, nowMs: Long): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        return AppUpdateGate.isDue(nowMs, prefs.getLong(LAST_CHECK_KEY, 0L))
    }

    fun markChecked(context: Context, nowMs: Long) {
        context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            .edit().putLong(LAST_CHECK_KEY, nowMs).apply()
    }
}
