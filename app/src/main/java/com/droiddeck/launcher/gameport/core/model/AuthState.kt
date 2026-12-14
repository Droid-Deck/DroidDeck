package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/AuthState.kt

data class SteamAccount(
    val steamId: Long,
    val displayName: String,
)

sealed interface AuthState {
    /** Checking for a saved session at startup; the sign-in prompt must wait for the answer. */
    data object Connecting : AuthState

    data object SignedOut : AuthState

    data class SignedIn(val account: SteamAccount) : AuthState
}

/** How GamePort stands with Steam while someone is signed in. */
enum class SteamConnection {
    /** Connected. */
    ONLINE,

    /** Not connected, and trying again by itself. */
    CONNECTING,

    /** Not connected, and the attempts to reconnect ran out for now. */
    UNREACHABLE,
}
