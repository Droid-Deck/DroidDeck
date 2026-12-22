package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.agent.AgentException
import com.droiddeck.launcher.agent.AgentSettings
import com.droiddeck.launcher.agent.AgentUi
import com.droiddeck.launcher.glasses.GlassesState
import com.droiddeck.launcher.glasses.VitureDeviceState
import com.droiddeck.launcher.glasses.VitureSdk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VitureDeviceControlsTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Before fun controlAnimationFrames() {
        compose.mainClock.autoAdvance = false
    }

    @Test fun advancedTabHasADistinctLabelFromExistingDeviceTab() {
        var labels = emptyList<String>()
        compose.setContent {
            labels = glassesTabs(GlassesState(connected = true, controllable = true, viture = VitureDeviceState())).map { it.second }
        }
        compose.renderPendingChanges()
        compose.runOnIdle {
            assertEquals(labels.size, labels.distinct().size)
            assertEquals(true, labels.contains(RuntimeEnvironment.getApplication().getString(R.string.viture_device_tab)))
        }
    }

    @Test fun settingsMenuExcludesForeignOptionsAndWearerApproval() {
        val app = RuntimeEnvironment.getApplication()
        var approved = false
        var picked = false
        compose.setContent {
            val host = rememberMenuHost()
            Column {
                ChoiceChip(host, "test-choice", "Quality", listOf(1 to "First", 2 to "Second"), 1) { picked = it == 2 }
                Column(Modifier.settingOptions(Any())) {
                    MenuItem("Second", false) { error("Other menu") }
                }
                MenuItem("Approve", false, modifier = Modifier.testTag("wearer")) {
                    AgentAccess.requireWearerApproval()
                    approved = true
                }
            }
        }
        compose.renderPendingChanges()
        val anchor = compose.onNodeWithTag("setting-test-choice")
        val owner = checkNotNull(anchor.fetchSemanticsNode().config.getOrNull(SettingMenuAnchor))
        anchor.performClick()
        compose.renderPendingChanges()
        val option = compose.onAllNodesWithText("Second", substring = true).fetchSemanticsNodes()
            .single { AgentSettings.optionFor(it, owner) }
        val approval = compose.onNodeWithTag("wearer").fetchSemanticsNode()
        compose.runOnIdle {
            assertFalse(AgentSettings.optionFor(approval, owner))
            val denied = runCatching { AgentUi.click(app, approval) }.exceptionOrNull()
            assertEquals("PROTECTED_CONTROL", (denied as AgentException).code)
            assertFalse(approved)
            AgentUi.click(app, option)
            assertEquals(true, picked)
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("wearer").performClick()
        assertEquals(true, approved)
    }

    @Test fun wearReadingsStayVisibleLocallyAndOutOfAgentQueries() {
        val app = RuntimeEnvironment.getApplication()
        val worn = mutableStateOf(true)
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                VitureDeviceControls(rememberMenuHost(), GlassesState(connected = true, controllable = true,
                    viture = VitureDeviceState(worn = worn.value, dutyCycle = 50)))
            }
        }
        for (value in listOf(true, false)) {
            compose.runOnIdle { worn.value = value }
            compose.renderPendingChanges()
            val label = app.getString(if (value) R.string.viture_worn else R.string.viture_removed)
            compose.onNodeWithText(label, useUnmergedTree = true).assertExists()
            val root = compose.onRoot().fetchSemanticsNode()
            compose.runOnIdle {
                val visible = mutableListOf<String>()
                AgentUi.visitPublic(root) { visible.add(AgentUi.textFields(it.config).optString("text")) }
                assertFalse(visible.contains(label))
                assertEquals(true, visible.contains(app.getString(R.string.viture_duty_cycle)))
            }
        }
    }

    @Test fun waitingForDisplayVerificationOffersReadOnlyRetryOutsideVr() {
        val device = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE, nativeMode = 1)
        val state = mutableStateOf(GlassesState(connected = true, controllable = true, viture = device,
            displayVerificationPending = true))
        var retry: VitureDeviceState? = null
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                VitureDeviceControls(rememberMenuHost(), state.value,
                    overrideActions = VitureDeviceActions(state.value.viture!!.linkGeneration, retryDisplay = { retry = it }, restoreDisplay = { error("unexpected write") }))
            }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-display-retry").performScrollTo().performClick()
        assertEquals(device, retry)
        compose.runOnIdle { state.value = state.value.copy(vrActive = true) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-display-retry").assertDoesNotExist()
    }

    @Test fun unidentifiedStereoOffersExplicitDisplayRecoveryOutsideVr() {
        val device = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE, nativeMode = 1, displayMode = 0x37,
            error = RuntimeEnvironment.getApplication().getString(R.string.viture_display_identity_unknown))
        val state = mutableStateOf(GlassesState(connected = true, controllable = true, viture = device))
        var restored: VitureDeviceState? = null
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                VitureDeviceControls(rememberMenuHost(), state.value,
                    overrideActions = VitureDeviceActions(state.value.viture!!.linkGeneration, restoreDisplay = { restored = it }))
            }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-display-restore").performScrollTo().performClick()
        assertEquals(device, restored)
        compose.runOnIdle { state.value = state.value.copy(vrActive = true) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-display-restore").assertDoesNotExist()
    }

    @Test fun interruptedOffOffersTheSavedModeOnlyOutsideVr() {
        val restored = mutableListOf<Int?>()
        val state = mutableStateOf(GlassesState(connected = true, controllable = true,
            viture = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE, nativeMode = 1, nativeDof = 0,
                interruptedNativeDof = 2)))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                VitureDeviceControls(rememberMenuHost(), state.value,
                    overrideActions = VitureDeviceActions(state.value.viture!!.linkGeneration, restoreTracking = { restored += it.interruptedNativeDof }))
            }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-native-restore").performScrollTo().performClick()
        assertEquals(listOf(2), restored)
        compose.runOnIdle { state.value = state.value.copy(vrActive = true) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-native-restore").assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(vrTrackingRecovery = true,
                viture = state.value.viture!!.copy(interruptedNativeDof = null))
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-native-restore").performScrollTo().performClick()
        assertEquals(listOf(2, null), restored)
    }

    @Test fun unsupportedControlsRemainHiddenAndDisconnectRemovesControls() {
        val state = mutableStateOf(GlassesState(connected = true, controllable = true,
            viture = VitureDeviceState(imuRate = 3, imuRateMask = (1 shl 3) or (1 shl 5))))
        compose.setContent { Column { VitureDeviceControls(rememberMenuHost(), state.value) } }
        compose.renderPendingChanges()
        compose.onNodeWithTag("setting-viture-imu-rate").assertExists()
        compose.onNodeWithTag("setting-viture-native-mode").assertDoesNotExist()
        compose.onNodeWithTag("setting-viture-auto-exposure").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(connected = false) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("setting-viture-imu-rate").assertDoesNotExist()
    }

    @Test fun bypassHidesNativeOnlyControlsAndNativeSwitchIsAnExplicitAction() {
        var selected = true
        val state = mutableStateOf(GlassesState(connected = true, controllable = true,
            viture = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE, nativeMode = 1, nativeDof = 0, displayMode = 0x31)))
        compose.setContent {
            Column { VitureDeviceControls(rememberMenuHost(), state.value,
                overrideActions = VitureDeviceActions(state.value.viture!!.linkGeneration, nativeMode = { selected = it })) }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("setting-viture-native-mode").performClick()
        assertFalse(selected)
        compose.runOnIdle { state.value = state.value.copy(viture = state.value.viture!!.copy(nativeMode = 0)) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("setting-viture-native-tracking").assertDoesNotExist()
        compose.onNodeWithTag("setting-viture-device-display").assertExists()
    }

    @Test fun trackingResetUsesTheRecoveryActionAndBusyStatePreventsRepeats() {
        val state = mutableStateOf(GlassesState(connected = true, controllable = true,
            viture = VitureDeviceState(capabilities = VitureSdk.CAP_CARINA_RESET)))
        val commands = mutableListOf<Int>()
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                VitureDeviceControls(rememberMenuHost(), state.value,
                    overrideActions = VitureDeviceActions(state.value.viture!!.linkGeneration, control = { command, _, _ -> commands += command }))
            }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-tracking-reset").performScrollTo()
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-tracking-reset").performClick()
        assertEquals(listOf(VitureSdk.CONTROL_CARINA_RESET), commands)
        compose.runOnIdle { state.value = state.value.copy(viture = state.value.viture!!.copy(busy = true)) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-tracking-reset").assertIsNotEnabled()
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.viture_tracking_reset_hint)).assertExists()
    }
}
