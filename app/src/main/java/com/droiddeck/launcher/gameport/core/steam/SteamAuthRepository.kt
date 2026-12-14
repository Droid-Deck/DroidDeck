package com.droiddeck.launcher.gameport.core.steam

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/SteamAuthRepository.kt

import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.model.SteamConnection
import kotlinx.coroutines.flow.StateFlow

interface SteamAuthRepository {
    val authState: StateFlow<AuthState>

    /**
     * True while GamePort runs without a connection to Steam: by the player's choice (offline mode) or because
     * Steam could not be reached. The library and installed games still work from what was saved.
     */
    val offline: StateFlow<Boolean>

    /** Why and how: connected, reconnecting, offline by choice, or unreachable. */
    val connection: StateFlow<SteamConnection>

    /** Restores a previous session from the stored refresh token, if any. */
    suspend fun restoreSession()

    /**
     * GamePort is on screen again: connects at once, even when the session was taken by another GamePort or device a moment ago (the player is
     * here now, so this one has it).
     */
    suspend fun resume() = restoreSession()

    /**
     * Closes the connection to Steam without signing out: nothing needs it now. The next [restoreSession] (a game asking for its ticket, the
     * screen coming back) opens it again.
     */
    suspend fun release() {}
}
