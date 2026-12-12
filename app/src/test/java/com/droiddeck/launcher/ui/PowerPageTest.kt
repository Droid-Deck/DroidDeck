package com.droiddeck.launcher.ui

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.power.Cluster
import com.droiddeck.launcher.power.ForeignChoice
import com.droiddeck.launcher.power.ForeignLimit
import com.droiddeck.launcher.power.Gpu
import com.droiddeck.launcher.power.Hardware
import com.droiddeck.launcher.power.PowerAccess
import com.droiddeck.launcher.power.PowerConfig
import com.droiddeck.launcher.power.PowerManager
import com.droiddeck.launcher.power.PowerMode
import com.droiddeck.launcher.power.PowerPause
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PowerPageTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private val ui = PowerManager.ui
    private var previousMode = ""

    @Before fun setUp() {
        previousMode = SessionState.mode
        SessionState.mode = SessionService.MODE_STEAM
        PowerManager.previewing = true
        ui.hardware = Hardware(
            listOf(Cluster(0, "0-5", listOf(1_152_000, 2_745_600, 3_072_000, 3_532_800))),
            Gpu(listOf(160_000_000L, 660_000_000L, 1_100_000_000L)),
        )
        ui.access = PowerAccess.SERVICE
        ui.config = PowerConfig(enabled = true, mode = PowerMode.CUSTOM)
        ui.foreign = listOf(ForeignLimit(ForeignLimit.Kind.CPU_MAX, 0, 3532, 3072))
        ui.ceilings = emptyList()
    }

    @After fun tearDown() {
        SessionState.mode = previousMode
        PowerManager.previewing = false
        ui.hardware = null
        ui.access = PowerAccess.NONE
        ui.config = PowerConfig()
        ui.foreign = emptyList()
        ui.foreignPending = false
        ui.foreignChoice = null
        ui.paused = null
        ui.ceilings = emptyList()
        ui.active = false
    }

    @Test fun anUnansweredForeignChoiceIsShownOpenAndHoldsTheClockSliders() {
        ui.foreignPending = true
        show()
        compose.onNodeWithText(context.getString(R.string.power_foreign_intro)).performScrollTo().assertIsDisplayed()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().assertIsNotEnabled()
        gpuSlider().assertIsNotEnabled()
    }

    @Test fun theForeignChoiceStaysOpenWhileUnansweredEvenAfterAFold() {
        ui.foreignPending = true
        show()
        compose.onNodeWithTag("drawer-section-power-foreign").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.power_foreign_intro)).performScrollTo().assertIsDisplayed()
    }

    @Test fun onceTheChoiceIsMadeTheClockSlidersMove() {
        ui.foreignChoice = ForeignChoice.WORK_WITHIN
        ui.ceilings = listOf(2, 2)
        show()
        compose.onNodeWithText(context.getString(R.string.power_foreign_intro)).assertDoesNotExist()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().assertIsEnabled()
        gpuSlider().assertIsEnabled()
    }

    @Test fun leavingPowerAloneHoldsTheClockSliders() {
        ui.foreignChoice = ForeignChoice.READ_ONLY
        show()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().assertIsNotEnabled()
    }

    @Test fun pausedPowerHoldsTheClockSliders() {
        ui.foreign = emptyList()
        ui.paused = PowerPause.REFUSED
        show()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().assertIsNotEnabled()
    }

    @Test fun withNoGameManagedTheClockSlidersShowTheSavedLimits() {
        ui.foreign = emptyList()
        ui.ceilings = listOf(3, 2)
        ui.config = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, clusterMax = listOf(1), gpuMax = 1)
        show()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().assert(at(1, 3))
        gpuSlider().assert(at(1, 2))
    }

    @Test fun withNoGameManagedADragOnAClockSliderStays() {
        ui.foreign = emptyList()
        show()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(1f) }
        compose.waitForIdle()
        clusterSlider().assert(at(1, 3))
    }

    @Test fun whileAGameIsManagedTheClockSlidersShowTheAppliedCeilings() {
        ui.foreign = emptyList()
        ui.active = true
        ui.ceilings = listOf(2, 1)
        ui.config = PowerConfig(enabled = true, mode = PowerMode.CUSTOM, clusterMax = listOf(1))
        show()
        compose.openSection("power-custom")
        clusterSlider().performScrollTo().assert(at(2, 3))
        gpuSlider().assert(at(1, 2))
    }

    private fun at(value: Int, top: Int) = SemanticsMatcher.expectValue(
        SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(value.toFloat(), 0f..top.toFloat()),
    )

    private fun clusterSlider() = compose.onNodeWithContentDescription(context.getString(R.string.power_cluster_max, 1))

    private fun gpuSlider() = compose.onNodeWithContentDescription(context.getString(R.string.power_gpu_max))

    private fun show() {
        compose.setContent {
            DroidDeckTheme { SessionDrawer(true, SessionDrawerPage.POWER, false, {}, actions()) }
        }
    }

    private fun actions() =
        DrawerActions(steam = true, desktop = false, isHomeApp = false, androidApps = emptyList(), hudOn = false,
            frameGen = FrameGen.Mode.OFF, lossless = Lossless.State.NONE, oscMode = "never",
            suspendPolicy = "auto", backActionsInverted = false,
            touchMode = "auto", touchAuto = "trackpad", fexPreset = "default",
            secondScreenMode = SecondScreenMode.NONE, secondScreenDisplays = emptyList(), selectedSecondScreenDisplay = 1,
            onHud = {}, onFrameGenPick = {}, onKeyboard = {}, onHardwareKeyboard = {},
            onSteamMenu = null, onQam = null, onOsc = {}, onSuspendPolicy = {}, onBackActionsInverted = {},
            onTouch = {}, onFexPreset = {}, onSecondScreenMode = {}, onSecondScreenDisplay = {},
            onLaunchAndroidApp = { _, _ -> }, onBackground = {}, onShareLogs = {}, onStop = {}, onClose = {})
}
