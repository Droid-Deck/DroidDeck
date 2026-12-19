package com.droiddeck.launcher.input

import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.view.Display

object DesktopControlsPolicy {
    private const val FEATURE_PC = "android.hardware.type.pc"
    private const val FEATURE_ARC = "org.chromium.arc"
    private const val FEATURE_ARC_DEVICE_MANAGEMENT = "org.chromium.arc.device_management"
    private const val SEM_DESKTOP_MODE_ENABLED = 1

    fun shouldAutoHide(
        context: Context,
        displayManager: DisplayManager,
        activityDisplayId: Int,
        pointerAttached: Boolean,
    ): Boolean {
        val config = context.resources.configuration
        val pm = context.packageManager
        val externalDisplay = activityDisplayId != Display.DEFAULT_DISPLAY &&
            displayManager.getDisplay(activityDisplayId)?.let { !DualScreen.builtIn(it) } == true
        val pcFeature = pm.hasSystemFeature(FEATURE_PC) ||
            pm.hasSystemFeature(FEATURE_ARC) ||
            pm.hasSystemFeature(FEATURE_ARC_DEVICE_MANAGEMENT)
        return shouldAutoHide(
            externalActivityDisplay = externalDisplay,
            samsungDesktopMode = isSamsungDesktopMode(config),
            pcDesktopOs = pcFeature,
            noTouchscreen = config.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH,
            deskUiMode = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK,
            pointerAttached = pointerAttached,
        )
    }

    internal fun shouldAutoHide(
        externalActivityDisplay: Boolean,
        samsungDesktopMode: Boolean,
        pcDesktopOs: Boolean,
        noTouchscreen: Boolean,
        deskUiMode: Boolean,
        pointerAttached: Boolean,
    ): Boolean =
        externalActivityDisplay ||
            samsungDesktopMode ||
            pcDesktopOs ||
            noTouchscreen ||
            (deskUiMode && pointerAttached)

    internal fun isSamsungDesktopMode(config: Configuration): Boolean =
        runCatching {
            config.javaClass.getField("semDesktopModeEnabled").getInt(config) == SEM_DESKTOP_MODE_ENABLED
        }.getOrDefault(false)
}
