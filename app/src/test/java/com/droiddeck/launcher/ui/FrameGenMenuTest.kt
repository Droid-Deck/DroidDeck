package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.gpu.LsfgNpu
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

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

    @Config(qualifiers = "en-rUS-w800dp-h600dp")
    @Test fun flowFailureWaitsForThePlayerAndForANewAnswer() {
        val mode = mutableStateOf(FrameGen.Mode(FrameGen.ENGINE_LSFG, 2, npu = true))
        val flow = mutableStateOf(80)
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
        val answer = mutableStateOf(failure)
        compose.setContent {
            DroidDeckTheme {
                Column {
                    LsfgSettings(mode.value, { mode.value = it }, flow.value, {
                        flow.value = it
                        answer.value = LsfgNpu.State.NONE
                    }, true, answer.value, FrameGen.LSFG_MODEL_31, {})
                }
            }
        }
        val lower = context.getString(R.string.lsfg_npu_lower_flow, 60)
        val resolution = context.getString(R.string.lsfg_npu_lower_resolution)
        compose.onNodeWithText(lower).assertIsDisplayed()
        compose.onNodeWithText("60%. This may not reduce memory requirements.", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("setting-lsfg-npu").assertIsEnabled()
        compose.runOnIdle { assertEquals(80, flow.value) }
        compose.onNodeWithText(context.getString(R.string.lsfg_flow_scale, 60)).performClick()
        compose.onNodeWithText(lower).assertDoesNotExist()
        compose.onNodeWithText(resolution).assertDoesNotExist()
        compose.runOnIdle { answer.value = failure }
        compose.onNodeWithText(resolution).assertExists()
        compose.runOnIdle { answer.value = LsfgNpu.State(LsfgNpu.OK) }
        compose.onNodeWithText(resolution).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.lsfg_npu_hint)).assertExists()
        compose.runOnIdle {
            answer.value = failure
            mode.value = mode.value.copy(npu = false)
        }
        compose.onNodeWithText(resolution).assertDoesNotExist()
        compose.onNodeWithTag("setting-lsfg-npu").assertIsEnabled()
    }

    @Config(qualifiers = "zh-rCN-w411dp-h960dp")
    @Test fun lowerFlowAdviceExplainsThatMemoryNeedsMayStayTheSameInChinese() {
        compose.setContent {
            DroidDeckTheme {
                Column {
                    LsfgSettings(
                        FrameGen.Mode(FrameGen.ENGINE_LSFG, npu = true), {}, 100, {}, true,
                        LsfgNpu.State(LsfgNpu.FLOW_MEMORY), FrameGen.LSFG_MODEL_31, {},
                    )
                }
            }
        }
        compose.onNodeWithText("80%，但所需内存可能不会减少", substring = true).assertIsDisplayed()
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

    @Test fun lsfg4ShowsFlowOnlyOnTheNpuAndNeverTheHudHoldInBothLayouts() {
        FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_4)
        val legacy = mutableStateOf(false)
        val onNpu = mutableStateOf(false)
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FrameGenMenu(
                        mode = FrameGen.Mode(FrameGen.ENGINE_LSFG, 2, npu = onNpu.value, npuHudHold = true),
                        lossless = Lossless.State(owned = true, ready = true),
                        onPick = {},
                        legacyButtons = legacy.value,
                    )
                }
            }
        }

        val hint = context.getString(R.string.lsfg_flow_scale_hint)
        for (legacyButtons in listOf(false, true)) for (npu in listOf(false, true)) {
            compose.runOnIdle {
                legacy.value = legacyButtons
                onNpu.value = npu
            }
            val flow = FrameGen.LSFG_FLOW_PERCENTS.map { context.getString(R.string.lsfg_flow_scale, it) } + hint
            flow.forEach { compose.onNodeWithText(it).run { if (npu) assertExists() else assertDoesNotExist() } }
            compose.onNodeWithTag("setting-lsfg-npu").assertExists()
            compose.onNodeWithTag("setting-lsfg-npu-hud-hold").assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.lsfg_model_title)).assertExists()
        }
    }

    @Test fun switchingModelsInAnOpenMenuKeepsThePlayersNpuAndFlowChoices() {
        val mode = FrameGen.Mode(FrameGen.ENGINE_LSFG, npu = true, npuHudHold = true)
        FrameGen.setLsfgFlowPercent(context, 60)
        var applied = 0
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FrameGenMenu(
                        mode = mode, lossless = Lossless.State(owned = true, ready = true),
                        onPick = { error("Changing the model must not change the mode") },
                        onLsfgFlowScale = { applied++ },
                    )
                }
            }
        }
        val npu = compose.onNodeWithTag("setting-lsfg-npu")
        val hud = compose.onNodeWithTag("setting-lsfg-npu-hud-hold")
        npu.assertExists()
        hud.assertExists()
        val answered = "status ${LsfgNpu.NO_TRANSPORT}"
        compose.waitUntil(10_000) { LsfgNpu.report(context) == answered }
        compose.runOnIdle { FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_4) }
        npu.assertExists()
        hud.assertDoesNotExist()
        compose.waitUntil(10_000) { LsfgNpu.report(context) == answered }
        compose.onNodeWithTag("setting-lsfg-model").performScrollTo().performClick()
        npu.assertExists()
        hud.assertExists()
        compose.runOnIdle {
            assertEquals(1, applied)
            assertEquals(FrameGen.LSFG_MODEL_31, FrameGen.lsfgModel(context))
            assertEquals(60, FrameGen.lsfgFlowPercent(context))
        }
    }

    @Implements(className = "com.droiddeck.launcher.gpu.LsfgNative", isInAndroidSdk = false)
    class ShadowLsfg {
        companion object {
            @Volatile var status = LsfgNpu.OK
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun nativeNpuStatus(
                dspDir: String, paramsDir: String, detail: Array<String?>, liveFlow: Int, lsfg4: Boolean,
            ) = status
        }
    }

    @Config(shadows = [ShadowLsfg::class])
    @Test fun replacingARefusedDllInAnOpenMenuChecksItAgain() {
        ShadowLsfg.status = LsfgNpu.DLL_REFUSED
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FrameGenMenu(
                        mode = FrameGen.Mode(FrameGen.ENGINE_LSFG),
                        lossless = Lossless.State(owned = true, ready = true), onPick = {},
                    )
                }
            }
        }
        val npu = compose.onNodeWithTag("setting-lsfg-npu")
        val refused = context.getString(R.string.lsfg_npu_dll)
        compose.waitUntil(10_000) { LsfgNpu.report(context) == "status ${LsfgNpu.DLL_REFUSED}" }
        compose.onNodeWithText(refused).assertExists()
        npu.assertIsNotEnabled()

        ShadowLsfg.status = LsfgNpu.OK
        compose.runOnIdle {
            context.getSharedPreferences("lossless", Context.MODE_PRIVATE).edit().putInt("cacheBuilds", 1).commit()
        }
        compose.waitUntil(10_000) { LsfgNpu.report(context) == "status ${LsfgNpu.OK}" }
        compose.onNodeWithText(refused).assertDoesNotExist()
        npu.assertIsEnabled()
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
