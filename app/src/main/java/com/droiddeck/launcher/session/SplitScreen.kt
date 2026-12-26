package com.droiddeck.launcher.session

import android.content.res.Resources
import android.os.Build

object SplitScreen {
    // Older versions only honour FLAG_ACTIVITY_LAUNCH_ADJACENT once the task is already in split screen.
    private const val OPENS_FROM_FULLSCREEN = 32

    fun available(sdk: Int, supported: Boolean, gameOnMonitor: Boolean): Boolean =
        sdk >= OPENS_FROM_FULLSCREEN && supported && !gameOnMonitor

    fun available(gameOnMonitor: Boolean): Boolean = available(Build.VERSION.SDK_INT, supportedBySystem(), gameOnMonitor)

    // Android reports picture in picture as multi-window too.
    fun active(multiWindow: Boolean, pictureInPicture: Boolean): Boolean = multiWindow && !pictureInPicture

    private fun supportedBySystem(): Boolean =
        listOf("config_supportsMultiWindow", "config_supportsSplitScreenMultiWindow").all(::systemFlag)

    private fun systemFlag(name: String): Boolean = runCatching {
        val system = Resources.getSystem()
        val id = system.getIdentifier(name, "bool", "android")
        id == 0 || system.getBoolean(id)
    }.getOrDefault(true)
}
