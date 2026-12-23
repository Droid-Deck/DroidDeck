package com.droiddeck.launcher.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.agent.AgentException
import com.droiddeck.launcher.agent.AgentUi
import com.droiddeck.launcher.glasses.GlassesState
import com.droiddeck.launcher.glasses.VitureDeviceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VitureSdkImportControlsTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Before fun controlAnimationFrames() {
        compose.mainClock.autoAdvance = false
    }

    private fun assertAgentDenied(tag: String, commands: Boolean = false, code: String = "AGENT_COMMANDS_DISABLED") {
        val context = RuntimeEnvironment.getApplication()
        val previous = AgentAccess.commandsEnabled(context)
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        try {
            AgentAccess.setCommandsEnabled(context, commands)
            compose.runOnIdle {
                val failure = runCatching { AgentUi.click(context, node) }.exceptionOrNull()
                assertEquals(code, (failure as? AgentException)?.code)
            }
        } finally {
            AgentAccess.setCommandsEnabled(context, previous)
        }
    }

    @Test fun cameraPreviewRequiresAgentOptInButStillOpensForTheWearer() {
        compose.setContent {
            Column {
                VitureCameraControls(GlassesState(connected = true, controllable = true, vitureUsbName = "glasses",
                    viture = VitureDeviceState(cameraVid = 1, cameraPid = 2)))
            }
        }
        compose.renderPendingChanges()
        assertAgentDenied("viture-camera-open")
        compose.onNodeWithTag("viture-camera-preview").assertDoesNotExist()
        compose.onNodeWithTag("viture-camera-open").performClick()
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-camera-preview").assertExists()
    }

    @Test fun cameraPromptKeepsTheSessionDrawerUntilPermissionReturns() {
        val session = Robolectric.buildActivity(SessionActivity::class.java).get()
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(android.Manifest.permission.CAMERA)
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides session) {
                Column {
                    VitureCameraControls(GlassesState(connected = true, controllable = true, vitureUsbName = "glasses",
                        viture = VitureDeviceState(cameraVid = 1, cameraPid = 2)))
                }
            }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-camera-open").performClick()
        compose.renderPendingChanges()
        compose.onNodeWithText(text(R.string.viture_camera_allow)).performClick()
        compose.runOnIdle {
            assertTrue(session.vitureCameraPermissionOpen)
            val request = shadowOf(session).lastRequestedPermission
            session.activityResultRegistry.dispatchResult(request.requestCode, false)
            assertFalse(session.vitureCameraPermissionOpen)
        }
        compose.renderPendingChanges()
        compose.onNodeWithText(text(R.string.viture_camera_settings)).performClick()
        compose.runOnIdle {
            assertTrue(session.vitureCameraPermissionOpen)
            val settings = shadowOf(session).nextStartedActivityForResult
            assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.intent.action)
            session.activityResultRegistry.dispatchResult(settings.requestCode, Activity.RESULT_CANCELED, null)
            assertFalse(session.vitureCameraPermissionOpen)
        }
    }

    @Test fun importOpensAndroidDocumentPickerAndRemainsAvailableAcrossTabs() {
        val displayTab = mutableStateOf(false)
        compose.setContent {
            Column { VitureSdkImportControls(GlassesState(vitureDetected = true), visible = displayTab.value) }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-import").assertDoesNotExist()
        compose.runOnIdle { displayTab.value = true }
        compose.renderPendingChanges()
        assertAgentDenied("viture-sdk-import")
        compose.onNodeWithTag("viture-sdk-import").performClick()
        val intent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertEquals("*/*", intent.type)
        assertTrue(intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)!!.contains("application/zip"))
    }

    @Test fun sessionPreservesTheDrawerUntilThePickerReturns() {
        val session = Robolectric.buildActivity(SessionActivity::class.java).get()
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides session) {
                VitureSdkImportControls(GlassesState(vitureDetected = true), visible = true)
            }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-import").performClick()
        compose.runOnIdle {
            assertTrue(session.vitureSdkPickerOpen)
            val request = shadowOf(session).nextStartedActivityForResult
            session.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_CANCELED, null)
            assertFalse(session.vitureSdkPickerOpen)
        }
        compose.onNodeWithTag("viture-sdk-import").assertExists()
    }

    @Test fun savedSdkCanBeRemovedWithoutGlassesAndLoadedCodeNeedsRestart() {
        val state = mutableStateOf(GlassesState(vitureSdkSaved = true))
        compose.setContent {
            Column { VitureSdkImportControls(state.value, visible = true) }
        }
        compose.renderPendingChanges()
        assertAgentDenied("viture-sdk-remove")
        compose.onNodeWithTag("viture-sdk-remove").assertExists()
        compose.onNodeWithTag("viture-sdk-import").assertDoesNotExist()
        compose.runOnIdle { state.value = GlassesState(vitureSdkAvailable = true, vitureSdkRestartRequired = true) }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-remove").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.gpu_ubwc_restart)).assertExists()
    }

    @Test fun importAppearsOnlyForDetectedVitureWithoutAnSdk() {
        val detected = mutableStateOf(false)
        val available = mutableStateOf(false)
        var imports = 0
        compose.setContent {
            Column { VitureSdkImportRow(detected.value, available.value, false, onGetSdk = {}) { imports++ } }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-import").assertDoesNotExist()
        compose.runOnIdle { detected.value = true }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-import").performClick()
        assertEquals(1, imports)
        compose.runOnIdle { available.value = true }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-import").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.viture_sdk_ready)).assertExists()
        compose.runOnIdle { detected.value = false }
        compose.renderPendingChanges()
        compose.onNodeWithText(text(R.string.viture_sdk_ready)).assertDoesNotExist()
    }

    @Test fun returningToSettingsShowsWhenSdkWasOnlyLoadedForThisSession() {
        compose.setContent {
            Column { VitureSdkImportRow(true, true, false, sessionOnly = true, onGetSdk = {}) {} }
        }
        compose.renderPendingChanges()
        compose.onNodeWithText(text(R.string.viture_sdk_session_only)).assertExists()
        compose.onNodeWithText(text(R.string.viture_sdk_ready_hint)).assertDoesNotExist()
    }

    @Test fun checkingAndInstallingPreventDuplicateImports() {
        val installing = mutableStateOf(false)
        compose.setContent {
            Column { VitureSdkImportRow(true, false, true, installing.value, onGetSdk = {}) {} }
        }
        compose.renderPendingChanges()
        compose.onNodeWithTag("viture-sdk-import").assertDoesNotExist()
        compose.onNodeWithTag("viture-sdk-progress").assertExists()
        compose.onNodeWithText(text(R.string.viture_sdk_checking)).assertExists()
        compose.runOnIdle { installing.value = true }
        compose.renderPendingChanges()
        compose.onNodeWithText(text(R.string.viture_sdk_installing)).assertExists()
        compose.onNodeWithTag("viture-sdk-import").assertDoesNotExist()
    }

    @Test fun validationRequiresConfirmationAndCancelDoesNotInstall() {
        val shown = mutableStateOf(true)
        var installs = 0
        var cancellations = 0
        compose.setContent {
            if (shown.value) VitureSdkConfirmation("2.4.0", "24 MB",
                onDismiss = { cancellations++; shown.value = false },
                onConfirm = { installs++; shown.value = false })
        }
        compose.renderPendingChanges()
        compose.onNodeWithText(text(R.string.viture_sdk_confirm_trust)).assertExists()
        assertEquals(0, installs)
        compose.onNodeWithText(text(R.string.common_cancel)).performClick()
        compose.renderPendingChanges()
        assertEquals(1, cancellations)
        assertEquals(0, installs)
        compose.runOnIdle { shown.value = true }
        compose.renderPendingChanges()
        assertAgentDenied("viture-sdk-confirm", code = "PROTECTED_CONTROL")
        assertAgentDenied("viture-sdk-confirm", commands = true, code = "PROTECTED_CONTROL")
        assertEquals(0, installs)
        compose.onNodeWithTag("viture-sdk-confirm").performClick()
        compose.renderPendingChanges()
        assertEquals(1, installs)
    }

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)
}
