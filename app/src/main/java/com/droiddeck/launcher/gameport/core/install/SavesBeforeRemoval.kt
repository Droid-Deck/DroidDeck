package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/SavesBeforeRemoval.kt

/**
 * Sends the saves of a game to Steam before its copy on the device is removed (when the game is installed again under another name): what the game kept in its own folder
 * goes with it. Provided by the part of GamePort that talks to Steam Cloud.
 */
interface SavesBeforeRemoval {
    /** Asks the game's copy installed as [packageName] to send its saves now, and waits a short while for it. Never fails: a game that cannot answer is left as it is. True when the saves were sent in time; false when GamePort is offline or they did not go in time, so the copy must not be removed before another one is installed. */
    suspend fun sendBeforeRemoval(packageName: String): Boolean
}
