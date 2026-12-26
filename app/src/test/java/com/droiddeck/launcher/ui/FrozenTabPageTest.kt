package com.droiddeck.launcher.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land", application = android.app.Application::class)
class FrozenTabPageTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun automaticSavesHaveADistinctLabelAndRequireDiscardConfirmation() {
        val discarded = mutableListOf<String>()
        val state = FrontEndState(
            installed = "r9", ready = true, available = null, busy = false, stage = "", percent = -1,
            desktopInstalled = true, offlineAccount = null, frameGenLabel = "",
            romsDir = null, logsEnabled = false, steamGames = emptyList(), emulators = emptyList(), running = null,
            frozenSessions = listOf(
                FrozenEntry("auto", "Game", 1L, 100L, null, auto = true),
                FrozenEntry("manual", "Steam", 2L, 200L, null),
            ),
        )
        val actions = FrontEndActions(
            onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
            onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
            onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
            onProtons = {}, onComponents = {}, onPerformance = {},
            onRoms = {}, onFiles = {}, onLogs = {}, onSetPhantomProcessLimit = { _, _ -> },
            onDiscardSlot = { discarded += it },
        )
        compose.setContent { DroidDeckTheme { FrozenTabPage(state, actions, Modifier) } }
        compose.onNodeWithTag("hibernated-auto").assertTextEquals("Auto-suspended")
        compose.onNodeWithTag("hibernated-manual").assertDoesNotExist()
        val discard = compose.onNodeWithTag("discard-auto")
        discard.performClick()
        compose.mainClock.advanceTimeBy(1200)
        compose.runOnIdle { assertTrue(discarded.isEmpty()) }
        discard.performClick()
        compose.mainClock.advanceTimeBy(1200)
        compose.runOnIdle { assertEquals(listOf("auto"), discarded) }
    }
}
