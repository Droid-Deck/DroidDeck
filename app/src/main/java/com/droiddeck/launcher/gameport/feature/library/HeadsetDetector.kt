package com.droiddeck.launcher.gameport.feature.library

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/library/app/gameport/feature/library/HeadsetDetector.kt

import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import javax.inject.Inject

/** Tells whether the app runs on a VR headset, where the VR / Flat tabs make sense. */
fun interface HeadsetDetector {
    fun isHeadset(): Boolean
}

internal class DeviceHeadsetDetector @Inject constructor(
    private val device: DeviceProfile,
) : HeadsetDetector {
    override fun isHeadset(): Boolean = device.isHeadset
}

