package com.droiddeck.launcher.gameport.core.steam

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/KnownAndroidApps.kt

/**
 * The apps that Steam is known to give an Android build, from the public catalogue GamePort ships and keeps up to date. The scan of an account reads these first: they are the games the
 * library shows, a few dozen out of the thousands of apps (demos, tools, DLC, games with no Android build) an account holds, so the list is there within seconds. Null when no catalogue
 * can be read: the scan then reads every app, as before.
 */
fun interface KnownAndroidApps {
    fun ids(): Set<Int>?
}
