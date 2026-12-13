package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/Workarounds.kt

/** The player's choice for one workaround: where the developer's list says so (automatic), always, or never. */
enum class WorkaroundMode { AUTO, ON, OFF;
    fun applies(listed: Boolean): Boolean = this == ON || (this == AUTO && listed)
}

/** How a workaround is told on a game's page: the words come from the developer's console, in the two languages. */
data class WorkaroundText(val nameEn: String, val nameFr: String, val textEn: String, val textFr: String) {
    fun name(french: Boolean): String = if (french) nameFr else nameEn
    fun text(french: Boolean): String = if (french) textFr else textEn
}

object Workarounds {
    /** What the injected layer of this version can do (xrlayer/workarounds.h): nothing else is shown or asked for. */
    val KNOWN = listOf("presence", "steam_frame_gpu")

    /** The ones a player can switch on or off on a game's page. The others only make a game work: they are never a setting, and nothing of them is shown. */
    val PLAYER_CHOICE = setOf("presence")

    /**
     * What GamePort does by itself for a game, without the list and without anything for the player: Deadly Delivery (3743090) only signs in through Steam on a Steam Frame.
     */
    private val BUILT_IN = mapOf(3743090 to setOf("steam_frame_gpu"))

    /** The ids to ask the layer for, for [appId]: what is built in, the player's choices, else what the developer's list names ([listed]). */
    fun active(appId: Int, chosen: Map<String, WorkaroundMode>, listed: Set<String>): List<String> = KNOWN.filter { id ->
        id in BUILT_IN[appId].orEmpty() || (chosen[id]?.takeIf { id in PLAYER_CHOICE } ?: WorkaroundMode.AUTO).applies(id in listed)
    }
}
