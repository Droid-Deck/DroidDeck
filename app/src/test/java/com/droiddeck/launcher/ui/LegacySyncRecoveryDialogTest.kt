package com.droiddeck.launcher.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.os.Looper
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.WirelessAdbFix
import com.droiddeck.launcher.core.WirelessAdbPairingService
import com.droiddeck.launcher.core.WirelessAdbPairingService.Stage
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class LegacySyncRecoveryDialogTest {
    private val controller = Robolectric.buildActivity(Activity::class.java)
    private lateinit var activity: Activity
    private var dialog: AlertDialog? = null
    private val confirmations = mutableListOf<Boolean>()
    private var cancellations = 0
    private val stage = WirelessAdbPairingService.stage as MutableStateFlow<Stage>

    @Before
    fun setUp() {
        activity = controller.setup().get()
        activity.getSharedPreferences("phantom-process-limit", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        stage.value = Stage.Idle
        dialog?.dismiss()
        controller.pause().stop().destroy()
    }

    @Test
    fun legacyPairingWaitsForConsentBeforeStartingServiceAndGuide() {
        markLegacyRepair()
        var guideStarts = 0
        dialog = LegacySyncRecoveryDialog.startPairing(activity, true) { guideStarts++ }

        assertNull(shadowOf(activity).nextStartedService)
        assertEquals(0, guideStarts)
        dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val intent = shadowOf(activity).nextStartedService
        assertNotNull(intent)
        assertEquals(com.droiddeck.launcher.core.WirelessAdbPairingService::class.java.name, intent.component!!.className)
        assertTrue(intent.getBooleanExtra("enable_limit", false))
        assertTrue(intent.getBooleanExtra("recover_legacy_sync", false))
        assertEquals(1, guideStarts)
        assertTrue(com.droiddeck.launcher.core.LegacyDeviceConfigSync.pending(activity))
    }

    @Test
    fun busyPairingCannotAcknowledgeAnotherRecovery() {
        markLegacyRepair()
        var guideStarts = 0
        for (active in listOf(Stage.Waiting, Stage.CodeNeeded(), Stage.Working("Pairing"))) {
            stage.value = Stage.Idle
            dialog = LegacySyncRecoveryDialog.startPairing(activity, true) { guideStarts++ }
            stage.value = active
            dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(active, stage.value)
            assertNull(shadowOf(activity).nextStartedService)
            assertEquals(activity.getString(R.string.adbpair_busy), ShadowToast.getTextOfLatestToast())
            stage.value = Stage.Done
            assertEquals(0, guideStarts)
            assertTrue(com.droiddeck.launcher.core.LegacyDeviceConfigSync.pending(activity))
        }
        dialog = LegacySyncRecoveryDialog.startPairing(activity, true) { guideStarts++ }
        dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(activity).nextStartedService.getBooleanExtra("recover_legacy_sync", false))
        assertEquals(Stage.Waiting, stage.value)
        assertEquals(1, guideStarts)
    }

    @Test
    fun ordinaryPairingCanReopenItsGuideWithoutRestartingTheService() {
        assertTrue(WirelessAdbPairingService.start(activity))
        assertNotNull(shadowOf(activity).nextStartedService)
        for (active in listOf(Stage.Waiting, Stage.CodeNeeded("retry"))) {
            stage.value = active
            assertTrue(WirelessAdbPairingService.start(activity))
            assertEquals(active, stage.value)
            assertNull(shadowOf(activity).nextStartedService)
        }
        stage.value = Stage.Working("Applying")
        assertFalse(WirelessAdbPairingService.start(activity))
        assertNull(shadowOf(activity).nextStartedService)
    }

    @Test
    fun ordinaryPairingCannotJoinLegacyRecovery() {
        assertTrue(WirelessAdbPairingService.start(activity, enableLimit = true, recoverLegacySync = true))
        assertNotNull(shadowOf(activity).nextStartedService)
        assertFalse(WirelessAdbPairingService.start(activity))
        assertEquals(Stage.Waiting, stage.value)
        assertNull(shadowOf(activity).nextStartedService)
    }

    @Test
    fun cancellingLegacyPairingStartsNeitherServiceNorGuide() {
        markLegacyRepair()
        var guideStarts = 0
        dialog = LegacySyncRecoveryDialog.startPairing(activity, true) { guideStarts++ }
        dialog!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(shadowOf(activity).nextStartedService)
        assertEquals(0, guideStarts)
        assertTrue(com.droiddeck.launcher.core.LegacyDeviceConfigSync.pending(activity))
    }

    @Test
    fun normalPairingDoesNotAuthorizeDeviceWideRecovery() {
        markLegacyRepair()
        var guideStarts = 0
        dialog = LegacySyncRecoveryDialog.startPairing(activity, false) { guideStarts++ }

        assertNull(dialog)
        val intent = shadowOf(activity).nextStartedService
        assertNotNull(intent)
        assertFalse(intent.getBooleanExtra("enable_limit", true))
        assertFalse(intent.getBooleanExtra("recover_legacy_sync", true))
        assertEquals(1, guideStarts)
    }

    private fun markLegacyRepair() {
        activity.getSharedPreferences("phantom-process-limit", Context.MODE_PRIVATE)
            .edit().putBoolean("android12-off", true).commit()
    }

    private fun request(enabled: Boolean = true) {
        dialog = LegacySyncRecoveryDialog.request(activity, enabled, { cancellations++ }, confirmations::add)
    }

    @Test
    fun newUserRestoresWithoutSyncConsentOrDialog() {
        request()

        assertNull(dialog)
        assertEquals(listOf(false), confirmations)
        assertEquals(0, cancellations)
    }

    @Test
    fun removingLimitsDoesNotAskToRestoreSync() {
        markLegacyRepair()

        request(enabled = false)

        assertNull(dialog)
        assertEquals(listOf(false), confirmations)
        assertEquals(0, cancellations)
    }

    @Test
    fun legacyRestorationWaitsForExplicitConfirmation() {
        markLegacyRepair()

        request()

        assertNotNull(dialog)
        assertEquals(emptyList<Boolean>(), confirmations)
        assertEquals(0, cancellations)
        dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true), confirmations)
        assertEquals(0, cancellations)
    }

    @Test
    fun negativeButtonCancelsWithoutApplying() {
        markLegacyRepair()

        request()
        dialog!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(emptyList<Boolean>(), confirmations)
        assertEquals(1, cancellations)
    }

    @Test
    fun dismissGestureCancelsWithoutApplying() {
        markLegacyRepair()

        request()
        dialog!!.cancel()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(emptyList<Boolean>(), confirmations)
        assertEquals(1, cancellations)
    }

    @Test
    fun finishingActivityCancelsWithoutApplying() {
        markLegacyRepair()
        activity.finish()

        request()

        assertNull(dialog)
        assertEquals(emptyList<Boolean>(), confirmations)
        assertEquals(1, cancellations)
    }

    @Test
    fun cancellationIsDisplayedAsLocalizedMessage() {
        assertEquals(
            activity.getString(R.string.adbfix_legacy_sync_cancelled),
            LegacySyncRecoveryDialog.displayError(activity, LegacySyncRecoveryDialog.CANCELLED),
        )
        assertEquals("Connection failed", LegacySyncRecoveryDialog.displayError(activity, "Connection failed"))
    }

    @Test
    fun typedRecoveryFailureSurvivesTheStringCallbackAndDisplaysOnlyTheDiagnostic() {
        val message = activity.getString(R.string.adbfix_legacy_sync_not_confirmed, "Permission denied")
        val error = LegacySyncRecoveryDialog.failureMessage(WirelessAdbFix.LegacySyncRecoveryException(message), "Fallback")

        assertEquals("droiddeck:legacy-sync-recovery-failed:$message", error)
        assertTrue(LegacySyncRecoveryDialog.isRecoveryFailure(error))
        assertEquals(message, LegacySyncRecoveryDialog.displayError(activity, error))
    }

    @Test
    fun ordinaryFailureKeepsConnectionFallbackAndUsesFallbackWhenMessageIsMissing() {
        val error = LegacySyncRecoveryDialog.failureMessage(IllegalStateException("Connection refused"), "Fallback")

        assertEquals("Connection refused", error)
        assertFalse(LegacySyncRecoveryDialog.isRecoveryFailure(error))
        assertEquals(error, LegacySyncRecoveryDialog.displayError(activity, error))
        assertEquals("Fallback", LegacySyncRecoveryDialog.failureMessage(IllegalStateException(), "Fallback"))
    }
}
