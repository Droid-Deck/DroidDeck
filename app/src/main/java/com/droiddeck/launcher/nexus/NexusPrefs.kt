package com.droiddeck.launcher.nexus

import android.content.Context
import androidx.compose.runtime.mutableStateOf

/** How the Nexus Mods tab browses. Adult mods stay hidden until the user turns them on. */
object NexusPrefs {
    private const val ADULT = "show_adult"
    private var loaded = false

    val showAdult = mutableStateOf(false)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("nexus", Context.MODE_PRIVATE)

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        showAdult.value = prefs(context).getBoolean(ADULT, false)
    }

    fun setShowAdult(context: Context, on: Boolean) {
        showAdult.value = on
        prefs(context).edit().putBoolean(ADULT, on).apply()
    }
}
