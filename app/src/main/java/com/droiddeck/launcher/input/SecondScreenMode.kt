package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs

enum class SecondScreenMode(val id: String, @StringRes val label: Int, val bindings: String? = null) {
    NONE("none", R.string.second_mode_none),
    MENU("menu", R.string.touch_droiddeck_menu),
    KEYBOARD_TRACKPAD("keyboard-trackpad", R.string.second_mode_keyboard_trackpad, InputStockLayouts.TRACKPAD),
    TERMINAL("terminal", R.string.second_mode_terminal),
    DECK_CONTROLS("deck-controls", R.string.second_mode_deck_controls, InputStockLayouts.DECK),
    CUSTOM_CONTROLS("custom-controls", R.string.input_profile_controls_mode),
    IN_GAME_STATS("in-game-stats", R.string.bottom_page_telemetry),
    DOWNLOADS("downloads", R.string.bottom_page_downloads),
    SCREENSHOTS("screenshots", R.string.bottom_page_screenshots),
    CHAT_VOICE("chat-voice", R.string.bottom_page_chat),
    GUIDES("guides", R.string.bottom_page_guides),
    MIRROR("mirror", R.string.bottom_page_mirror),
    COMPANION("companion", R.string.bottom_page_companion),
    STEAM_QAM("steam-qam", R.string.bottom_qam_title),
    ART("art", R.string.bottom_art_title),
    FILES("files", R.string.fm_rail_title),
    DESKTOP("desktop", R.string.second_mode_desktop);

    val dashboardPanel: Boolean get() = this in dashboardPanels

    val sessionPanel: Boolean get() = dashboardPanel || this == GUIDES || this == FILES || this == MIRROR || this == COMPANION || this == STEAM_QAM || this == ART

    val controls: Boolean get() = this == CUSTOM_CONTROLS || bindings != null

    fun panel(context: Context): String? = if (this == DECK_CONTROLS) SessionPrefs.deckPanel(context).bindings else bindings

    companion object {
        internal val dashboardPanels = listOf(IN_GAME_STATS, DOWNLOADS, SCREENSHOTS, CHAT_VOICE)

        /** Read the last Dashboard tab when upgrading a saved Dashboard choice. */
        internal fun savedPanelId(remembered: String?, legacyDashboardPage: String? = null): String? =
            if (remembered != "dashboard") remembered else when (legacyDashboardPage) {
                "downloads" -> DOWNLOADS.id
                "screenshots" -> SCREENSHOTS.id
                "chat" -> CHAT_VOICE.id
                else -> IN_GAME_STATS.id
            }

        internal fun gamePanelId(saved: String?, global: String?, legacyDashboardPage: String?): String? = when {
            saved != null -> savedPanelId(saved, legacyDashboardPage)
            global == "dashboard" && legacyDashboardPage != null -> savedPanelId(global, legacyDashboardPage)
            else -> null
        }

        /** The last selected panel, if still available, or the DroidDeck menu. */
        fun opening(remembered: String?, deckPad: Boolean, sessionPanels: Boolean = false, bottomDesktop: Boolean = false,
            steam: Boolean = false): SecondScreenMode {
            val id = savedPanelId(remembered)
            return entries.firstOrNull {
                it != NONE && it.id == id && (it != DECK_CONTROLS || deckPad) &&
                    (!it.sessionPanel || sessionPanels) && (it != STEAM_QAM && it != ART || steam) &&
                    (it != DESKTOP || bottomDesktop)
            } ?: MENU
        }
    }
}

data class SecondScreenDisplay(val id: Int, val label: String)

object SecondScreenDisplays {
    /** A monitor plugged back in gets a new display id, so the one the game was on is recognised by its label. */
    fun replugged(selected: Int, label: String?, available: List<SecondScreenDisplay>, gameRequested: Boolean): Int =
        if (!gameRequested || label == null || available.any { it.id == selected }) selected
        else available.firstOrNull { it.label == label }?.id ?: selected

    fun selection(selected: Int, available: List<Int>, gameRequested: Boolean): Int =
        if (selected in available || gameRequested && selected >= 0) selected else available.firstOrNull() ?: -1

    fun selection(selected: Int, available: List<Int>, gameRequested: Boolean, save: (Int) -> Unit): Int =
        selection(selected, available, gameRequested).also { if (it != selected) save(it) }

    fun keyboardOnPrimary(gameRequested: Boolean, selected: Int, available: List<Int>, visible: Boolean = true,
        externalSelected: Boolean = false, taken: (Int) -> Boolean): Boolean =
        visible && selected >= 0 && (externalSelected || gameRequested && (selected !in available || taken(selected)))

    fun routeKeyboard(steam: Boolean, enabled: Boolean, panel: Boolean, dock: Boolean, primaryFallback: Boolean): Boolean =
        steam && enabled && (panel || dock || primaryFallback)

    fun available(displayManager: DisplayManager, primaryDisplayId: Int = Display.DEFAULT_DISPLAY): List<SecondScreenDisplay> =
        displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .asSequence()
            .filter { it.isValid && it.displayId != primaryDisplayId && (it.flags and Display.FLAG_PRESENTATION) != 0 }
            .map { target ->
                val mode = target.mode
                SecondScreenDisplay(
                    target.displayId,
                    "${target.name} · ${mode.physicalWidth}×${mode.physicalHeight}",
                )
            }
            .toList()

    fun editorCandidates(selected: Int, available: List<Int>, taken: (Int) -> Boolean): List<Int> =
        (listOf(selected) + available).distinct().filterNot(taken)
}
