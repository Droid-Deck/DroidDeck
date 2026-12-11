package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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
        compose.mainClock.advanceTimeByFrame()
        engine(FrameGen.ENGINE_LSFG).assertIsNotEnabled()
        engine(FrameGen.ENGINE_DDFG).assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        engine(FrameGen.ENGINE_OFF).assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        engine(FrameGen.ENGINE_DDFG).assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        engine(FrameGen.ENGINE_ZEROFG).assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        compose.mainClock.advanceTimeByFrame()
        engine(FrameGen.ENGINE_ZEROFG).assertDoesNotExist()
        assertEquals(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 3), mode.value)
        engineAnchor.assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        compose.mainClock.advanceTimeByFrame()
        engine(FrameGen.ENGINE_ZEROFG).assertIsFocused().performKeyInput { pressKey(Key.ButtonB) }
        compose.mainClock.advanceTimeByFrame()
        engine(FrameGen.ENGINE_ZEROFG).assertDoesNotExist()
        assertEquals(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 3), mode.value)
        engineAnchor.assertIsFocused()
    }

    @Test
    fun gameOverrideCanReturnToGlobalWithoutLosingControllerFocus() {
        val override = mutableStateOf(true)
        lateinit var input: InputModeManager
        compose.setContent {
            DroidDeckTheme {
                input = LocalInputModeManager.current
                FrameGenMenu(
                    mode = if (override.value) FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 2) else FrameGen.Mode.OFF,
                    lossless = Lossless.State.NONE,
                    onPick = {},
                    gameProfileId = "8400",
                    hasGameOverride = override.value,
                    onResetGame = { override.value = false },
                    sessionHost = rememberMenuHost(),
                )
            }
        }
        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        val reset = compose.onNodeWithTag("framegen-use-global")
        reset.assertTextEquals("Use global setting").performSemanticsAction(SemanticsActions.RequestFocus)
        reset.assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        reset.assertDoesNotExist()
        engineAnchor.assertIsFocused()
    }

    @Test
    fun frameGenButtonsMoveTheDrawerFocusRing() {
        lateinit var input: InputModeManager
        lateinit var glide: FocusGlide
        compose.setContent {
            DroidDeckTheme {
                FocusGlideHost {
                    input = LocalInputModeManager.current
                    glide = checkNotNull(LocalFocusGlide.current)
                    FrameGenMenu(
                        mode = FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 2),
                        lossless = Lossless.State.NONE,
                        onPick = {},
                        gameProfileId = "8400",
                        hasGameOverride = true,
                        sessionHost = rememberMenuHost(),
                    )
                }
            }
        }
        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        var previous: GlideSource? = null
        for (label in listOf("2×", "3×", "4×", "ZeroPacer", "Use global setting")) {
            val button = if (label == "ZeroPacer") compose.onNodeWithText(label, substring = true)
                else compose.onNodeWithText(label)
            button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.runOnIdle {
                assertNotNull("Missing focus ring for $label", glide.current)
                assertNotSame("Focus ring did not move to $label", previous, glide.current)
                previous = glide.current
            }
        }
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
    fun npuHudHoldAppearsOnlyWhenLsfgNpuIsOn() {
        val mode = mutableStateOf(FrameGen.Mode(FrameGen.ENGINE_LSFG, 2, npu = false))
        compose.setContent {
            DroidDeckTheme {
                Box(Modifier.width(300.dp)) {
                    FrameGenMenu(
                        mode = mode.value,
                        lossless = Lossless.State(owned = true, ready = true),
                        onPick = { mode.value = it },
                    )
                }
            }
        }
        compose.onNodeWithTag("setting-lsfg-npu").assertExists()
        compose.onNodeWithTag("setting-lsfg-npu-hud-hold").assertDoesNotExist()

        mode.value = mode.value.copy(npu = true, npuHudHold = true)
        compose.onNodeWithTag("setting-lsfg-npu-hud-hold").assertExists()
        compose.onNodeWithText("HUD hold (BacterIA)").assertExists()

        // Picking another multiplier preserves both npu and npuHudHold.
        compose.onNodeWithText("3×").performTouchInput { click() }
        assertEquals(FrameGen.Mode(FrameGen.ENGINE_LSFG, 3, npu = true, npuHudHold = true), mode.value)

        // Turning NPU off hides HUD hold again.
        mode.value = mode.value.copy(npu = false)
        compose.onNodeWithTag("setting-lsfg-npu-hud-hold").assertDoesNotExist()
    }

    @Test
    fun zoomStepsBy25PercentAndDpadCanLeaveIt() {
        val value = mutableStateOf(1f)
        val changes = mutableListOf<Float>()
        lateinit var input: InputModeManager
        compose.setContent {
            DroidDeckTheme {
                input = LocalInputModeManager.current
                Column(Modifier.width(300.dp)) {
                    OutlinedButton(onClick = {}, modifier = Modifier.fillMaxWidth().testTag("above")) { Text("Above") }
                    GameZoomRow(value.value, { Modifier }) { changes += it; value.value = it }
                    OutlinedButton(onClick = {}, modifier = Modifier.fillMaxWidth().testTag("below")) { Text("Below") }
                }
            }
        }

        compose.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        val slider = zoom("slider")
        zoomValue(100)
        zoom("reset").assertDoesNotExist()
        slider.performSemanticsAction(SemanticsActions.RequestFocus)
        slider.assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
        zoomValue(100)
        assertEquals(emptyList<Float>(), changes)
        slider.assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithTag("above").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        slider.assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag("below").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        slider.assertIsFocused()

        for (percent in 125..300 step 25) {
            slider.performKeyInput { pressKey(Key.DirectionRight) }
            zoomValue(percent)
            slider.assertIsFocused()
        }
        slider.performKeyInput { pressKey(Key.DirectionRight) }
        zoomValue(300)
        assertEquals((125..300 step 25).map { it / 100f }, changes)
        slider.performKeyInput { pressKey(Key.DirectionLeft) }
        zoomValue(275)
        zoom("reset").assertDoesNotExist()
        slider.performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag("below").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
        slider.assertIsFocused()
        for (percent in 250 downTo 100 step 25) {
            slider.performKeyInput { pressKey(Key.DirectionLeft) }
            zoomValue(percent)
        }
    }

    @Test
    fun touchTapAndDragSnapToTheNineValues() {
        val value = mutableStateOf(1f)
        val changes = mutableListOf<Float>()
        compose.setContent {
            DroidDeckTheme {
                Box(Modifier.width(300.dp)) {
                    GameZoomRow(value.value, { Modifier }) { changes += it; value.value = it }
                }
            }
        }
        val slider = zoom("slider").assertIsDisplayed()
        slider.performTouchInput { click(center) }
        zoomValue(200)
        slider.performTouchInput { swipe(center, Offset(width - 2f, center.y)) }
        zoomValue(300)
        slider.performTouchInput { click(Offset(2f, center.y)) }
        zoomValue(100)
        val allowed = (100..300 step 25).map { it / 100f }.toSet()
        assertEquals(true, changes.all { it in allowed })
    }
}
