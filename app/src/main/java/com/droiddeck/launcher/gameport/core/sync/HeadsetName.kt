package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/HeadsetName.kt

/**
 * The headset name a game is shown, from the device and the controls the game reads on it. A game that has the Quest's controls picks the pictures of its controllers from the name of
 * the headset, and any name it does not know gives a generic pad (Moss II shows a PS4 pad on a Pico). The closest name to the device is always kept when the game can know it:
 * - the game reads a table of the device's own controllers (`native`) -> the real name, the game knows this device;
 * - on a Pico, the game reads the Quest's controls (`touch`) -> the name of a Quest ("Oculus Quest2", vendor 10291), the nearest headset the game was made for;
 * - any other case (the Steam Frame's controls, a Quest, a flat device, nothing known yet) -> the real name.
 * What a game does with a name beyond the pictures (a quality level by headset) cannot be read from it, so only the first case above is changed. Empty means the real name.
 */
internal object HeadsetName {
    const val QUEST = "Oculus Quest2|10291"

    fun shownTo(family: String?, used: String?): String = if (family == "pico" && used == "touch") QUEST else ""
}
