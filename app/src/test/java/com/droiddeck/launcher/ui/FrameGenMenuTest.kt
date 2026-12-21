package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FrameGenMenuTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        context.getSharedPreferences("frame_gen", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun inlineMenuShowsFlowScaleOnlyForLsfgAndAppliesSelection() {
        val mode = mutableStateOf(FrameGen.Mode(FrameGen.ENGINE_DDFG, 2))
        var applied = 0
        compose.setContent {
            DroidDeckTheme {
                FrameGenMenu(
                    mode = mode.value,
                    lossless = Lossless.State(owned = true, ready = true),
                    onPick = { mode.value = it },
                    onLsfgFlowScale = { applied++ },
                )
            }
        }

        val scale60 = context.getString(R.string.lsfg_flow_scale, 60)
        val hint = context.getString(R.string.lsfg_flow_scale_hint)
        compose.onNodeWithText(scale60).assertDoesNotExist()
        compose.onNodeWithText(hint).assertDoesNotExist()

        compose.runOnIdle { mode.value = FrameGen.Mode(FrameGen.ENGINE_LSFG, 2) }

        FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
            compose.onNodeWithText(context.getString(R.string.lsfg_flow_scale, percent)).assertIsEnabled()
        }
        compose.onNodeWithText(hint).assertExists()

        compose.onNodeWithText(scale60).performClick()
        compose.runOnIdle {
            assertEquals(60, FrameGen.lsfgFlowPercent(context))
            assertEquals(1, applied)
        }
    }

    @Test fun legacyButtonsSaveFlowScaleAndNotifyCallback() {
        var applied = 0
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FrameGenMenu(
                        mode = FrameGen.Mode.OFF,
                        lossless = Lossless.State(owned = true, ready = true),
                        onPick = {},
                        onLsfgFlowScale = { applied++ },
                        legacyButtons = true,
                    )
                }
            }
        }

        val scale100 = context.getString(R.string.lsfg_flow_scale, 100)
        val hint = context.getString(R.string.lsfg_flow_scale_hint)
        compose.onNodeWithText(hint).assertExists()
        compose.onNodeWithText(scale100).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(100, FrameGen.lsfgFlowPercent(context))
            assertEquals(1, applied)
        }
    }

    @Test fun lsfg4HidesFlowScaleInBothLayouts() {
        FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_4)
        val legacy = mutableStateOf(false)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FrameGenMenu(
                        mode = FrameGen.Mode(FrameGen.ENGINE_LSFG, 2),
                        lossless = Lossless.State(owned = true, ready = true),
                        onPick = {},
                        legacyButtons = legacy.value,
                    )
                }
            }
        }

        val hint = context.getString(R.string.lsfg_flow_scale_hint)
        listOf(false, true).forEach { legacyButtons ->
            compose.runOnIdle { legacy.value = legacyButtons }
            FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
                compose.onNodeWithText(context.getString(R.string.lsfg_flow_scale, percent)).assertDoesNotExist()
            }
            compose.onNodeWithText(hint).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.lsfg_model_title)).assertExists()
        }
    }

    @Test fun flowScaleButtonsAreDisabledWhenLosslessIsNotReady() {
        compose.setContent {
            DroidDeckTheme {
                FrameGenMenu(
                    mode = FrameGen.Mode(FrameGen.ENGINE_LSFG, 2),
                    lossless = Lossless.State.NONE,
                    onPick = {},
                )
            }
        }

        FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
            compose.onNodeWithText(context.getString(R.string.lsfg_flow_scale, percent)).assertIsNotEnabled()
        }
    }

    @Test fun sessionMenuShowsFlowScaleOnlyForLsfgAndWorksInAdaptiveMode() {
        val mode = mutableStateOf(FrameGen.Mode(FrameGen.ENGINE_ZEROFG, 2))
        var applied = 0
        compose.setContent {
            DroidDeckTheme {
                FrameGenMenu(
                    mode = mode.value,
                    lossless = Lossless.State(owned = true, ready = true),
                    onPick = { mode.value = it },
                    onLsfgFlowScale = { applied++ },
                    sessionHost = rememberMenuHost(),
                )
            }
        }

        val scale100 = context.getString(R.string.lsfg_flow_scale, 100)
        val hint = context.getString(R.string.lsfg_flow_scale_hint)
        compose.onNodeWithText(scale100).assertDoesNotExist()
        compose.onNodeWithText(hint).assertDoesNotExist()

        compose.runOnIdle { mode.value = FrameGen.Mode(FrameGen.ENGINE_LSFG, target = 90) }

        FrameGen.LSFG_FLOW_PERCENTS.forEach { percent ->
            compose.onNodeWithText(context.getString(R.string.lsfg_flow_scale, percent)).assertIsEnabled()
        }
        compose.onNodeWithText(hint).assertExists()

        compose.onNodeWithText(scale100).performClick()
        compose.runOnIdle {
            assertEquals(100, FrameGen.lsfgFlowPercent(context))
            assertEquals(1, applied)
        }
    }
}
