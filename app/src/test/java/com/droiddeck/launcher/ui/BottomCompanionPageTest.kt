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
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish, _ -> publish(true) }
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
        panel.changePackage(oldGame, keepLibraryOpen = true, restartNeeded = true) { publish, _ -> publish(true) }
        assertFalse(panel.view.libraryOpen)

        panel.updateGame(stardew, setOf(stardew, portal))
        assertFalse(panel.isCurrent(oldGame))
    }

    @Test
    fun focusSwitchDoesNotDismissTheRestartNoticeOfAStillOpenGame() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish, _ -> publish(true) }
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
        panel.changePackage(old, keepLibraryOpen = true, restartNeeded = true) { publish, _ -> publish(true) }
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
                panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { _, _ ->
                    error("Missing game files")
                }
            }
            assertTrue(result.isFailure)
        }
        fail()
        assertFalse(panel.view.restartNeeded)
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish, _ -> publish(true) }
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
        panel.changePackage(initiatingGame, keepLibraryOpen = true, restartNeeded = true) { publish, _ -> publish(true); saved = true }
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
        panel.changePackage(initiatingGame, keepLibraryOpen = true, restartNeeded = true) { publish, _ ->
            panel.updateGame(null, emptySet())
            panel.updateGame(stardew, setOf(stardew))
            publish(true)
        }
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)
    }

    @Test
    fun launchPublicationErrorStillShowsRestartIfThePackageChanged() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val result = runCatching {
            panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish, _ ->
                publish(true)
                throw CompanionStore.LaunchPublishException(IllegalStateException("Publish failed"), affectsLaunch = true)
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
            panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { _, _ ->
                throw CompanionStore.LaunchPublishException(IllegalStateException("Cannot prepare launch file"), affectsLaunch = true)
            }
        }
        assertTrue(result.isFailure)
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)
    }

    @Test
    fun filesOnlyPublicationFailureDoesNotWarnAFreshRunUnlessLaunchConfigIsStale() {
        for (affectsLaunch in listOf(false, true)) {
            val panel = CompanionPanelState()
            panel.updateGame(stardew, setOf(stardew))
            val result = runCatching {
                panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { _, filesApplied ->
                    filesApplied()
                    panel.updateGame(null, emptySet())
                    panel.updateGame(stardew, setOf(stardew))
                    throw CompanionStore.LaunchPublishException(IllegalStateException("Publish failed"), affectsLaunch)
                }
            }
            assertTrue(result.isFailure)
            assertEquals(affectsLaunch, panel.view.restartNeeded)
        }
    }

    @Test
    fun failedReplacementStillWarnsWhenRemovingThePreviousLaunchConfig() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val replacementError = IllegalArgumentException("Missing game file")
        val failed = runCatching {
            panel.changePackage(panel.view.game, keepLibraryOpen = false, restartNeeded = false) { publish, _ ->
                publish(true)
                throw CompanionStore.PackageApplyException(replacementError, staleLaunch = false)
            }
        }.exceptionOrNull()
        assertEquals(replacementError, failed?.cause)
        assertTrue(panel.view.restartNeeded)
        assertTrue(panel.view.libraryOpen)
    }

    @Test
    fun failureBeforeAnyChangesDoesNotCreateARestartNotice() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        val failed = runCatching {
            panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { _, _ ->
                error("Companion is not made for this game")
            }
        }
        assertTrue(failed.isFailure)
        assertFalse(panel.view.restartNeeded)
        assertFalse(panel.view.libraryOpen)
    }

    @Test
    fun staleLaunchEntryKeepsPackagesOpenForAPageOnlySelection() {
        for (affectsLaunch in listOf(false, true)) {
            val panel = CompanionPanelState()
            panel.updateGame(stardew, setOf(stardew))
            panel.toggleLibrary()
            panel.changePackage(panel.view.game, keepLibraryOpen = false, restartNeeded = false) { publish, filesApplied ->
                filesApplied()
                publish(affectsLaunch)
            }
            assertEquals(affectsLaunch, panel.view.restartNeeded)
            assertEquals(affectsLaunch, panel.view.libraryOpen)
        }
    }

    @Test
    fun successfulFilesOnlyChangeDoesNotWarnAfterRelaunchBeforePublication() {
        for (affectsLaunch in listOf(false, true)) {
            val panel = CompanionPanelState()
            panel.updateGame(stardew, setOf(stardew))
            panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish, filesApplied ->
                filesApplied()
                panel.updateGame(null, emptySet())
                panel.updateGame(stardew, setOf(stardew))
                publish(affectsLaunch)
            }
            assertEquals(affectsLaunch, panel.view.restartNeeded)
            assertEquals(affectsLaunch, panel.view.libraryOpen)
        }
    }

    @Test
    fun relaunchAfterPublicationDoesNotInheritAnOldRunNotice() {
        val panel = CompanionPanelState()
        panel.updateGame(stardew, setOf(stardew))
        panel.changePackage(panel.view.game, keepLibraryOpen = true, restartNeeded = true) { publish, _ ->
            publish(true)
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
