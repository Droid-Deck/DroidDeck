package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.BuildConfig

object RuntimeAutoUpdate {
    private const val PREFS = "runtime-auto-update"
    const val MAX_ATTEMPTS = 3
    const val RETRY_MS = 10 * 60_000L

    const val DOWNLOAD_RETRY_MS = 15_000L

    private const val SEEDED = "seeded"

    fun due(installed: String?, release: String?, attempts: Int, lastAt: Long = 0L, now: Long = lastAt + RETRY_MS, first: Boolean = false): Boolean =
        (installed != null || first) && !release.isNullOrEmpty() && release != installed && attempts < MAX_ATTEMPTS &&
            (attempts == 0 || now - lastAt !in 0 until RETRY_MS)

    fun key(appVersion: Int, release: String) = "$appVersion:$release"

    fun claim(context: Context, installed: String?, release: String?, now: Long = System.currentTimeMillis(),
              downloadGapMs: Long = DOWNLOAD_RETRY_MS): Boolean {
        if (release.isNullOrEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = key(BuildConfig.VERSION_CODE, release)
        synchronized(this) {
            val attempts = prefs.getInt(key, 0)
            val first = installed == null && !prefs.getBoolean(SEEDED, false)
            val lastAt = prefs.getLong("$key@at", 0L)
            if (prefs.getBoolean("$key@downloading", false) && now - lastAt !in 0 until downloadGapMs &&
                due(installed, release, 0, first = first)) {
                prefs.edit().putLong("$key@at", now).apply()
                return true
            }
            if (!due(installed, release, attempts, lastAt, now, first)) return false
            val edit = prefs.edit()
            prefs.all.keys.filterNot { it.startsWith("${BuildConfig.VERSION_CODE}:") || it == SEEDED }.forEach { edit.remove(it) }
            edit.putInt(key, attempts + 1).putLong("$key@at", now).apply()
            return true
        }
    }

    /** Marks the download part of an install: one that is cut off, by the network or by Android, resumes without using a try. */
    @JvmStatic
    fun downloading(context: Context, release: String, active: Boolean) {
        val key = key(BuildConfig.VERSION_CODE, release)
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        synchronized(this) {
            if (active) edit.putBoolean("$key@downloading", true).putLong("$key@at", System.currentTimeMillis()) else edit.remove("$key@downloading")
            edit.commit()
        }
    }

    /** False once a runtime was installed, so one the user removed stays away. */
    fun installsItself(context: Context): Boolean =
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(SEEDED, false)

    fun seed(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(SEEDED, false)) prefs.edit().putBoolean(SEEDED, true).apply()
    }
}
