package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/DeviceScope.kt

/**
 * Whether a line that the relay limits to some devices holds for a device that goes by [names] (its kind, the name people know it by, what it calls itself). [devices] are kinds
 * ("quest", "pico", "phone", "tablet", "other") and model names ("Quest 3"), none meaning every device; [codes] are the model codes and codenames of the named devices, given by the
 * relay so the app keeps no list of names. Shared by every list the relay limits by device (the incompatible games, the messages of a game).
 */
internal fun heldOnDevice(devices: List<String>, codes: List<String>, names: Set<String>): Boolean {
    if (devices.isEmpty()) return true
    val own = names.map(::plainDeviceName).toSet()
    return devices.any { plainDeviceName(it) in own } || codes.any { plainDeviceName(it) in own }
}

private fun plainDeviceName(name: String): String = name.trim().lowercase().removePrefix("meta ").removePrefix("oculus ").trim()
