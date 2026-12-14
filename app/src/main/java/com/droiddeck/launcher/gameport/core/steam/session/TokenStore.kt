package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/TokenStore.kt

data class StoredCredentials(val accountName: String, val refreshToken: String)

/** Where the Steam refresh token comes from. */
fun interface TokenStore {
    fun load(): StoredCredentials?
}
