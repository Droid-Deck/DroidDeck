package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/TicketDenials.kt

import android.content.Context
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The games for which Steam refused the ownership ticket (`AccessDenied`: the account holds no license of the app, as for a demo or a game taken off the store), remembered until a ticket
 * is given for them again. The game's page says so, since such a game cannot sign in with Steam and the player would otherwise be left on a loading screen with no word.
 */
@Singleton
class TicketDenials @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("gameport_ticket_denied", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(prefs.all.keys.mapNotNull { it.toIntOrNull() }.toSet())

    /** The ids of the games whose last ticket was refused for lack of a license. */
    val denied: StateFlow<Set<Int>> = state

    fun refused(appId: Int) {
        if (appId in state.value) return
        prefs.edit().putBoolean(appId.toString(), true).apply()
        state.value = state.value + appId
    }

    fun given(appId: Int) {
        if (appId !in state.value) return
        prefs.edit().remove(appId.toString()).apply()
        state.value = state.value - appId
    }
}
