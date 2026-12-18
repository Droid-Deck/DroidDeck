package com.droiddeck.launcher.ui

import com.droiddeck.launcher.companion.CompanionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class BottomCompanionPageTest {
    private val stardew = 413150L
    private val portal = 620L

    @Test
    fun restartNoticeDoesNotCoverTheCompanionOnRelaunch() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { it() }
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
        panel.changePackage(oldGame, keepLibraryOpen = true, restartNeeded = true) { it() }
        assertFalse(panel.view.libraryOpen)

        panel.updateGame(stardew, setOf(stardew, portal))
        assertFalse(panel.isCurrent(oldGame))
    }

    @Test
    fun focusSwitchDoesNotDismissTheRestartNoticeOfAStillOpenGame() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { it() }
        panel.updateGame(portal, setOf(stardew, portal))
        assertFalse(panel.view.libraryOpen)
        panel.updateGame(stardew, setOf(stardew, portal))
        assertTrue(panel.view.libraryOpen)
        assertTrue(panel.view.restartNeeded)
    }
    @Test
    fun lateOperationRecordsRestartForItsRunningGameButDoesNotOpenAnotherGamesList() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val old = panel.view.game
        val key = panel.jobKey(old)
        panel.updateGame(portal, setOf(stardew, portal))
        assertFalse(panel.jobKey(panel.view.game) == key)
        panel.changePackage(old, keepLibraryOpen = true, restartNeeded = true) { it() }
        assertFalse(panel.view.libraryOpen)
        assertFalse(panel.view.restartNeeded)
        panel.updateGame(stardew, setOf(stardew, portal))
        assertEquals(key, panel.jobKey(panel.view.game))
        assertTrue(panel.view.libraryOpen)
        assertTrue(panel.view.restartNeeded)
    }

    @Test
    fun failedEnableDoesNotCreateOrClearARealRestartNotice() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        fun fail() {
            val result = runCatching {
                panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) {
                    error("Missing game files")
                }
            }
            assertTrue(result.isFailure)
        }
        fail()
        assertFalse(panel.view.restartNeeded)
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { it() }
        fail()
        assertTrue(panel.view.restartNeeded)
    }

    @Test
    fun exitingBeforeInstallFinishesKeepsThePreferenceWithoutAStaleNotice() {
        val panel = CompanionPanelState()
        panel.updateSession("old", running = true)
        panel.updateGame(stardew, null)
        val initiatingGame = panel.view.game
        panel.updateSession(null, running = false)
        var saved = false
        panel.changePackage(initiatingGame, keepLibraryOpen = true, restartNeeded = true) { publish -> publish(); saved = true }
        panel.updateSession("new", running = true)
        panel.updateGame(stardew, null)
        assertTrue(saved)
        assertFalse(panel.view.restartNeeded)
        assertFalse(panel.view.libraryOpen)
    }

    @Test
    fun relaunchBeforeTheChangeFinishesGetsTheRestartNotice() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val initiatingGame = panel.view.game
        panel.changePackage(initiatingGame, keepLibraryOpen = true, restartNeeded = true) { publish ->
            panel.updateGame(null, emptySet())
            panel.updateGame(stardew, setOf(stardew))
            publish()
        }
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)
    }

    @Test
    fun launchPublicationErrorStillShowsRestartIfThePackageChanged() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val result = runCatching {
            panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish ->
                publish()
                throw CompanionStore.LaunchPublishException(IllegalStateException("Publish failed"))
            }
        }
        assertTrue(result.isFailure)
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)
    }

    @Test
    fun publicationFailureBeforeTheAtomicWriteAlsoKeepsTheRestartNotice() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val result = runCatching {
            panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) {
                throw CompanionStore.LaunchPublishException(IllegalStateException("Cannot prepare launch file"))
            }
        }
        assertTrue(result.isFailure)
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)
    }

    @Test
    fun relaunchAfterPublicationDoesNotInheritAnOldRunNotice() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish ->
            publish()
            panel.updateGame(null, emptySet())
            panel.updateGame(stardew, setOf(stardew))
        }
        assertFalse(panel.view.restartNeeded)
        assertFalse(panel.view.libraryOpen)
    }

    @Test
    fun unrelatedStatusDoesNotHideOrDuplicateRestartNotice() {
        assertEquals("Restart · Imported", companionPackageStatus("Imported", "Restart"))
        assertEquals("Restart", companionPackageStatus("Restart", "Restart"))
        assertEquals("Imported", companionPackageStatus("Imported", null))
        assertNull(companionPackageStatus(null, null))
    }
}
