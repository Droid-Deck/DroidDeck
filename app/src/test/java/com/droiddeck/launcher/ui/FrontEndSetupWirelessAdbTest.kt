package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w1200dp-h752dp-land", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FrontEndSetupWirelessAdbTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test
    fun memoryGroupShowsPairButtonWhenUnpaired() {
        var pairClicks = 0
        show(adbPaired = false) { pairClicks++ }

        openPerformance()
        compose.onNodeWithText(text(R.string.setup_adb_pair)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.setup_adb_pair_button)).performScrollTo().performClick()

        assertEquals(1, pairClicks)
    }

    @Test
    fun memoryGroupShowsPairAgainButtonWhenPaired() {
        var pairClicks = 0
        show(adbPaired = true) { pairClicks++ }

        openPerformance()
        compose.onNodeWithText(text(R.string.setup_adb_pair_paired_hint)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.setup_adb_pair_again_button)).performScrollTo().performClick()

        assertEquals(1, pairClicks)
    }

    private fun openPerformance() {
        compose.onNodeWithText(text(R.string.setup_tab_performance)).performClick()
    }

    private fun show(adbPaired: Boolean, onPair: () -> Unit) {
        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus(), LocalNarrowPane provides false) {
                    FocusGlideHost {
                        SetupPanel(
                            FrontEndState(
                                installed = null, ready = false, available = null, busy = false, stage = "", percent = -1,
                                desktopInstalled = false, offlineAccount = null, frameGenLabel = "",
                                romsDir = null, logsEnabled = false, steamGames = emptyList(), emulators = emptyList(), running = null,
                                adbPaired = adbPaired,
                            ),
                            FrontEndActions(
                                onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
                                onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
                                onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
                                onProtons = {}, onComponents = {}, onPerformance = {},
                                onRoms = {}, onFiles = {}, onLogs = {},
                                performancePanel = { it() },
                                onSetPhantomProcessLimit = { _, _ -> },
                            ),
                            onOpenDeveloperOptions = {},
                            onRequestWirelessAdb = {},
                            onPairWirelessDebugging = onPair,
                        )
                    }
                }
            }
        }
    }

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)
}
