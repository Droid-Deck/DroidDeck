package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomCompanionPageTest {
    private val stardew = 413150L
    private val portal = 620L

    @Test
    fun restartNoticeDoesNotCoverTheCompanionOnRelaunch() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.finishPackageChange(panel.view.game, keepLibraryOpen = true, restartNeeded = true)
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)

        panel.updateGame(null, emptySet())
        panel.updateGame(stardew, setOf(stardew))
        assertFalse(panel.view.restartNeeded)
        assertFalse(panel.view.libraryOpen)
        panel.toggleLibrary()
        assertTrue(panel.view.libraryOpen)
        panel.toggleLibrary()
        assertFalse(panel.view.libraryOpen)
    }

    @Test
    fun gameAndPackageVisibilityChangeTogetherAndStaleActionsAreRejected() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.toggleLibrary()
        val oldGame = panel.view.game

        panel.updateGame(portal, setOf(stardew, portal))
        assertEquals(portal, panel.view.game.appId)
        assertFalse(panel.view.libraryOpen)
        assertFalse(panel.isCurrent(oldGame))
        panel.finishPackageChange(oldGame, keepLibraryOpen = true, restartNeeded = true)
        assertFalse(panel.view.libraryOpen)

        panel.updateGame(stardew, setOf(stardew, portal))
        assertFalse(panel.isCurrent(oldGame))
    }

    @Test
    fun focusSwitchDoesNotDismissTheRestartNoticeOfAStillOpenGame() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.finishPackageChange(panel.view.game, keepLibraryOpen = true, restartNeeded = true)
        panel.updateGame(portal, setOf(stardew, portal))
        assertFalse(panel.view.libraryOpen)
        panel.updateGame(stardew, setOf(stardew, portal))
        assertTrue(panel.view.libraryOpen)
        assertTrue(panel.view.restartNeeded)
    }
}
