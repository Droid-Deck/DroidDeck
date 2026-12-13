package com.droiddeck.launcher.gameport.core.designsystem

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/TrailerSound.kt

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Whether the sound of the trailers is cut. One choice for every trailer of the app (the store's and a game's pages), kept for the next start: sound is on until the player cuts it,
 * and what they chose stays.
 */
object TrailerSound {
    private const val PREFS = "trailer_sound"
    private const val KEY_MUTED = "muted"

    private var loaded = false
    private var mutedState by mutableStateOf(false)

    /** True when the sound is cut. Read from the saved choice the first time. */
    fun isMuted(context: Context): Boolean {
        if (!loaded) {
            mutedState = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MUTED, false)
            loaded = true
        }
        return mutedState
    }

    /** Cuts the sound when it is on, turns it on when it is cut, and keeps the choice. */
    fun toggle(context: Context) {
        val now = !isMuted(context)
        mutedState = now
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MUTED, now).apply()
    }
}
