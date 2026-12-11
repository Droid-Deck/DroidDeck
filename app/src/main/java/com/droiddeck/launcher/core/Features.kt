package com.droiddeck.launcher.core

import com.droiddeck.launcher.BuildConfig

/**
 * What this build offers. Everything is on except in the Google Play build (`assemblePlay` / `bundlePlay`,
 * `BuildConfig.PLAY_STORE`), where the features that Play policy does not allow are off. The reasons are in
 * docs/play-store.md; the manifest side of each flag is in app/src/play/AndroidManifest.xml.
 */
class Features(playStore: Boolean) {
    /** Adding the user's own executables and game folders. Store installs and their library entries stay. */
    val customGames = !playStore

    /** Updating the app from GitHub releases and test builds instead of through Play. */
    val selfUpdate = !playStore

    /** Installing the bundled Steam shortcuts helper APK. */
    val bundledApkInstall = !playStore

    /** The Kubuntu desktop and the Flatpak, AppImage and other Linux programs the user adds to it. */
    val linuxDesktop = !playStore

    /** Decky Loader and its downloaded plugins. */
    val decky = !playStore

    /** The on-device coding agent and its shell. */
    val agent = !playStore

    /** Pairing with the phone's own Wireless debugging so the app can grant itself settings and run adb shell commands. */
    val selfAdb = !playStore

    /** Asking for All files access instead of working inside the app's folders and the picker. */
    val allFilesAccess = !playStore

    /** Navigation tabs this build leaves out. */
    fun tabOff(key: String): Boolean = when (key) {
        "desktop" -> !linuxDesktop
        "updates" -> !selfUpdate
        "decky" -> !decky
        "agent" -> !agent
        else -> false
    }

    companion object {
        val current = Features(BuildConfig.PLAY_STORE)
    }
}
