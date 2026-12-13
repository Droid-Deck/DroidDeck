package com.droiddeck.launcher.gameport.core.sync

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/sync/ControllerProfileExtras.kt

import com.droiddeck.launcher.gameport.core.model.ControllerProfile
import com.droiddeck.launcher.gameport.core.model.PresentedControllers

/**
 * The optional extras a game's hook adds to the controller report, read apart from the ones that always came: the profiles the game proposed, which
 * table was used and what became of the player's choice. A hook that does not send them, or sends them badly, changes nothing.
 */
data class ControllerProfileExtras(
    val profiles: List<ControllerProfile>? = null,
    /** What the layer says it was asked: `auto`, `frame` or `touch`, or null. */
    val present: String? = null,
    /** What became of the choice: `applied`, `fallback` or `ignored`, or null. */
    val presented: String? = null,
    /** The table that was translated or used: `frame`, `touch`, `native` or `none`, or null. */
    val used: String? = null,
    /** The profile of the table the game is read through when it is not the Steam Frame's, or null. */
    val table: String? = null,
    /** The controls that table binds; null when the hook did not send any. */
    val tableControls: List<com.droiddeck.launcher.gameport.core.model.ControlRef>? = null,
    /** The controls of the game's Steam Frame table, whichever table is in use; null when the hook did not send any. */
    val frameControls: List<com.droiddeck.launcher.gameport.core.model.ControlRef>? = null,
    /** The controls of the game's Quest table and of the table of the device's own controllers; null when the hook did not send any. */
    val touchControls: List<com.droiddeck.launcher.gameport.core.model.ControlRef>? = null,
    val nativeControls: List<com.droiddeck.launcher.gameport.core.model.ControlRef>? = null,
) {
    companion object {
        private val PRESENT = setOf("auto", "frame", "touch")
        private val PRESENTED = setOf("applied", "fallback", "ignored")
        private val USED = setOf("frame", "touch", "native", "none")

        /** From the raw values of the call: entries that are malformed are dropped, an unknown word is null, the list is capped. */
        fun of(profiles: Array<String>?, present: String?, presented: String?, used: String?, table: String? = null, tableControls: Array<String>? = null, frameControls: Array<String>? = null, touchControls: Array<String>? = null, nativeControls: Array<String>? = null) = ControllerProfileExtras(
            profiles = profiles?.mapNotNull(ControllerProfile::parseEntry)?.let(ControllerProfile::cleanAll)?.takeIf { it.isNotEmpty() },
            present = present?.trim()?.takeIf { it in PRESENT },
            presented = presented?.trim()?.takeIf { it in PRESENTED },
            used = used?.trim()?.takeIf { it in USED },
            table = table?.let(ControllerProfile::cleanTable)?.takeIf { it.isNotEmpty() },
            tableControls = tableControls?.mapNotNull { com.droiddeck.launcher.gameport.core.model.ControlRef.parse(it.trim()) }?.let(ControllerProfile::cleanTableControls),
            frameControls = frameControls?.mapNotNull { com.droiddeck.launcher.gameport.core.model.ControlRef.parse(it.trim()) }?.let(ControllerProfile::cleanTableControls),
            touchControls = touchControls?.mapNotNull { com.droiddeck.launcher.gameport.core.model.ControlRef.parse(it.trim()) }?.let(ControllerProfile::cleanTableControls),
            nativeControls = nativeControls?.mapNotNull { com.droiddeck.launcher.gameport.core.model.ControlRef.parse(it.trim()) }?.let(ControllerProfile::cleanTableControls),
        )

        fun read(extras: android.os.Bundle) = of(
            extras.getStringArray("profiles"), extras.getString("present"), extras.getString("presented"), extras.getString("used"),
            extras.getString("table"), extras.getStringArray("tableControls"), extras.getStringArray("frameControls"), extras.getStringArray("touchControls"), extras.getStringArray("nativeControls"),
        )
    }
}

/** What the hook is given in the config about the controllers to present: the choice, and the older boolean for hooks that only know that one. No game is automatic. */
data class ControllerPresentation(val present: String, val preferFrame: Boolean) {
    companion object {
        fun of(presented: PresentedControllers?): ControllerPresentation {
            val choice = presented ?: PresentedControllers.AUTO
            return ControllerPresentation(choice.key, choice == PresentedControllers.FRAME)
        }
    }
}
