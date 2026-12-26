package com.droiddeck.launcher.ui

import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionHealthRecorder.Outcome
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-port", application = android.app.Application::class)
class GameHintBannerTest {
    @get:Rule val compose = createRobolectricComposeRule()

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
