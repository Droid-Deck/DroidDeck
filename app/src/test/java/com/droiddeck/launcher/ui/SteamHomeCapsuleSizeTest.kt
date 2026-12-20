package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.frontend.Library
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h752dp-land", application = android.app.Application::class)
class SteamHomeCapsuleSizeTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val games = listOf(
        Library.SteamGame(620, "Portal 2", art = File("portal2.jpg"), library = "steam"),
        Library.SteamGame(413150, "Stardew Valley", art = File("stardew.jpg"), library = "steam"),
    )

    @Test fun aZeroHeightPageDoesNotCrashTheCardFan() {
        show(Modifier.fillMaxWidth().requiredHeight(0.dp))
    }

    @Test fun aZeroSizePageDoesNotCrashTheCardFan() {
        show(Modifier.size(0.dp))
    }

    @Test fun aNormalPageComposesTheCardFan() {
        show(Modifier.fillMaxSize())
    }

    private fun show(modifier: Modifier) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus()) {
                    FocusGlideHost {
                        SteamHome(
                            FrontEndState(
                                installed = "r9", ready = true, available = null, busy = false, stage = "", percent = -1,
                                desktopInstalled = true, offlineAccount = null, frameGenLabel = "",
                                romsDir = null, logsEnabled = false, steamGames = games, emulators = emptyList(), running = null,
                            ),
                            FrontEndActions(
                                onPlay = {}, onPlaySteamVr = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
                                onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
                                onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
                                onProtons = {}, onComponents = {}, onPerformance = {},
                                onRoms = {}, onFiles = {}, onLogs = {},
                                onSetPhantomProcessLimit = { _, _ -> },
                            ),
                            modifier,
                        )
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }
}
