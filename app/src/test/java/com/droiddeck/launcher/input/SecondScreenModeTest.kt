package com.droiddeck.launcher.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondScreenModeTest {
    @Test fun dashboardModesOpenIndependentlyAndRespectAvailability() {
        val modes = listOf(SecondScreenMode.IN_GAME_STATS, SecondScreenMode.DOWNLOADS,
            SecondScreenMode.SCREENSHOTS, SecondScreenMode.CHAT_VOICE)
        assertEquals(modes, SecondScreenMode.dashboardPanels)
        for (mode in modes) {
            assertTrue(mode.sessionPanel)
            assertEquals(mode, SecondScreenMode.opening(mode.id, deckPad = false, sessionPanels = true))
            assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening(mode.id, deckPad = false))
        }
    }

    @Test fun savedDashboardTabsBecomeStandaloneModesWithoutOverridingExplicitChoices() {
        assertEquals("downloads", SecondScreenMode.gamePanelId("dashboard", "guides", "downloads"))
        assertEquals("screenshots", SecondScreenMode.gamePanelId(null, "dashboard", "screenshots"))
        assertEquals("chat-voice", SecondScreenMode.gamePanelId("dashboard", null, "chat"))
        assertEquals("in-game-stats", SecondScreenMode.gamePanelId("dashboard", null, null))
        assertEquals("guides", SecondScreenMode.gamePanelId("guides", "dashboard", "downloads"))
        assertEquals(null, SecondScreenMode.gamePanelId(null, "guides", "downloads"))
        assertEquals(null, SecondScreenMode.gamePanelId(null, "dashboard", null))
    }

    @Test fun fallbackSelectionSurvivesRecreationAndRequestedDisplaySurvivesDisconnect() {
        var saved = 2
        SecondScreenDisplays.selection(saved, listOf(3), false) { saved = it }
        assertEquals(3, saved)
        assertEquals(3, SecondScreenDisplays.selection(saved, listOf(3), true))
        SecondScreenDisplays.selection(saved, listOf(2), true) { saved = it }
        assertEquals(3, saved)
    }

    @Test fun aMonitorPluggedBackInUnderANewIdIsSelectedAgain() {
        val tv = "TV 3840x2160"
        val back = listOf(SecondScreenDisplay(3, "Bottom"), SecondScreenDisplay(7, tv))
        assertEquals(7, SecondScreenDisplays.replugged(5, tv, back, true))
        assertEquals(5, SecondScreenDisplays.replugged(5, tv, back, false))
        assertEquals(5, SecondScreenDisplays.replugged(5, tv, back.take(1), true))
        assertEquals(5, SecondScreenDisplays.replugged(5, null, back, true))
        assertEquals(3, SecondScreenDisplays.replugged(3, tv, back, true))
    }

    @Test fun keyboardFallsBackOnlyForADisconnectedRequestedDisplay() {
        val taken: (Int) -> Boolean = { it == 2 }
        val free: (Int) -> Boolean = { false }
        assertTrue(SecondScreenDisplays.keyboardOnPrimary(true, 2, listOf(3), taken = free))
        assertTrue(SecondScreenDisplays.keyboardOnPrimary(true, 2, listOf(2, 3), taken = taken))
        assertFalse(SecondScreenDisplays.keyboardOnPrimary(true, 2, listOf(2, 3), taken = free))
        assertFalse(SecondScreenDisplays.keyboardOnPrimary(false, 2, listOf(3), taken = taken))
        assertFalse(SecondScreenDisplays.keyboardOnPrimary(true, -1, listOf(3), taken = taken))
    }

    @Test fun primaryFallbackRequiresVisibleActivity() {
        for (available in listOf(emptyList(), listOf(2))) {
            assertTrue(SecondScreenDisplays.keyboardOnPrimary(true, 2, available, true) { true })
            assertFalse(SecondScreenDisplays.keyboardOnPrimary(true, 2, available, false) { true })
        }
    }

    @Test fun externalMonitorKeepsFieldKeyboardOnPrimaryWhenGameIsOnPhone() {
        val fallback = SecondScreenDisplays.keyboardOnPrimary(false, 2, listOf(2), externalSelected = true) { false }
        assertTrue(fallback)
        assertTrue(SecondScreenDisplays.routeKeyboard(true, true, false, false, fallback))
        assertFalse(SecondScreenDisplays.keyboardOnPrimary(false, 2, listOf(2), externalSelected = false) { false })
        assertFalse(SecondScreenDisplays.keyboardOnPrimary(false, 2, listOf(2), visible = false, externalSelected = true) { false })
    }

    @Test fun keyboardRouteIncludesOccupiedDisplayFallbackOnlyWhenEnabled() {
        val fallback = SecondScreenDisplays.keyboardOnPrimary(true, 2, listOf(2)) { it == 2 }
        assertTrue(fallback)
        assertTrue(SecondScreenDisplays.routeKeyboard(true, true, false, false, fallback))
        assertFalse(SecondScreenDisplays.routeKeyboard(true, false, false, false, fallback))
        assertFalse(SecondScreenDisplays.routeKeyboard(false, true, false, false, fallback))
        assertFalse(SecondScreenDisplays.routeKeyboard(true, true, false, false, false))
        assertTrue(SecondScreenDisplays.routeKeyboard(true, true, true, false, false))
        assertTrue(SecondScreenDisplays.routeKeyboard(true, true, false, true, false))
    }

    @Test fun selectedGameDisplayIsNotReplacedWhenItDisconnects() {
        assertEquals(2, SecondScreenDisplays.selection(2, listOf(3), true))
        assertEquals(2, SecondScreenDisplays.selection(2, emptyList(), true))
        assertEquals(2, SecondScreenDisplays.selection(2, listOf(3, 2), true))
        assertEquals(3, SecondScreenDisplays.selection(3, listOf(3), true))
        assertEquals(3, SecondScreenDisplays.selection(2, listOf(3), false))
        assertEquals(3, SecondScreenDisplays.selection(-1, listOf(3), true))
        assertEquals(-1, SecondScreenDisplays.selection(-1, emptyList(), false))
    }

    @Test fun withNothingRememberedTheDroidDeckMenuOpens() {
        for (deckPad in listOf(false, true)) for (sessionPanels in listOf(false, true)) for (desktop in listOf(false, true)) {
            assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening(null, deckPad, sessionPanels, desktop))
        }
    }

    @Test fun thePanelTheUserPickedLastOpensAgain() {
        assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, SecondScreenMode.opening("keyboard-trackpad", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.DECK_CONTROLS, SecondScreenMode.opening("deck-controls", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.TERMINAL, SecondScreenMode.opening("terminal", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, SecondScreenMode.opening("keyboard-trackpad", deckPad = true))
    }

    @Test fun theMenuIsAModeAndOpensAgainWhenItWasPickedLast() {
        for (deckPad in listOf(false, true)) {
            assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("menu", deckPad, sessionPanels = true, bottomDesktop = true))
        }
        assertEquals("menu", SecondScreenMode.MENU.id)
        assertEquals(false, SecondScreenMode.MENU.controls)
        assertEquals(null, SecondScreenMode.MENU.bindings)
    }

    @Test fun deckControlsNeedTheDeckPad() {
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("deck-controls", deckPad = false))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("deck-controls", deckPad = false, sessionPanels = true))
    }

    @Test fun customControlsReopenWithEitherControllerType() {
        for (deckPad in listOf(false, true)) {
            assertEquals(SecondScreenMode.CUSTOM_CONTROLS, SecondScreenMode.opening("custom-controls", deckPad))
        }
    }

    @Test fun anUnknownOrClosedChoiceFallsBackToTheMenu() {
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("none", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("gone", deckPad = false, sessionPanels = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("none", deckPad = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("gone", deckPad = false))
    }

    @Test fun aSavedDashboardDefaultsToStatsWhenAvailable() {
        assertEquals(SecondScreenMode.IN_GAME_STATS, SecondScreenMode.opening("dashboard", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("dashboard", deckPad = true, sessionPanels = false))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("dashboard", deckPad = false))
    }

    @Test fun steamQuickAccessOpensAgainOnlyInASteamSession() {
        assertEquals(SecondScreenMode.STEAM_QAM, SecondScreenMode.opening("steam-qam", deckPad = true, sessionPanels = true, steam = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("steam-qam", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("steam-qam", deckPad = true, steam = true))
    }

    @Test fun gameArtOpensAgainOnlyInASteamSession() {
        assertEquals(SecondScreenMode.ART, SecondScreenMode.opening("art", deckPad = true, sessionPanels = true, steam = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("art", deckPad = true, sessionPanels = true))
        assertTrue(SecondScreenMode.ART.sessionPanel)
    }

    @Test fun theDesktopOpensAgainOnlyWhileItCanRun() {
        assertEquals(SecondScreenMode.DESKTOP, SecondScreenMode.opening("desktop", deckPad = true, sessionPanels = true, bottomDesktop = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("desktop", deckPad = true, sessionPanels = true))
        assertEquals(SecondScreenMode.MENU, SecondScreenMode.opening("desktop", deckPad = false))
    }

    @Test fun theEditorOpensOnTheChosenBottomScreenUnlessAnotherAppHoldsIt() {
        val free = { _: Int -> false }
        assertEquals(listOf(2, 3), SecondScreenDisplays.editorCandidates(2, listOf(2, 3), free))
        assertEquals(listOf(3, 2), SecondScreenDisplays.editorCandidates(3, listOf(2, 3), free))
        assertEquals(listOf(-1, 2), SecondScreenDisplays.editorCandidates(-1, listOf(2), free))
        assertEquals(listOf(3), SecondScreenDisplays.editorCandidates(2, listOf(2, 3)) { it == 2 })
        assertEquals(emptyList<Int>(), SecondScreenDisplays.editorCandidates(2, listOf(2)) { it == 2 })
    }
}
