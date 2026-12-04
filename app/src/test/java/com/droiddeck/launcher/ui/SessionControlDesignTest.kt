package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-port", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionControlDesignTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private val engineAnchor get() = compose.onNodeWithTag("setting-frame-generation-engine")
    private fun engine(name: String) = compose.onNodeWithTag("framegen-engine:$name")
    private fun zoom(name: String) = compose.onNodeWithTag("game-zoom-$name")
    private fun zoomValue(value: Int) = zoom("value").assertTextEquals("$value%")

    @Test
    fun enginePickerStartsOnSelectionSkipsUnavailableEngineAndRestoresFocus() {
        val mode = mutableStateOf(FrameGen.Mode(FrameGen.ENGINE_DDFG, 3))
        lateinit var input: InputModeManager
        compose.setContent {
            DroidDeckTheme {
                input = LocalInputModeManager.current
                Box(Modifier.width(300.dp)) {
                    FrameGenMenu(mode.value, Lossless.State.NONE, { mode.value = it }, sessionHost = rememberMenuHost())
                }
            }
        }

        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        engineAnchor.performSemanticsAction(SemanticsActions.RequestFocus)
        engineAnchor.assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        engine(FrameGen.ENGINE_LSFG).assertIsNotEnabled()
        engine(FrameGen.ENGINE_DDFG).assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        engine(FrameGen.ENGINE_OFF).assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        engine(FrameGen.ENGINE_DDFG).assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        engine(FrameGen.ENGINE_ZEROFG).assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        engine(FrameGen.ENGINE_ZEROFG).assertDoesNotExist()
        assertEquals(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 3), mode.value)
        engineAnchor.assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        engine(FrameGen.ENGINE_ZEROFG).assertIsFocused().performKeyInput { pressKey(Key.ButtonB) }
        engine(FrameGen.ENGINE_ZEROFG).assertDoesNotExist()
        assertEquals(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 3), mode.value)
        engineAnchor.assertIsFocused()
    }

    @Test
    fun legacyFrameGenerationStillUsesTheFlatOptions() {
        compose.setContent {
            DroidDeckTheme {
                FrameGenMenu(FrameGen.Mode.OFF, Lossless.State.NONE, {}, legacyButtons = true)
            }
        }
        engineAnchor.assertDoesNotExist()
        compose.onNodeWithText("ZeroFG 2×").assertExists()
    }

    @Test
    fun zoomHasReadableValueAndDoesNotStrandFocusAtEitherLimit() {
        val value = mutableStateOf(1f)
        lateinit var input: InputModeManager
        compose.setContent {
            DroidDeckTheme {
                input = LocalInputModeManager.current
                Box(Modifier.width(300.dp)) { GameZoomRow(value.value, { Modifier }) { value.value = it } }
            }
        }

        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        zoomValue(100)
        zoom("out").assertIsDisplayed().assertIsNotEnabled()
        zoom("reset").assertIsDisplayed().assertIsNotEnabled()
        zoom("in").performSemanticsAction(SemanticsActions.RequestFocus)
        zoom("in").assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        zoomValue(125)
        zoom("in").assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
        zoom("out").assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        zoomValue(100)
        zoom("in").assertIsFocused()

        compose.runOnIdle { value.value = 2.75f }
        zoom("in").assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        zoomValue(300)
        zoom("in").assertIsNotEnabled()
        zoom("out").assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        zoom("reset").assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        zoomValue(100)
        zoom("in").assertIsFocused()
        zoom("in").performClick()
        zoomValue(125)
    }
}
