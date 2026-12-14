package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/SteamSessionHolder.kt

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Shares the signed-in [SteamSession] between the auth and library repositories. */
class SteamSessionHolder() {
    private val _current = MutableStateFlow<SteamSession?>(null)
    val current: StateFlow<SteamSession?> = _current.asStateFlow()

    fun set(session: SteamSession?) {
        _current.value = session
    }
}
