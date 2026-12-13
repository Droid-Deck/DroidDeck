package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/TokenStore.kt

data class StoredCredentials(val accountName: String, val refreshToken: String)

/** Persists the Steam refresh token. Implementations must keep it encrypted at rest. */
interface TokenStore {
    fun load(): StoredCredentials?

    fun save(credentials: StoredCredentials)

    fun clear()
}
