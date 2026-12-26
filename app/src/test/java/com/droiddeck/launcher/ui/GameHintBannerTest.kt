package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.frontend.SteamAppInfo
import com.droiddeck.launcher.session.SessionHealthRecorder
import com.droiddeck.launcher.session.SessionHealthRecorder.Outcome
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-port", application = android.app.Application::class)
class GameHintBannerTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun narrowStatusChipsWrapWithoutHorizontalScrolling() {
        val app = RuntimeEnvironment.getApplication()
        compose.setContent { DroidDeckTheme {
            Box(Modifier.width(272.dp)) {
                GameStatusChips("steam", "Internal storage", 31L shl 30, SteamAppInfo.ControllerSupport.NONE)
            }
        } }
        val chip = compose.onNodeWithText(app.getString(R.string.game_hint_trackpad)).assertIsDisplayed()
        val first = compose.onNodeWithText("Internal storage").assertIsDisplayed()
        val hint = chip.fetchSemanticsNode().boundsInRoot
        val location = first.fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("Hint $hint should wrap below $location", hint.top >= location.bottom)
    }

    @Test fun gameDetailOpensLaunchThenDismissesAndRestoresPlayFocus() {
        val app = RuntimeEnvironment.getApplication()
        val game = Library.SteamGame(42, "Game", null, Library.ADDED, source = Library.ADDED)
        SessionHealthRecorder.finish(app, SessionHealthRecorder.start(app, game.hintKey, 0), 137, false, 5_000)
        val state = FrontEndState(
            installed = null, ready = false, available = null, busy = false, stage = "", percent = -1,
            desktopInstalled = false, offlineAccount = null, frameGenLabel = "",
            romsDir = null, logsEnabled = false, steamGames = listOf(game),
            emulators = emptyList(), running = null,
        )
        val actions = FrontEndActions(
            onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {},
            onRom = {}, onResume = {}, onSteamSettings = {}, onDesktopSettings = {},
            onInstallPackage = {}, onRemovePackage = {}, onRuntime = {}, onFrameGenPick = {},
            onProtons = {}, onComponents = {}, onPerformance = {}, onRoms = {}, onFiles = {}, onLogs = {},
            onSetPhantomProcessLimit = { _, _ -> },
        )
        lateinit var input: InputModeManager
        compose.setContent { DroidDeckTheme {
            input = LocalInputModeManager.current
            Column(Modifier.verticalScroll(rememberScrollState())) {
                GameDetail(GameRef.key(game), state, actions, remember { FocusRequester() }, "Back", null, {})
            }
        } }
        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        compose.onNodeWithTag("game-tab-about").assertExists()
        val settings = compose.onNodeWithTag("game-hint-settings")
        settings.assertIsDisplayed().requestFocus().performKeyInput { pressKey(Key.ButtonA) }
        compose.onNodeWithTag("game-tab-launch").assertExists()
        compose.onNodeWithTag("tab-1").assertIsFocused()
        settings.requestFocus().performKeyInput { pressKey(Key.DirectionRight) }
        val dismiss = compose.onNodeWithContentDescription(app.getString(R.string.game_hint_dismiss))
        dismiss.assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        dismiss.assertDoesNotExist()
        settings.assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.stores_play)).assertIsFocused()
        org.junit.Assert.assertNull(SessionHealthRecorder.last(app, game.hintKey))
    }

    @Test fun gamepadAndTouchCanReachSettingsAndDismissIndependently() {
        lateinit var inputMode: InputModeManager
        var opened = 0
        var dismissed = 0
        compose.setContent { DroidDeckTheme {
            inputMode = LocalInputModeManager.current
            GameHintBanner(Outcome.KILLED, { opened++ }, { dismissed++ })
        } }
        compose.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
        val settings = compose.onNodeWithTag("game-hint-settings")
        val dismiss = compose.onNodeWithContentDescription(RuntimeEnvironment.getApplication().getString(R.string.game_hint_dismiss))
        settings.assertIsDisplayed().requestFocus().assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        settings.performKeyInput { pressKey(Key.DirectionRight) }
        dismiss.assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        assertEquals(1, opened)
        assertEquals(1, dismissed)
        settings.performClick()
        dismiss.performClick()
        assertEquals(2, opened)
        assertEquals(2, dismissed)
    }
}
