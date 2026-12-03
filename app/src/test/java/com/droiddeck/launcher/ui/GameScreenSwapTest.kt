package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameScreenSwapTest {
    private fun wanted(
        requested: Boolean = true,
        activityStarted: Boolean = true,
        sessionEnded: Boolean = false,
        inPip: Boolean = false,
        glassesOutput: Boolean = false,
        bottomScreenFree: Boolean = true,
        gameOnMonitor: Boolean = false,
    ) = GameScreenSwap.wanted(requested, activityStarted, sessionEnded, inPip, glassesOutput, bottomScreenFree, gameOnMonitor)

    @Test fun thePickedSwapPutsTheGameOnTheBottomScreen() {
        assertTrue(wanted())
    }

    @Test fun withoutAPickTheGameStaysOnTop() {
        assertFalse(wanted(requested = false))
    }

    @Test fun theGameComesBackToTheTopWhenTheSessionIsHiddenOrEnds() {
        assertFalse(wanted(activityStarted = false))
        assertFalse(wanted(sessionEnded = true))
        assertFalse(wanted(inPip = true))
    }

    @Test fun theGameStaysOnAMonitorWhileThePhoneRunsAnotherApp() {
        assertTrue(wanted(activityStarted = false, gameOnMonitor = true))
        assertFalse(wanted(activityStarted = false, gameOnMonitor = true, sessionEnded = true))
        assertFalse(wanted(activityStarted = false, gameOnMonitor = true, bottomScreenFree = false))
    }

    @Test fun glassesAndAHeldBottomScreenWin() {
        assertFalse(wanted(glassesOutput = true))
        assertFalse(wanted(bottomScreenFree = false))
    }

    @Test fun theGameOnAMonitorKeepsTheMouseAndKeyboard() {
        assertFalse(GameScreenSwap.panelOwnsInput(gameOnOtherScreen = true, otherScreenBuiltIn = false))
    }

    @Test fun aDesktopOnThePhoneSharesTheMouseWithTheMonitor() {
        assertTrue(GameScreenSwap.panelOwnsInput(gameOnOtherScreen = true, otherScreenBuiltIn = false, panelIsDesktop = true))
    }

    @Test fun theGameOnABuiltInSecondScreenLeavesInputWithThePanel() {
        assertTrue(GameScreenSwap.panelOwnsInput(gameOnOtherScreen = true, otherScreenBuiltIn = true))
    }

    @Test fun theGameOnItsOwnScreenLeavesNothingToThePanel() {
        assertFalse(GameScreenSwap.panelOwnsInput(gameOnOtherScreen = false, otherScreenBuiltIn = true))
        assertFalse(GameScreenSwap.panelOwnsInput(gameOnOtherScreen = false, otherScreenBuiltIn = false))
    }
}
