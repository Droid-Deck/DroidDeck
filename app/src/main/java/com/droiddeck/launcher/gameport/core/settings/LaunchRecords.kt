package com.droiddeck.launcher.gameport.core.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/settings/LaunchRecords.kt

import android.content.Context
import com.droiddeck.launcher.gameport.core.model.LaunchChoice
import com.droiddeck.launcher.gameport.core.model.LaunchRecord
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The arguments the games were last started with, kept on this device. The rules are in [LaunchRecord]. */
@Singleton
class LaunchRecords @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("gameport_launches", Context.MODE_PRIVATE)

    /** The arguments of the last run of [appId], or null when they are not known. */
    fun inUse(appId: Int): LaunchChoice? = read(appId).inUse

    fun asked(appId: Int, choice: LaunchChoice, now: Long = System.currentTimeMillis()) = update(appId) { it.asked(choice, now) }

    fun running(appId: Int, process: Int, now: Long = System.currentTimeMillis()) = update(appId) { it.running(process, now) }

    fun forget(appId: Int) = prefs.edit().remove("$appId").apply()

    private fun read(appId: Int): LaunchRecord = LaunchRecord.fromJson(prefs.getString("$appId", null))

    @Synchronized
    private fun update(appId: Int, change: (LaunchRecord) -> LaunchRecord) {
        val before = read(appId)
        val after = change(before)
        if (after != before) prefs.edit().putString("$appId", after.toJson()).apply()
    }
}
