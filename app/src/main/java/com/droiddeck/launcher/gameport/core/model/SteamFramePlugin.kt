package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/SteamFramePlugin.kt

/**
 * What an installed game says of Valve's Unreal plugin for the Steam Frame (see the patch `SteamFrameExtensionsPatch`): whether the game carries it, and whether GamePort offers
 * the plugin's extensions to it, which is what makes the Frame's d-pad appear in the table the game exposes.
 */
enum class SteamFramePluginState {
    /** The game does not carry the plugin (or is not installed, or was patched before GamePort looked for it): nothing to choose. */
    NONE,

    /** The game carries the plugin and GamePort does not offer its extensions: the player turned it off, or this device is not one where it was seen to work. */
    AVAILABLE,

    /** The game carries the plugin and its extensions are offered: the game exposes the Frame's d-pad. */
    OFFERED,
    ;

    /** True when the game carries the plugin, offered or not. */
    val carriesPlugin: Boolean get() = this != NONE

    /** What a vote says: true when the extensions were offered, false when the game carries the plugin and they were not, null when there is no plugin to speak of. */
    val vote: Boolean? get() = when (this) {
        NONE -> null
        AVAILABLE -> false
        OFFERED -> true
    }
}
