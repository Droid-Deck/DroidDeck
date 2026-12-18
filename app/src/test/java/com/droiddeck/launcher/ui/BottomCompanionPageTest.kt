package com.droiddeck.launcher.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomCompanionPageTest {
    @Test
    fun restartNoticeDoesNotCoverTheCompanionOnRelaunch() {
        val panel = CompanionPanelState()
        panel.onGameChanged()
        panel.finishPackageChange(panel.gameLaunch, keepLibraryOpen = true)
        assertTrue(panel.libraryOpen)

        panel.onGameChanged() // Game exits.
        panel.onGameChanged() // Same game starts again.
        assertFalse(panel.libraryOpen)

        panel.toggleLibrary()
        assertTrue(panel.libraryOpen)
        panel.toggleLibrary()
        assertFalse(panel.libraryOpen)
    }

    @Test
    fun packageWorkFromAnEarlierLaunchDoesNotReopenTheList() {
        val panel = CompanionPanelState()
        panel.onGameChanged()
        val oldLaunch = panel.gameLaunch

        panel.onGameChanged()
        panel.finishPackageChange(oldLaunch, keepLibraryOpen = true)
        assertFalse(panel.libraryOpen)
    }
}
