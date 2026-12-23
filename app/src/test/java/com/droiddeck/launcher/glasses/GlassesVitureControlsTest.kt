package com.droiddeck.launcher.glasses

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.agent.AgentException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class GlassesVitureControlsTest {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var state: MutableStateFlow<GlassesState>
    private lateinit var settings: MutableStateFlow<GlassesSettings>
    private lateinit var stateBefore: GlassesState
    private lateinit var settingsBefore: GlassesSettings
    private lateinit var device: RecordingDevice
    private val fieldsBefore = mutableMapOf<String, Any?>()

    private fun field(name: String) = Glasses::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Before fun prepare() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("glasses", Context.MODE_PRIVATE).edit().clear().commit()
        for (name in listOf("app", "handler", "model", "link", "linkDevice", "failedSdkDevice", "retriedSdkDevice", "linkGeneration", "sink", "latest", "imuPackets", "nativeHostTracking", "nativeChoiceWithoutSerial", "vrNativeDof", "vrServers", "nativeFallback", "vrUnavailableSince", "vrStereoRequested", "hostTrial", "deferredHost", "trackingChoice", "hostRequest", "screenChoice", "pendingDisplay", "vrDisplayRequest", "usb", "displays")) {
            fieldsBefore[name] = field(name).get(null)
        }
        fieldsBefore["lostVrRestoreKey"] = field("lostVrRestoreKey").get(null)
        field("lostVrRestoreKey").set(null, null)
        fieldsBefore["recoveryPoll"] = field("recoveryPoll").get(null)
        field("recoveryPoll").set(null, null)
        fieldsBefore["sdkLossPending"] = field("sdkLossPending").get(null)
        field("sdkLossPending").set(null, false)
        field("usb").set(null, context.getSystemService(android.hardware.usb.UsbManager::class.java))
        field("app").set(null, context)
        field("handler").set(null, handler)
        field("model").set(null, VitureProtocol.sdkModel("Beast"))
        field("nativeHostTracking").set(null, null)
        field("nativeChoiceWithoutSerial").set(null, false)
        field("vrServers").set(null, emptyMap<String, SteamVr.Server>())
        field("pendingDisplay").set(null, null)
        field("vrNativeDof").set(null, null)
        field("nativeFallback").set(null, false)
        field("vrUnavailableSince").set(null, null)
        field("vrStereoRequested").set(null, false)
        field("hostTrial").set(null, null)
        field("deferredHost").set(null, null)
        field("sink").set(null, null)
        field("linkDevice").set(null, null)
        field("failedSdkDevice").set(null, null)
        (field("steamVrSpatialGate").get(null) as SteamVrSpatialGate).cancel()
        @Suppress("UNCHECKED_CAST")
        state = field("_state").get(null) as MutableStateFlow<GlassesState>
        @Suppress("UNCHECKED_CAST")
        settings = field("_settings").get(null) as MutableStateFlow<GlassesSettings>
        stateBefore = state.value
        settingsBefore = settings.value
        settings.value = GlassesSettings()
        state.value = GlassesState(connected = true, controllable = true,
            displayId = 2, width = 1920, height = 1200, hz = 60f,
            resolutions = listOf(GlassesResolution(1920, 1080), GlassesResolution(1920, 1200)),
            viture = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE,
                nativeMode = 1, nativeDof = 0, displayMode = 0x34))
        device = RecordingDevice()
        field("link").set(null, device)
        (field("modeState").get(null) as GlassesModeState).manualDisplayAccepted()
    }

    @After fun cleanUp() {
        handler.removeCallbacksAndMessages(null)
        (field("steamVrSpatialGate").get(null) as SteamVrSpatialGate).cancel()
        (field("modeState").get(null) as GlassesModeState).manualDisplayAccepted()
        for ((name, value) in fieldsBefore) field(name).set(null, value)
        state.value = stateBefore
        settings.value = settingsBefore
    }

    @Test fun failedTrackingPausePublishesStoppedStateAndRestartsHostTracking() {
        prepareFailedPause()

        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 1f)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(false, true), device.trackingRequests)
        assertFalse(device.trackingDuringRead!!)
        assertFalse(device.trackingBeforeRestart!!)
        assertTrue(device.trackingEnabled)
        assertTrue(state.value.tracking)
        assertFalse(state.value.viture!!.busy)
        assertNotNull(state.value.viture!!.error)
        assertEquals(0, state.value.viture!!.nativeDof)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun failedRestartKeepsTrackingStoppedAndAllowsALaterRetry() {
        prepareFailedPause()
        device.failStart = true

        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 1f)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(false, true), device.trackingRequests)
        assertFalse(device.trackingEnabled)
        assertFalse(state.value.tracking)
        val error = state.value.viture!!.error
        assertNotNull(error)
        assertFalse(state.value.viture!!.busy)
        assertTrue(device.controls.isEmpty())

        device.failStart = false
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(false, true, true), device.trackingRequests)
        assertTrue(device.trackingEnabled)
        assertTrue(state.value.tracking)
        assertEquals(error, state.value.viture!!.error)
    }

    @Test fun onlySustainedStatusLossWithoutALiveServerReleasesNativeTracking() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        val clock = shadowOf(Looper.getMainLooper())
        fun unavailable(live: Boolean? = false) {
            Glasses.steamVrUnavailable { live }
            clock.idle()
        }

        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        Glasses.setVrActive(true)
        unavailable()
        firstSdkPose()
        clock.idleFor(Duration.ofSeconds(29))
        unavailable()
        assertEquals(0f, device.nativeDof)
        Glasses.setVrActive(true)
        clock.idleFor(Duration.ofSeconds(2))
        unavailable()
        clock.idleFor(Duration.ofSeconds(31))
        unavailable(live = null)
        unavailable()
        clock.idleFor(Duration.ofSeconds(31))
        unavailable(live = true)
        unavailable()
        assertTrue(state.value.vrActive)
        assertEquals(0f, device.nativeDof)
        clock.idleFor(Duration.ofSeconds(30))
        unavailable()
        assertFalse(state.value.vrActive)
        assertEquals(2f, device.nativeDof)
        assertNull(field("vrNativeDof").get(null))
        Glasses.setVrActive(true)
        clock.idle()
        assertTrue(state.value.vrActive)
        assertEquals(0f, device.nativeDof)
    }

    @Test fun inconclusiveServerScanOffersManualRecoveryUntilANewRunningReport() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        val clock = shadowOf(Looper.getMainLooper())
        fun uncertain() {
            Glasses.steamVrUnavailable(100) { null }
            Glasses.steamVrUnavailable(30_100) { null }
            clock.idle()
            assertTrue(state.value.vrTrackingRecovery)
            assertEquals(0f, device.nativeDof)
        }
        Glasses.setVrActive(true)
        uncertain()
        val offer = state.value.viture!!
        assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(RuntimeEnvironment.getApplication()) {
                Glasses.restoreInterruptedTracking(offer)
            }
        }
        Glasses.setVrActive(true)
        Glasses.restoreInterruptedTracking(offer)
        clock.idle()
        assertFalse(state.value.vrTrackingRecovery)
        assertEquals(0f, device.nativeDof)
        uncertain()
        Glasses.restoreInterruptedTracking(state.value.viture!!)
        clock.idle()
        assertEquals(2f, device.nativeDof)
        assertFalse(state.value.vrTrackingRecovery)
        assertTrue(state.value.vrActive)
    }

    @Test fun revokedVrRecoveryResumesHostPollingAfterModeRead() = verifyRevokedVrRecovery(false)

    @Test fun revokedVrRecoveryResumesHostPollingAfterSdkWait() = verifyRevokedVrRecovery(true)

    private fun verifyRevokedVrRecovery(atWrite: Boolean) = withAgentTracking(true) { app ->
        val clock = shadowOf(Looper.getMainLooper())
        Glasses.setVrActive(true)
        Glasses.steamVrUnavailable(100) { null }
        Glasses.steamVrUnavailable(30_100) { null }
        clock.idle()
        assertTrue(state.value.vrTrackingRecovery)
        assertTrue(device.trackingEnabled)
        device.trackingRequests.clear()
        device.controls.clear()
        val revoke = {
            AgentAccess.setCommandsEnabled(app, false)
            AgentAccess.setCommandsEnabled(app, true)
        }
        if (atWrite) device.beforeControlLock = revoke else device.beforeDofRead = revoke
        AgentAccess.dispatchUiAction(app) { Glasses.restoreInterruptedTracking(state.value.viture!!) }
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(false, true), device.trackingRequests)
        assertTrue(device.controls.isEmpty())
        assertTrue(state.value.tracking && device.trackingEnabled)
        assertEquals(0f, device.nativeDof)
        assertTrue(state.value.vrTrackingRecovery)
        Glasses.restoreInterruptedTracking(state.value.viture!!)
        clock.idle()
        assertEquals(2f, device.nativeDof)
    }

    @Test fun reconnectKeepsTheLiveSteamVrOwnersTrackingSuspension() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setVrActive(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        val key = prefs.all.keys.single { it.startsWith("nativeRestore.") }
        val server = SteamVr.Server(123, 456)
        field("vrServers").set(null, mapOf(key to server))
        reconnect("serial-a")
        var observed: SteamVr.Server? = null
        Glasses.steamVrUnavailable(100) { null }
        Glasses.steamVrUnavailable(30_100) {
            observed = it
            if (it == server) true else null
        }
        clock.idle()
        assertEquals(server, observed)
        assertFalse(state.value.vrTrackingRecovery)
        assertEquals(0f, device.nativeDof)
        Glasses.setVrActive(false)
        clock.idle()
        assertEquals(2f, device.nativeDof)
        assertTrue((field("vrServers").get(null) as Map<*, *>).isEmpty())
    }

    @Test fun inconclusiveServerScanOffersRecoveryAfterSamePairReconnects() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setVrActive(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertEquals(0f, device.nativeDof)
        reconnect("serial-a")
        Glasses.steamVrUnavailable(100) { null }
        Glasses.steamVrUnavailable(30_100) { null }
        clock.idle()
        assertTrue(state.value.vrTrackingRecovery)
        assertEquals(0f, device.nativeDof)
        Glasses.restoreInterruptedTracking(state.value.viture!!)
        clock.idle()
        assertEquals(2f, device.nativeDof)
        assertFalse(state.value.vrTrackingRecovery)
    }

    private fun suspendForSteamVr(loseReadback: Boolean = false) {
        field("linkDevice").set(null, glasses("serial-a"))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        finishInitialization()
        if (loseReadback) device.beforeHandoff = {
            device.nativeMode = -1f
            device.failDofRead = true
        }
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
    }

    @Test fun automaticHandoffRollsBackWhenBothNativeGettersStayUnreadable() {
        suspendForSteamVr(loseReadback = true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(11))
        assertTrue(state.value.vrActive)
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertTrue(device.trackingRequests.isEmpty())
        assertNull(field("vrNativeDof").get(null))
        assertNotNull(state.value.viture!!.error)
        Glasses.setVrActive(true)
        clock.idle()
        assertEquals(2f, device.nativeDof)
    }

    @Test fun automaticHandoffNeedsAPoseFromTheCurrentPoll() {
        suspendForSteamVr()
        assertNotNull(device.trackingPoll)
        sdkCallbacks().onPose(floatArrayOf(0f, 0f, 0f, 1f), 100L, Any())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(state.value.vrActive)
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertFalse(device.trackingEnabled)
        assertTrue(state.value.viture!!.nativeTracking)
    }

    @Test fun automaticPoseCommitsHostPollingButRetainsTheSteamVrExitRestore() {
        suspendForSteamVr()
        firstSdkPose()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(11))
        assertNull(field("hostTrial").get(null))
        assertTrue(device.trackingEnabled)
        assertEquals(0f, device.nativeDof)
        Glasses.setVrActive(false)
        clock.idle()
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
    }

    @Test fun adoptingTheAutomaticTrialRetainsItsOriginalDeadlineAndRollback() {
        suspendForSteamVr()
        val clock = shadowOf(Looper.getMainLooper())
        val poll = checkNotNull(device.trackingPoll)
        clock.idleFor(Duration.ofSeconds(7))
        Glasses.setHeadTracking(true)
        clock.idle()
        assertTrue(poll === device.trackingPoll)
        assertNotNull(field("vrNativeDof").get(null))
        device.failDofRead = true
        clock.idleFor(Duration.ofSeconds(4))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertNull(field("hostTrial").get(null))
    }

    @Test fun adoptedAutomaticTrialCommitsOnlyTheCurrentPollAcrossVrExit() {
        suspendForSteamVr()
        Glasses.setHeadTracking(true)
        Glasses.setVrActive(false)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        sdkCallbacks().onPose(floatArrayOf(0f, 0f, 0f, 1f), 100L, Any())
        clock.idle()
        assertNotNull(field("vrNativeDof").get(null))
        firstSdkPose()
        assertNull(field("vrNativeDof").get(null))
        clock.idleFor(Duration.ofSeconds(11))
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
        assertTrue(settings.value.headTracking)
    }

    @Test fun reconnectedSteamVrSuspensionNeedsAPoseBeforeAnExplicitHandoffCanCommit() {
        suspendForSteamVr()
        val oldPoll = checkNotNull(device.trackingPoll)
        firstSdkPose()
        reconnect("serial-a")
        val poll = checkNotNull(device.trackingPoll)
        assertTrue(poll !== oldPoll)
        Glasses.setHeadTracking(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        sdkCallbacks().onPose(floatArrayOf(0f, 0f, 0f, 1f), 100L, oldPoll)
        clock.idle()
        assertNotNull(field("vrNativeDof").get(null))
        clock.idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(2f), device.controls.map { it.second })
        assertTrue(state.value.viture!!.nativeTracking)
    }

    @Test fun reconnectedSteamVrTrialCommitsOnTheNewPoll() {
        suspendForSteamVr()
        reconnect("serial-a")
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        firstSdkPose()
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrNativeDof").get(null))
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun automaticPoseLossRestoresBeforeClosingTheControlLink() {
        suspendForSteamVr()
        firstSdkPose()
        device.failDofRead = true
        sdkCallbacks().onLost()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertEquals(2f, device.nativeDof)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun transientControlFailureAfterPoseLossGetsOneRetryBeforeClose() {
        suspendForSteamVr()
        firstSdkPose()
        device.failRestore = true
        sdkCallbacks().onLost()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertFalse(device.closed)
        device.failRestore = false
        device.failDofRead = true
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0f, 2f, 2f), device.controls.map { it.second })
        assertEquals(2f, device.nativeDof)
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
    }

    @Test fun delayedControlRetryCannotCloseOrWriteToAReplacement() {
        suspendForSteamVr()
        firstSdkPose()
        device.failRestore = true
        sdkCallbacks().onLost()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        reconnect("serial-b")
        clock.idleFor(Duration.ofSeconds(1))
        assertFalse(device.closed)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun lossBeforeTheFirstAutomaticPoseClosesTheFailedLinkAfterRollback() {
        suspendForSteamVr()
        sdkCallbacks().onLost()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
        assertNull(field("link").get(null))
        assertNull(field("lostVrRestoreKey").get(null))
    }

    private fun losePoseAndControlLink(serial: String = "serial-a") {
        suspendForSteamVr()
        firstSdkPose()
        device.failRestore = true
        sdkCallbacks().onLost()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.closed)
        assertNotNull(field("lostVrRestoreKey").get(null))
        val usb = field("usb").get(null) as android.hardware.usb.UsbManager
        shadowOf(usb).addOrUpdateUsbDevice(glasses(serial), true)
    }

    @Test fun steamVrExitAfterPoseLossReopensOnlyControlsOnceAndKeepsTheRetryPrompt() {
        losePoseAndControlLink()
        val controls = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { controls }
        assertFalse(controls.closed)
        state.value = state.value.copy(vrActive = false)
        Glasses.retryLostVrRestore { controls }
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 2f), controls.controls)
        assertTrue(controls.closed)
        assertTrue(controls.trackingRequests.isEmpty())
        assertTrue(state.value.poseReadFailed)
        assertNull(field("link").get(null))
        assertNull(field("lostVrRestoreKey").get(null))
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun steamVrExitRecoveryRequiresFreshOffAndPreservesTheRecordOnReadFailure() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val controls = RecordingDevice(hasImu = false).apply { failDofRead = true }
        Glasses.retryLostVrRestore { controls }
        assertTrue(controls.closed)
        assertTrue(controls.controls.isEmpty())
        assertNotNull(field("lostVrRestoreKey").get(null))
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun queuedVrRestartDefersLostTrackingRecoveryUntilTheNextExit() {
        losePoseAndControlLink()
        Glasses.setVrActive(false)
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.vrActive)
        assertNotNull(field("lostVrRestoreKey").get(null))
        state.value = state.value.copy(vrActive = false)
        val controls = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { controls }
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 2f), controls.controls)
        assertNull(field("lostVrRestoreKey").get(null))
    }

    @Test fun vrStartDuringControlOpenPreventsTheWriteWithoutConsumingTheRestore() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val controls = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore {
            Glasses.setVrActive(true)
            controls
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(controls.closed)
        assertTrue(controls.controls.isEmpty())
        assertNotNull(field("lostVrRestoreKey").get(null))
    }

    @Test fun lostTrackingRecoveryRetriesATransientOpenFailureOnlyOnce() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        var attempts = 0
        Glasses.retryLostVrRestore { attempts++; null }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(2, attempts)
        assertNotNull(field("lostVrRestoreKey").get(null))
        val controls = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { controls }
        assertEquals(2f, controls.nativeDof)
        assertNull(field("lostVrRestoreKey").get(null))
    }

    @Test fun unreadableOwnerBeforeOpenGetsOneDelayedIdentityCheck() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val usb = field("usb").get(null) as android.hardware.usb.UsbManager
        shadowOf(usb).addOrUpdateUsbDevice(glasses(null), true)
        val controls = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { controls }
        assertFalse(controls.closed)
        assertTrue(controls.controls.isEmpty())
        shadowOf(usb).addOrUpdateUsbDevice(glasses("serial-a"), true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(controls.closed)
        assertEquals(2f, controls.nativeDof)
        assertNull(field("lostVrRestoreKey").get(null))
    }

    @Test fun unreadableOwnerAfterOpenClosesControlsAndVerifiesAgainBeforeRetry() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val usb = field("usb").get(null) as android.hardware.usb.UsbManager
        val first = RecordingDevice(hasImu = false)
        val second = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore {
            if (first.closed) second else {
                shadowOf(usb).addOrUpdateUsbDevice(glasses(null), true)
                first
            }
        }
        assertTrue(first.closed)
        assertTrue(first.controls.isEmpty())
        shadowOf(usb).addOrUpdateUsbDevice(glasses("serial-a"), true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(second.closed)
        assertEquals(2f, second.nativeDof)
        assertNull(field("lostVrRestoreKey").get(null))
    }

    @Test fun lostTrackingRecoveryUsesFreshControlsAfterAReadFailure() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val first = RecordingDevice(hasImu = false).apply { failDofRead = true }
        val retry = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { if (first.closed) retry else first }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(first.closed)
        assertTrue(first.controls.isEmpty())
        assertTrue(retry.closed)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 2f), retry.controls)
        assertNull(field("lostVrRestoreKey").get(null))
    }

    @Test fun delayedLostTrackingRetryRejectsAReplacementAfterAFailedWrite() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val first = RecordingDevice(hasImu = false).apply { failRestore = true }
        val replacement = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { if (first.closed) replacement else first }
        assertTrue(first.closed)
        assertNotNull(field("lostVrRestoreKey").get(null))
        val usb = field("usb").get(null) as android.hardware.usb.UsbManager
        shadowOf(usb).addOrUpdateUsbDevice(glasses("serial-b"), true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(replacement.closed)
        assertTrue(replacement.controls.isEmpty())
        assertNull(field("lostVrRestoreKey").get(null))
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun steamVrExitRecoveryDoesNotOverwriteANewerNativeMode() {
        losePoseAndControlLink()
        state.value = state.value.copy(vrActive = false)
        val controls = RecordingDevice(hasImu = false).apply { nativeDof = 1f }
        Glasses.retryLostVrRestore { controls }
        assertTrue(controls.closed)
        assertTrue(controls.controls.isEmpty())
        assertNull(field("lostVrRestoreKey").get(null))
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun steamVrExitRecoveryIgnoresAReplacementAtTheSameUsbPath() {
        losePoseAndControlLink(serial = "serial-b")
        state.value = state.value.copy(vrActive = false)
        val replacement = RecordingDevice(hasImu = false)
        Glasses.retryLostVrRestore { replacement }
        assertFalse(replacement.closed)
        assertTrue(replacement.controls.isEmpty())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun rejectedRestoreAfterAutomaticPoseLossRemainsBoundToTheSameGlasses() {
        suspendForSteamVr()
        firstSdkPose()
        device.failRestore = true
        sdkCallbacks().onLost()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.closed)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0f, 2f, 2f), device.controls.map { it.second })
        assertNull(field("lostVrRestoreKey").get(null))
        reconnect("serial-b")
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun automaticPoseLossPreservesANewerNativeChoice() {
        suspendForSteamVr()
        firstSdkPose()
        device.nativeDof = 1f
        sdkCallbacks().onLost()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0f), device.controls.map { it.second })
        assertEquals(1f, device.nativeDof)
    }

    @Test fun automaticTimeoutCannotWriteToAReplacement() {
        suspendForSteamVr(loseReadback = true)
        reconnect("serial-b")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(device.controls.isEmpty())
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun rejectedHostPollingRestoresNativeTrackingBeforeSteamVrStops() {
        field("linkDevice").set(null, glasses("serial-a"))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        device.failStart = true
        finishInitialization()
        Glasses.setVrActive(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertTrue(state.value.vrActive)
        assertFalse(state.value.tracking)
        assertEquals(2f, device.nativeDof)
        assertNotNull(state.value.viture!!.error)
        assertNull(field("vrNativeDof").get(null))
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(4, 2)
        Glasses.setVrActive(true)
        clock.idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(true), device.trackingRequests)
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        Glasses.setVrActive(false)
        device.failStart = false
        Glasses.setVrActive(true)
        clock.idle()
        assertTrue(state.value.tracking)
        assertEquals(0f, device.nativeDof)
    }

    @Test fun failedPollingRollbackIsBoundedAndRetainsTheRestoreForTheSamePair() {
        field("linkDevice").set(null, glasses("serial-a"))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 1f
        device.failStart = true
        device.failRestore = true
        finishInitialization()
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(listOf(true), device.trackingRequests)
        assertEquals(listOf(0f, 1f, 1f, 1f), device.controls.map { it.second })
        assertNotNull(field("vrNativeDof").get(null))
        assertNotNull(state.value.viture!!.error)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        reconnect("serial-a")
        assertEquals(1f, device.nativeDof)
    }

    @Test fun rejectedHandoffKeepsRuntimeActiveAndNativeTrackingUntilRetry() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        device.failHandoff = true
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.vrActive)
        assertNotNull((field("steamVrSpatialGate").get(null) as SteamVrSpatialGate).deadline)
        assertNotNull(state.value.viture!!.error)
        assertFalse(state.value.tracking)
        assertFalse(settings.value.headTracking)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f), device.controls)
        device.failHandoff = false
        finishInitialization()
        assertTrue(state.value.tracking)
        assertTrue(settings.value.headTracking)
        assertNull(state.value.viture!!.error)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
    }

    @Test fun nativeTrackingDiscoveredDuringVrIsSuspendedAndRestoredOnStop() {
        field("linkDevice").set(null, glasses("serial-a"))
        prepareUnknownNativeMode()
        state.value = state.value.copy(vrActive = true)
        finishInitialization()
        assertTrue(device.controls.isEmpty())
        device.nativeMode = 1f
        device.nativeDof = 2f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f), device.controls)
        assertTrue(state.value.tracking)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertFalse(state.value.tracking)
    }

    @Test fun choosingHostTrackingDuringSteamVrCancelsThePendingNativeRestore() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, state.value.viture!!.nativeDof)

        Glasses.setHeadTracking(true)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(settings.value.headTracking)
        assertEquals(0, state.value.viture!!.nativeDof)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f), device.controls)
    }

    @Test fun acceptedNativeTrackingDoesNotRestartHostWhenReadbackFails() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        state.value = state.value.copy(tracking = true)
        device.failDofRead = true
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 2f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, state.value.viture!!.nativeDof)
        assertFalse(settings.value.headTracking)
        assertFalse(state.value.tracking)
        assertEquals(listOf(false), device.trackingRequests)
    }

    @Test fun firstVirtualScreenChoiceSavesRecoveryBeforeDisablingNativeTracking() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        settings.value = settings.value.copy(headTracking = false)
        finishInitialization()
        state.value = state.value.copy(supportsScreen3dof = true)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        var staged: Any? = null
        device.beforeHandoff = {
            staged = prefs.all.filterKeys { it.startsWith("nativeRestore.") }.values.singleOrNull()
        }
        Glasses.set3dof(true)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertNull(staged)
        assertEquals(2f, device.nativeDof)
        assertTrue(device.controls.isEmpty())
        assertTrue(prefs.getBoolean("headTracking", false))
        assertEquals(GlassesSettings.PICTURE_SCREEN, prefs.getInt("picture3d", -1))
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, staged)
        assertEquals(0f, device.nativeDof)
        assertTrue(device.trackingEnabled)
        assertTrue(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        firstSdkPose()
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun anonymousGlassesSaveHostChoiceBeforeHandoffAndUndoItOnRejection() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        settings.value = settings.value.copy(headTracking = false)
        finishInitialization()
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        var staged = false
        device.beforeHandoff = { staged = prefs.getBoolean("headTracking", false) }
        device.failHandoff = true
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(staged)
        assertFalse(settings.value.headTracking)
        assertFalse(prefs.getBoolean("headTracking", true))
        assertEquals(2f, device.nativeDof)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun rejectedHostPollOnAnonymousGlassesRollsBackOnlyOnThisLink() {
        field("linkDevice").set(null, glasses(null))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        device.failStart = true
        settings.value = settings.value.copy(headTracking = false, gameOnGlasses = false)
        finishInitialization()
        state.value = state.value.copy(supportsScreen3dof = true)
        Glasses.set3dof(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertTrue(state.value.viture!!.nativeTracking)
        assertFalse(settings.value.headTracking)
        assertFalse(settings.value.gameOnGlasses)
        assertNotNull(state.value.viture!!.error)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    private fun startFailingAnonymousTrial() {
        field("linkDevice").set(null, glasses(null))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        settings.value = settings.value.copy(headTracking = false)
        finishInitialization()
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(field("hostTrial").get(null))
        device.failRestore = true
    }

    private fun loseAnonymousTrial(timeoutFirst: Boolean = false) {
        startFailingAnonymousTrial()
        val clock = shadowOf(Looper.getMainLooper())
        if (timeoutFirst) {
            clock.idleFor(Duration.ofMillis(10_050))
            assertNull(field("hostTrial").get(null))
            assertFalse(settings.value.headTracking)
            assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        }
        sdkCallbacks().onLost()
        clock.idle()
        assertFalse(device.closed)
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
    }

    @Test fun anonymousLossAfterTimeoutWaitsForTheScheduledRollback() {
        loseAnonymousTrial(timeoutFirst = true)
        device.failRestore = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(listOf(0f, 2f, 2f), device.controls.map { it.second })
        assertEquals(2f, device.nativeDof)
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
        assertNull(field("link").get(null))
    }

    @Test fun anonymousLossBetweenRetriesDoesNotRestartTheTimeoutBudget() {
        startFailingAnonymousTrial()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofMillis(10_350))
        assertEquals(listOf(0f, 2f, 2f), device.controls.map { it.second })
        sdkCallbacks().onLost()
        clock.idle()
        assertFalse(device.closed)
        clock.idleFor(Duration.ofMillis(300))
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0f, 2f, 2f, 2f), device.controls.map { it.second })
    }

    @Test fun anonymousLossAfterTimeoutDoesNotTouchAnUnidentifiedReplacement() {
        loseAnonymousTrial(timeoutFirst = true)
        reconnect(null)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(device.closed)
        assertTrue(device.controls.isEmpty())
        assertFalse(state.value.poseReadFailed)
    }

    @Test fun newerHostChoiceCancelsTheRollbackButStillClosesTheLostLink() {
        loseAnonymousTrial(timeoutFirst = true)
        device.failRestore = false
        val requests = device.trackingRequests.toList()
        Glasses.setHeadTracking(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertFalse(device.closed)
        assertFalse(state.value.tracking)
        assertFalse(device.trackingEnabled)
        assertEquals(requests, device.trackingRequests)
        clock.idleFor(Duration.ofSeconds(1))
        assertTrue(settings.value.headTracking)
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
    }

    @Test fun retryDuringPoseLossCannotInterruptNativeRollbackOrRestartPolling() {
        loseAnonymousTrial()
        val clock = shadowOf(Looper.getMainLooper())
        val requests = device.trackingRequests.toList()
        state.value = state.value.copy(poseReadFailed = true)
        Glasses.retryPoseReads()
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        sdkCallbacks().onLost()
        clock.idle()
        assertFalse(device.closed)
        assertFalse(state.value.tracking)
        assertEquals(requests, device.trackingRequests)
        device.failRestore = false
        clock.idleFor(Duration.ofMillis(350))
        assertEquals(2f, device.nativeDof)
        assertTrue(device.closed)
        reconnect(null)
        assertTrue(device.trackingEnabled)
        assertTrue(state.value.tracking)
    }

    @Test fun anonymousLossRestoresOnTheOnlyIdentifiableLinkBeforeClose() {
        loseAnonymousTrial()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofMillis(350))
        assertFalse(device.closed)
        device.failRestore = false
        clock.idleFor(Duration.ofMillis(350))
        assertTrue(device.closed)
        assertEquals(listOf(0f, 2f, 2f, 2f), device.controls.map { it.second })
        assertEquals(2f, device.nativeDof)
        assertTrue(state.value.poseReadFailed)
        assertNull(field("link").get(null))
    }

    @Test fun anonymousLossGivesUpAfterTwoRetriesWithoutHidingTheFailure() {
        loseAnonymousTrial()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(device.closed)
        assertTrue(state.value.poseReadFailed)
        assertEquals(listOf(0f, 2f, 2f, 2f), device.controls.map { it.second })
    }

    @Test fun anonymousLossCannotRetryOrCloseAReplacement() {
        loseAnonymousTrial()
        reconnect("serial-b")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(device.closed)
        assertTrue(device.controls.isEmpty())
        assertFalse(state.value.poseReadFailed)
    }

    @Test fun anonymousTrialRollsBackWhenReadbackNeverLetsPollingStart() {
        field("linkDevice").set(null, glasses(null))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        settings.value = settings.value.copy(headTracking = false)
        finishInitialization()
        device.beforeHandoff = { device.failDofRead = true }
        Glasses.setHeadTracking(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertEquals(0f, device.nativeDof)
        clock.idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(settings.value.headTracking)
        assertNull(field("hostTrial").get(null))
    }

    @Test fun anAnonymousTrialTimeoutCannotReachAReplacementPair() {
        field("linkDevice").set(null, glasses(null))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setHeadTracking(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertNotNull(field("hostTrial").get(null))
        reconnect("serial-b")
        clock.idleFor(Duration.ofSeconds(11))
        assertTrue(device.controls.isEmpty())
        assertNull(field("hostTrial").get(null))
    }

    @Test fun acceptedHostTrackingSurvivesFailedDofReadback() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setHeadTracking(false)
        shadowOf(Looper.getMainLooper()).idle()
        device.failDofRead = true
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0f, device.nativeDof)
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertTrue(settings.value.headTracking)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean("headTracking", false))
        assertFalse(state.value.tracking)
        state.value = state.value.copy(viture = state.value.viture!!.copy(worn = true))
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertFalse(state.value.viture!!.nativeTracking)
        assertTrue(settings.value.headTracking)
        assertTrue(state.value.tracking)
        assertEquals(listOf(true), device.trackingRequests)
    }

    private fun attachGlasses() {
        val app = RuntimeEnvironment.getApplication()
        val usb = app.getSystemService(android.hardware.usb.UsbManager::class.java)
        val glasses = vitureUsb(0x1131)
        shadowOf(usb).addOrUpdateUsbDevice(glasses, true)
        field("usb").set(null, usb)
        field("displays").set(null, app.getSystemService(android.hardware.display.DisplayManager::class.java))
        field("linkDevice").set(null, glasses)
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
    }

    @Test fun bypassDisplayEventAloneRestoresHostTracking() {
        attachGlasses()
        device.nativeDof = 2f
        finishInitialization()
        assertFalse(settings.value.headTracking)
        device.nativeMode = 0f
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(2, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.value.headTracking)
        assertTrue(state.value.tracking)
        assertEquals(0, state.value.viture!!.nativeMode)
    }

    @Test fun nativeDisplayEventStopsHostPollingWithoutASeparateTrackingEvent() {
        attachGlasses()
        state.value = state.value.copy(tracking = true, viture = state.value.viture!!.copy(nativeMode = 0, nativeDof = null))
        device.trackingEnabled = true
        device.nativeDof = 2f
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(2, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, state.value.viture!!.nativeDof)
        assertFalse(state.value.tracking)
        assertFalse(device.trackingEnabled)
        assertFalse(settings.value.headTracking)
    }

    @Test fun unknownNativeDisplayTrackingPausesHostUntilReadback() {
        attachGlasses()
        state.value = state.value.copy(tracking = true, viture = state.value.viture!!.copy(nativeMode = 0, nativeDof = null))
        device.trackingEnabled = true
        device.failDofRead = true
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(2, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.tracking)
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(listOf(false, true), device.trackingRequests)
        assertTrue(state.value.tracking)
    }

    @Test fun delayedNativeDisplayReadDuringVrHandsTrackingBackToTheHostOnce() {
        attachGlasses()
        ReflectionHelpers.setField(field("linkDevice").get(null), "mSerialNumber", "serial-a")
        state.value = state.value.copy(vrActive = true, tracking = true,
            viture = state.value.viture!!.copy(nativeMode = 0, nativeDof = null))
        device.trackingEnabled = true
        device.nativeDof = 2f
        device.failDofRead = true
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(2, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.tracking)
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f), device.controls)
        assertEquals(listOf(false, true), device.trackingRequests)
        assertEquals(0, state.value.viture!!.nativeDof)
        assertTrue(state.value.tracking)
    }

    @Test fun acceptedBypassDoesNotReuseTheOldNativeModeWhileAwaitingReadback() {
        attachGlasses()
        device.nativeDof = 2f
        finishInitialization()
        device.nativeMode = -1f
        Glasses.setVitureNativeMode(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, state.value.viture!!.nativeMode)
        assertNull(state.value.viture!!.nativeDof)
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertFalse(state.value.tracking)
        device.nativeMode = 0f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(state.value.viture!!.nativeTrackingKnown)
        assertTrue(state.value.tracking)
        assertTrue(settings.value.headTracking)
    }

    @Test fun nativeModeActivationRetriesItsHostHandoffAfterAnUnknownReadback() {
        attachGlasses()
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeMode = 0, nativeDof = null))
        device.failDofRead = true
        Glasses.setVitureNativeMode(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_MODE to 1f), device.controls)
        assertFalse(state.value.tracking)
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(0, state.value.viture!!.nativeDof)
        assertTrue(state.value.tracking)
    }

    @Test fun newerNativeChoiceCancelsOutstandingHostReadback() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        finishInitialization()
        device.failDofRead = true
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        device.failDofRead = false
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 1f)
        shadowOf(Looper.getMainLooper()).idle()
        val reads = device.stateReads
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(reads, device.stateReads)
        assertEquals(1, state.value.viture!!.nativeDof)
    }

    @Test fun failedHandoffReadbackStopsRetryingWithoutStartingUnsafePolling() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        finishInitialization()
        device.failDofRead = true
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        val reads = device.stateReads
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(reads + 2, device.stateReads)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f), device.controls)
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(state.value.tracking)
    }

    @Test fun explicitOffDuringNativeTrackingOverridesSavedPreference() {
        device.nativeDof = 2f
        finishInitialization()
        assertFalse(settings.value.headTracking)
        Glasses.setHeadTracking(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertFalse(prefs.getBoolean("headTracking", true))
        device.nativeDof = 0f
        finishInitialization()
        assertFalse(settings.value.headTracking)
    }

    @Test fun revokedCarinaResetKeepsTheOriginButAPartialFailureInvalidatesIt() {
        val context = RuntimeEnvironment.getApplication()
        val session = SpatialTracking.session
        session.reset(42, 1.6f)
        val before = session.originGeneration
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        state.value = state.value.copy(tracking = true)
        try {
            AgentAccess.setCommandsEnabled(context, true)
            device.beforeControlLock = { AgentAccess.setCommandsEnabled(context, false) }
            AgentAccess.dispatchUiAction(context) { Glasses.setVitureControl(VitureSdk.CONTROL_CARINA_RESET) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(device.controls.isEmpty())
            assertEquals(before, session.originGeneration)
            assertEquals(before, device.originAtRestart)
            assertFalse(session.needsRecenter)
            device.failReset = true
            Glasses.setVitureControl(VitureSdk.CONTROL_CARINA_RESET)
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(state.value.viture!!.error)
            assertEquals(before + 1, session.originGeneration)
            assertEquals(before + 1, device.originAtRestart)
        } finally {
            AgentAccess.setCommandsEnabled(context, false)
            session.reset(43, 1.6f)
            SpatialTracking.refreshStatus()
        }
    }

    @Test fun carinaRecenterInvalidatesTheOriginOnlyWhenAccepted() {
        val session = SpatialTracking.session
        session.reset(42, 1.6f)
        val before = session.originGeneration
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        state.value = state.value.copy(tracking = true)
        try {
            device.failRecenter = true
            Glasses.setVitureControl(VitureSdk.CONTROL_CARINA_RECENTER)
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(state.value.viture!!.error)
            assertEquals(before, device.originAtRestart)
            assertEquals(before, session.originGeneration)
            assertFalse(session.needsRecenter)
            device.failRecenter = false
            Glasses.setVitureControl(VitureSdk.CONTROL_CARINA_RECENTER)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(false, true, false, true), device.trackingRequests)
            assertEquals(before + 1, device.originAtRestart)
            assertEquals(before + 1, session.originGeneration)
            assertTrue(session.recenterPending)
        } finally {
            session.reset(43, 1.6f)
            SpatialTracking.refreshStatus()
        }
    }

    private fun vitureUsb(pid: Int, name: String = "/dev/bus/usb/001/002") =
        Shadow.newInstanceOf(UsbDevice::class.java).also {
            ReflectionHelpers.setField(it, "mName", name)
            ReflectionHelpers.setField(it, "mVendorId", VitureProtocol.VENDOR_ID)
            ReflectionHelpers.setField(it, "mProductId", pid)
        }

    @Test fun agentCannotSaveThePowerOnDisplayWithoutCommandAccess() {
        val app = RuntimeEnvironment.getApplication()
        val panel = com.droiddeck.launcher.ui.VitureDeviceActions(state.value.viture!!.linkGeneration)
        val denied = assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(app) { panel.saveDisplay() }
        }
        assertEquals("AGENT_COMMANDS_DISABLED", denied.code)
        val direct = assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(app) { Glasses.setVitureControl(VitureSdk.CONTROL_DEFAULT_DISPLAY) }
        }
        assertEquals("AGENT_COMMANDS_DISABLED", direct.code)
        panel.saveDisplay()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
    }

    @Test fun agentCannotLockThePhysicalDisplayButtonWithoutOptIn() {
        val panel = com.droiddeck.launcher.ui.VitureDeviceActions(state.value.viture!!.linkGeneration)
        val denied = assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(RuntimeEnvironment.getApplication()) {
                panel.control(VitureSdk.CONTROL_DISPLAY_BUTTON, 0f, 0)
            }
        }
        assertEquals("AGENT_COMMANDS_DISABLED", denied.code)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
    }

    @Test fun bridgeOmitsWearStateFromStatusWhileLocalControlsKeepIt() {
        state.value = state.value.copy(viture = state.value.viture!!.copy(worn = true))
        assertFalse(Glasses.status().getJSONObject("viture").has("worn"))
        assertEquals(true, state.value.viture!!.worn)
    }

    @Test fun bridgeSavesPreferencesWithoutCommandAccessWhenNativeTrackingIsOff() =
        checkTrackingPreferences({ Glasses.setAgentHeadTracking(true) }, { Glasses.setAgent3dof(true) })

    @Test fun agentUiSavesPreferencesWithoutCommandAccessWhenNativeTrackingIsOff() =
        checkTrackingPreferences({ Glasses.setHeadTracking(true) }, { Glasses.set3dof(true) })

    private fun checkTrackingPreferences(headTracking: () -> Unit, screen: () -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        settings.value = settings.value.copy(headTracking = false)
        AgentAccess.dispatchUiAction(context, headTracking)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.value.headTracking)
        assertTrue(device.controls.isEmpty())
        assertTrue(device.trackingRequests.isEmpty())

        state.value = state.value.copy(supportsScreen3dof = true)
        AgentAccess.dispatchUiAction(context, screen)
        device.nativeDof = 2f
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(GlassesSettings.PICTURE_SCREEN, settings.value.picture3d)
        assertFalse(settings.value.headTracking)
        assertTrue(context.getSharedPreferences("glasses", Context.MODE_PRIVATE).getBoolean("headTracking", false))
        assertTrue(device.controls.isEmpty())
        assertTrue(device.trackingRequests.isEmpty())
        assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(context, screen)
        }
        assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(context, headTracking)
        }
    }

    private fun withAgentTracking(consumer: Boolean, test: (Context) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        field("linkDevice").set(null, glasses("serial-a"))
        if (consumer) field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        settings.value = settings.value.copy(headTracking = false, gameOnGlasses = false)
        state.value = state.value.copy(supportsScreen3dof = true)
        device.nativeDof = 2f
        finishInitialization()
        AgentAccess.setCommandsEnabled(context, true)
        try {
            test(context)
        } finally {
            AgentAccess.setCommandsEnabled(context, false)
        }
    }

    private fun assertNativeTrackingPreserved(context: Context) {
        assertTrue(device.controls.isEmpty())
        assertEquals(2f, device.nativeDof)
        assertTrue(device.trackingRequests.isEmpty())
        assertNull(field("hostTrial").get(null))
        assertNull(field("deferredHost").get(null))
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertTrue(prefs.getBoolean("headTracking", false))
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun revokingCommandsBeforeDispatchKeepsOnlyTheScreenPreference() = withAgentTracking(true) { context ->
        AgentAccess.dispatchUiAction(context) {
            Glasses.set3dof(true)
            Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        }
        AgentAccess.setCommandsEnabled(context, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNativeTrackingPreserved(context)
        assertEquals(GlassesSettings.PICTURE_SCREEN, settings.value.picture3d)
        assertTrue(settings.value.gameOnGlasses)
        assertFalse(settings.value.headTracking)
    }

    @Test fun disabledBridgeCannotPerformADeferredHandoffWhenAConsumerArrives() = withAgentTracking(false) { context ->
        AgentAccess.dispatchUiAction(context) { Glasses.setAgentHeadTracking(true) }
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertNotNull(field("deferredHost").get(null))
        AgentAccess.setCommandsEnabled(context, false)
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        clock.idleFor(Duration.ofSeconds(1))
        assertNativeTrackingPreserved(context)
        assertFalse(settings.value.headTracking)
        Glasses.setHeadTracking(true)
        clock.idle()
        assertEquals(0f, device.nativeDof)
        assertTrue(device.trackingEnabled)
    }

    @Test fun reEnablingCommandsDoesNotReviveADeferredScreenRequest() = withAgentTracking(false) { context ->
        AgentAccess.dispatchUiAction(context) { Glasses.setAgent3dof(true) }
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertNotNull(field("deferredHost").get(null))
        AgentAccess.setCommandsEnabled(context, false)
        AgentAccess.setCommandsEnabled(context, true)
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        clock.idle()
        assertNativeTrackingPreserved(context)
        assertEquals(GlassesSettings.PICTURE_SCREEN, settings.value.picture3d)
        AgentAccess.dispatchUiAction(context) { Glasses.setAgent3dof(true) }
        clock.idle()
        assertEquals(0f, device.nativeDof)
    }

    @Test fun delayedNativeReadbackCannotOutliveCommandConsent() = withAgentTracking(true) { context ->
        prepareUnknownNativeMode()
        AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        AgentAccess.setCommandsEnabled(context, false)
        device.nativeMode = 1f
        clock.idleFor(Duration.ofSeconds(1))
        assertNativeTrackingPreserved(context)
    }

    @Test fun revocationDuringTheModeReadPreventsTheNativeWrite() = withAgentTracking(true) { context ->
        device.beforeDofRead = { AgentAccess.setCommandsEnabled(context, false) }
        AgentAccess.dispatchUiAction(context) { Glasses.setAgentHeadTracking(true) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AgentAccess.commandsEnabled(context))
        assertNativeTrackingPreserved(context)
        assertFalse(state.value.viture!!.busy)
    }

    @Test fun queuedSdkRemovalRequiresTheOriginalGrantAndLeavesWearerRemovalAvailable() = withAgentTracking(false) { context ->
        val file = context.noBackupFilesDir.resolve("viture-sdk/current/NOTICE")
        file.parentFile!!.mkdirs()
        file.writeText("installed")
        state.value = state.value.copy(vitureSdkSaved = true)
        lateinit var grant: AgentAccess.CommandGrant
        AgentAccess.dispatchUiAction(context) { grant = checkNotNull(AgentAccess.requireCommandsForUiAction()) }
        runBlocking {
            val removal = async(start = CoroutineStart.UNDISPATCHED) { runCatching { Glasses.removeVitureSdk(grant) } }
            AgentAccess.setCommandsEnabled(context, false)
            AgentAccess.setCommandsEnabled(context, true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(removal.await().exceptionOrNull() is IllegalStateException)
            assertEquals("installed", file.readText())
            assertTrue(state.value.vitureSdkSaved)
            AgentAccess.setCommandsEnabled(context, false)
            val wearer = async(start = CoroutineStart.UNDISPATCHED) { Glasses.removeVitureSdk(null) }
            shadowOf(Looper.getMainLooper()).idle()
            wearer.await()
            assertFalse(file.exists())
            assertFalse(state.value.vitureSdkSaved)
        }
    }

    @Test fun directOffRechecksConsentAfterWaitingForTheSdkLock() = withAgentTracking(true) { context ->
        device.beforeControlLock = {
            AgentAccess.setCommandsEnabled(context, false)
            AgentAccess.setCommandsEnabled(context, true)
        }
        AgentAccess.dispatchUiAction(context) { Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertTrue(device.controls.isEmpty())
        assertFalse(state.value.viture!!.busy)
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
    }

    @Test fun revokedOffCannotRetireTheSavedModeAfterReadingAnAlreadySuspendedPair() = withAgentTracking(false) { context ->
        rejectTrackingRestore()
        val pending = field("vrNativeDof").get(null)
        assertNotNull(pending)
        device.controls.clear()
        device.beforeDofRead = { AgentAccess.setCommandsEnabled(context, false) }
        AgentAccess.dispatchUiAction(context) { Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f) }
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertFalse(AgentAccess.commandsEnabled(context))
        assertSame(pending, field("vrNativeDof").get(null))
        assertTrue(device.controls.isEmpty())
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
    }

    @Test fun revokingOffAfterStagingPreservesTheEarlierRestore() = withAgentTracking(false) { context ->
        rejectTrackingRestore()
        device.controls.clear()
        device.nativeDof = 1f
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        var staged = false
        device.beforeControlLock = {
            staged = prefs.all.any { it.key.endsWith(".replacing") && it.value == -2 }
            AgentAccess.setCommandsEnabled(context, false)
        }
        AgentAccess.dispatchUiAction(context) { Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(staged)
        assertTrue(device.controls.isEmpty())
        assertEquals(1f, device.nativeDof)
        assertEquals(listOf(2), prefs.all.filterKeys { it.startsWith("nativeRestore.") }.values.toList())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun revocationDoesNotCancelRollbackOfAnAuthorizedWrite() = withAgentTracking(false) { context ->
        AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        clock.idle()
        assertEquals(0f, device.nativeDof)
        AgentAccess.setCommandsEnabled(context, false)
        clock.idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertEquals(2f, device.nativeDof)
    }

    @Test fun bridgeOffSurvivesAReplacementWithoutSendingItACommand() {
        val context = RuntimeEnvironment.getApplication()
        settings.value = settings.value.copy(headTracking = true)
        AgentAccess.dispatchUiAction(context) { Glasses.setAgentHeadTracking(false) }
        field("linkGeneration").setLong(null, field("linkGeneration").getLong(null) + 1)
        val replacement = RecordingDevice()
        field("link").set(null, replacement)
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(settings.value.headTracking)
        assertFalse(context.getSharedPreferences("glasses", Context.MODE_PRIVATE).getBoolean("headTracking", true))
        assertTrue(replacement.controls.isEmpty())
        assertTrue(replacement.trackingRequests.isEmpty())
    }

    @Test fun screenPreferenceSurvivesSupportedReplacementsWithoutHardwareWrites() {
        val context = RuntimeEnvironment.getApplication()
        AgentAccess.setCommandsEnabled(context, true)
        try {
            for (on in listOf(true, false)) {
                AgentAccess.dispatchUiAction(context) { Glasses.setAgent3dof(on) }
                field("linkGeneration").setLong(null, field("linkGeneration").getLong(null) + 1)
                device = RecordingDevice().apply { nativeDof = 2f }
                field("link").set(null, device)
                state.value = state.value.copy(supportsScreen3dof = true, viture = state.value.viture!!.copy(nativeDof = 2))
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(if (on) GlassesSettings.PICTURE_SCREEN else GlassesSettings.PICTURE_AUTO, settings.value.picture3d)
                assertTrue(settings.value.gameOnGlasses)
                assertFalse(settings.value.headTracking)
                assertTrue(device.controls.isEmpty())
                assertTrue(device.trackingRequests.isEmpty())
            }
            AgentAccess.dispatchUiAction(context) { Glasses.setAgent3dof(true) }
            field("linkGeneration").setLong(null, field("linkGeneration").getLong(null) + 1)
            state.value = state.value.copy(supportsScreen3dof = false)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(GlassesSettings.PICTURE_AUTO, settings.value.picture3d)
        } finally {
            AgentAccess.setCommandsEnabled(context, false)
        }
    }

    @Test fun bridgeOnSurvivesAPlainLinkReplacementWithoutChangingHardware() {
        val context = RuntimeEnvironment.getApplication()
        field("link").set(null, object : GlassesLink {
            override val hasImu = true
            override fun send(msgId: Int, payload: ByteArray) = error("stale device")
            override fun close() {}
        })
        settings.value = settings.value.copy(headTracking = false)
        AgentAccess.dispatchUiAction(context) { Glasses.setAgentHeadTracking(true) }
        field("linkGeneration").setLong(null, field("linkGeneration").getLong(null) + 1)
        field("link").set(null, device)
        device.nativeDof = 2f
        finishInitialization()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(context.getSharedPreferences("glasses", Context.MODE_PRIVATE).getBoolean("headTracking", false))
        assertFalse(settings.value.headTracking)
        assertEquals(2f, device.nativeDof)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun disconnectedBridgePreferenceSurvivesAConnectionWithoutChangingNativeTracking() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        field("link").set(null, null)
        settings.value = settings.value.copy(headTracking = false)
        AgentAccess.dispatchUiAction(context) { Glasses.setAgentHeadTracking(true) }
        field("linkGeneration").setLong(null, field("linkGeneration").getLong(null) + 1)
        field("link").set(null, device)
        device.nativeDof = 2f
        finishInitialization()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prefs.getBoolean("headTracking", false))
        assertFalse(settings.value.headTracking)
        assertEquals(2f, device.nativeDof)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun disconnectedAgentPreferenceCannotBecomeAHardwareWriteOnConnection() {
        field("link").set(null, null)
        state.value = state.value.copy(viture = null)
        settings.value = settings.value.copy(headTracking = false)
        val context = RuntimeEnvironment.getApplication()
        AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.value.headTracking)
        Glasses.setHeadTracking(false)
        shadowOf(Looper.getMainLooper()).idle()
        AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        field("link").set(null, device)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(settings.value.headTracking)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun agentTrackingPreferencesStayAvailableOnAPlainLinkAndCannotCrossAHandoff() {
        val plain = object : GlassesLink {
            override val hasImu = true
            override fun send(msgId: Int, payload: ByteArray) = true
            override fun close() {}
        }
        field("link").set(null, plain)
        state.value = state.value.copy(viture = null, supportsScreen3dof = true)
        settings.value = settings.value.copy(headTracking = false)
        val context = RuntimeEnvironment.getApplication()
        AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.value.headTracking)
        AgentAccess.dispatchUiAction(context) { Glasses.set3dof(true) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.value.screen3dof)
        Glasses.setHeadTracking(false)
        shadowOf(Looper.getMainLooper()).idle()
        AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        field("link").set(null, device)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(settings.value.headTracking)
        assertTrue(device.controls.isEmpty())
        assertThrows(AgentException::class.java) {
            AgentAccess.dispatchUiAction(context) { Glasses.setHeadTracking(true) }
        }
    }

    @Test fun agentCannotReconfigureTrackingOrItsSensorsWithoutOptIn() {
        val app = RuntimeEnvironment.getApplication()
        for (operation in listOf(VitureSdk.CONTROL_CARINA_RECENTER, VitureSdk.CONTROL_CARINA_RESET,
            VitureSdk.CONTROL_NATIVE_RECENTER, VitureSdk.CONTROL_IMU_RATE, VitureSdk.CONTROL_CARINA_AUTO_EXPOSURE,
            VitureSdk.CONTROL_CARINA_MANUAL_EXPOSURE)) {
            val denied = assertThrows(AgentException::class.java) {
                AgentAccess.dispatchUiAction(app) { Glasses.setVitureControl(operation) }
            }
            assertEquals("AGENT_COMMANDS_DISABLED", denied.code)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
    }

    @Test fun revokingAQueuedCameraSelectionAlsoBlocksItsLifecycleRestart() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        val usb = shadowOf(app.getSystemService(android.hardware.usb.UsbManager::class.java))
        val glasses = vitureUsb(0x1131)
        val camera = vitureUsb(0x2000, "/dev/bus/usb/001/003")
        usb.addOrUpdateUsbDevice(glasses, true)
        usb.addOrUpdateUsbDevice(camera, true)
        val preview = VitureCamera(app, camera.vendorId, camera.productId, glasses.deviceName)
        val worker = VitureCameraWorker()
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        worker.execute { release.await(10, TimeUnit.SECONDS) }
        try {
            AgentAccess.setCommandsEnabled(app, true)
            preview.start()
            AgentAccess.dispatchUiAction(app) { preview.select(checkNotNull(preview.source.value)) }
            assertEquals(VitureCamera.Status.STARTING, preview.status.value)
            AgentAccess.setCommandsEnabled(app, false)
            AgentAccess.setCommandsEnabled(app, true)
            worker.execute { drained.countDown() }
            release.countDown()
            assertTrue(drained.await(10, TimeUnit.SECONDS))
            assertEquals(VitureCamera.Status.FAILED, preview.status.value)
            assertNull(preview.frame.value)
            preview.stop()
            preview.start()
            assertEquals(VitureCamera.Status.SELECT, preview.status.value)
            assertNotNull(preview.source.value)
        } finally {
            release.countDown()
            worker.close()
            preview.close()
            AgentAccess.setCommandsEnabled(app, false)
        }
    }

    @Test fun usbPromptHoldsTheDrawerUntilItsResultOrPreviewDisposal() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        val usb = shadowOf(app.getSystemService(android.hardware.usb.UsbManager::class.java))
        val glasses = vitureUsb(0x1131)
        val camera = vitureUsb(0x2000, "/dev/bus/usb/001/003")
        usb.addOrUpdateUsbDevice(glasses, true)
        usb.addOrUpdateUsbDevice(camera, false)
        val prompts = mutableListOf<Boolean>()
        val preview = VitureCamera(app, camera.vendorId, camera.productId, glasses.deviceName) { prompts += it }
        try {
            preview.start()
            preview.select(checkNotNull(preview.source.value))
            assertEquals(listOf(true), prompts)
            val receiver = ReflectionHelpers.getField<android.content.BroadcastReceiver>(preview, "receiver")
            val action = ReflectionHelpers.getField<String>(preview, "permissionAction")
            receiver.onReceive(app, android.content.Intent(action))
            assertEquals(listOf(true, false), prompts)
            assertEquals(VitureCamera.Status.USB_DENIED, preview.status.value)
            preview.start()
            assertEquals(listOf(true, false, true), prompts)
        } finally {
            preview.close()
        }
        assertEquals(listOf(true, false, true, false), prompts)
    }

    @Test fun previewRequiresAnExplicitSourceEvenWithPermissionAndRejectsStaleSelection() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        val usb = shadowOf(app.getSystemService(android.hardware.usb.UsbManager::class.java))
        val glasses = vitureUsb(0x1131)
        val first = vitureUsb(0x2000, "/dev/bus/usb/001/003")
        val other = vitureUsb(0x2000, "/dev/bus/usb/001/004")
        usb.addOrUpdateUsbDevice(first, true)
        val preview = VitureCamera(app, first.vendorId, first.productId, glasses.deviceName)
        try {
            preview.start()
            assertEquals(VitureCamera.Status.DISCONNECTED, preview.status.value)
            usb.addOrUpdateUsbDevice(glasses, true)
            preview.start()
            assertEquals(VitureCamera.Status.SELECT, preview.status.value)
            val stale = checkNotNull(preview.source.value)
            val denied = assertThrows(AgentException::class.java) {
                AgentAccess.dispatchUiAction(app) { preview.select(stale) }
            }
            assertEquals("AGENT_COMMANDS_DISABLED", denied.code)
            assertSame(stale, preview.source.value)
            assertEquals(VitureCamera.Status.SELECT, preview.status.value)
            usb.addOrUpdateUsbDevice(other, true)
            preview.start()
            assertEquals(VitureCamera.Status.DISCONNECTED, preview.status.value)
            usb.removeUsbDevice(first)
            preview.start()
            preview.select(stale)
            assertEquals(VitureCamera.Status.SELECT, preview.status.value)
            assertEquals(other.deviceName, preview.source.value?.path)
            assertNull(preview.frame.value)
        } finally {
            preview.close()
        }
    }

    private fun publishRetry(opened: GlassesLink) {
        val usb = glasses("serial-a")
        field("linkDevice").set(null, usb)
        field("failedSdkDevice").set(null, usb)
        field("link").set(null, opened)
        field("linkGeneration").setLong(null, field("linkGeneration").getLong(null) + 1)
        state.value = state.value.copy(poseReadFailed = true, connected = false, tracking = false)
        Glasses::class.java.getDeclaredMethod("publishOpenedLink", GlassesLink::class.java)
            .apply { isAccessible = true }.invoke(Glasses, opened)
    }

    private fun reopenForPoseRetry() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        publishRetry(device)
        finishInitialization()
        assertTrue(device.trackingEnabled)
        assertNotNull(device.trackingPoll)
        assertTrue(state.value.connected)
        assertTrue(state.value.poseReadFailed)
        assertTrue(state.value.poseRetryPending)
    }

    @Test fun poseRetryWaitsForAValidSampleFromTheReopenedPoll() {
        val previous = sdkCallbacks()
        reopenForPoseRetry()
        firstSdkPose(previous)
        sdkCallbacks().onPose(floatArrayOf(0f, 0f, 0f, 1f), 100L, Any())
        Glasses.retryPoseReads()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertTrue(state.value.poseRetryPending)
        assertTrue(state.value.poseReadFailed)
        assertFalse(device.closed)
        firstSdkPose()
        clock.idleFor(Duration.ofSeconds(11))
        assertFalse(state.value.poseRetryPending)
        assertFalse(state.value.poseReadFailed)
        assertNull(field("failedSdkDevice").get(null))
        assertNull(state.value.controlError)
    }

    private fun retryWithUsbPermissionPending() {
        val usb = field("usb").get(null) as android.hardware.usb.UsbManager
        shadowOf(usb).addOrUpdateUsbDevice(glasses("serial-a"), false)
        field("displays").set(null, RuntimeEnvironment.getApplication()
            .getSystemService(android.hardware.display.DisplayManager::class.java))
        state.value = state.value.copy(permission = Glasses.Permission.ASKING)
        Glasses.retryPoseReads()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(field("link").get(null))
    }

    @Test fun aSilentSdkRetryPrefersDirectUsbForTheSamePairAfterTheDeadline() {
        reopenForPoseRetry()
        val listener = sdkCallbacks()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertFalse(state.value.poseRetryPending)
        assertTrue(state.value.poseReadFailed)
        retryWithUsbPermissionPending()
        assertTrue(device.closed)
        firstSdkPose(listener)
        assertTrue(state.value.poseReadFailed)
        val unexpected = { _: Long -> error("unexpected transport") }
        val other = vitureUsb(0x1131, "/dev/bus/usb/001/003")
        val sdk = RecordingDevice()
        val direct = RecordingDevice()
        assertSame(sdk, Glasses.openVitureLink(other, true, { sdk }, unexpected, unexpected))
        assertSame(direct, Glasses.openVitureLink(glasses("serial-a"), true, unexpected, unexpected, { direct }))
    }

    @Test fun commandOnlyUsbRetryAfterSdkTimeoutOffersTheSdkAgain() {
        val controls = RecordingDevice(hasImu = false)
        publishRetry(controls)
        field("retriedSdkDevice").set(null, glasses("serial-a"))
        retryWithUsbPermissionPending()
        assertTrue(controls.closed)
        val unexpected = { _: Long -> error("unexpected direct transport") }
        assertSame(device, Glasses.openVitureLink(glasses("serial-a"), true, { device }, unexpected, unexpected))
    }

    @Test fun aLatePoseCanStillRecoverTheSameLinkAfterTheRetryDeadline() {
        reopenForPoseRetry()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        firstSdkPose()
        assertFalse(state.value.poseReadFailed)
        assertFalse(state.value.poseRetryPending)
        assertNull(state.value.controlError)
    }

    @Test fun directUsbRecoveryRequiresADecodableImuFrame() {
        val direct = object : GlassesLink {
            override val hasImu = true
            override fun send(msgId: Int, payload: ByteArray) = true
            override fun close() {}
        }
        publishRetry(direct)
        val listener = Glasses::class.java.getDeclaredMethod("linkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureLink.Listener
        listener.onImu(byteArrayOf(0), 1L)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.poseReadFailed)
        listener.onImu(ByteArray(12), 2L)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.poseReadFailed)
        assertFalse(state.value.poseRetryPending)
    }

    @Test fun commandOnlyFallbackKeepsRetryAvailableWithoutWaitingForAPose() {
        publishRetry(RecordingDevice(hasImu = false))
        assertTrue(state.value.connected)
        assertTrue(state.value.poseReadFailed)
        assertFalse(state.value.poseRetryPending)
    }

    @Test fun sdkPoseLossRetriesSdkOnceBeforePreferringDirectUsbForTheFailedDevice() {
        val luma = vitureUsb(0x1131)
        field("linkDevice").set(null, luma)
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onLost()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.poseReadFailed)
        assertNull(field("link").get(null))

        val unexpected = { _: Long -> error("unexpected transport") }
        val legacy = RecordingDevice()
        val other = vitureUsb(0x1131, "/dev/bus/usb/001/003")
        assertSame(device, Glasses.openVitureLink(other, true, { device }, unexpected, unexpected))
        assertSame(device, Glasses.openVitureLink(luma, true, { device }, unexpected, unexpected))
        assertSame(legacy, Glasses.openVitureLink(vitureUsb(0x1131), true, unexpected, unexpected, { legacy }))
        val attempts = mutableListOf<String>()
        assertSame(device, Glasses.openVitureLink(luma, true, { attempts += "sdk"; device }, unexpected,
            { attempts += "legacy"; null }))
        assertEquals(listOf("legacy", "sdk"), attempts)
    }

    @Test fun repeatedSdkPoseFailureKeepsCommandOnlyUsbAndIgnoresOldSdkCallbacks() {
        val usb = vitureUsb(0x1131)
        field("failedSdkDevice").set(null, usb)
        field("retriedSdkDevice").set(null, usb)
        val old = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        val controls = RecordingDevice(hasImu = false)
        val unexpected = { _: Long -> error("unexpected transport") }
        val adopted = Glasses.openVitureLink(usb, true, unexpected, unexpected, { controls })
        assertSame(controls, adopted)
        field("link").set(null, adopted)
        old.onLost()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(controls, field("link").get(null))
        assertFalse(controls.closed)
        assertSame(device, Glasses.openVitureLink(usb, true, { device }, unexpected, { null }))
    }

    @Test fun manualRetryWithNoRemainingLinkTriesSdkBeforeLegacyUsb() {
        val app = RuntimeEnvironment.getApplication()
        val usb = app.getSystemService(android.hardware.usb.UsbManager::class.java)
        val glasses = vitureUsb(0x1131)
        shadowOf(usb).addOrUpdateUsbDevice(glasses, false)
        field("usb").set(null, usb)
        field("displays").set(null, app.getSystemService(android.hardware.display.DisplayManager::class.java))
        field("link").set(null, null)
        field("failedSdkDevice").set(null, glasses)
        field("retriedSdkDevice").set(null, glasses)
        state.value = state.value.copy(permission = Glasses.Permission.ASKING, poseReadFailed = true)
        Glasses.retryPoseReads()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(glasses, field("failedSdkDevice").get(null))
        val unexpected = { _: Long -> error("unexpected direct transport") }
        assertSame(device, Glasses.openVitureLink(glasses, true, { device }, unexpected, unexpected))
    }

    @Test fun poseRetryRespectsPro2AndSdkOnlyTransportSupport() {
        val unexpected = { _: Long -> error("unexpected transport") }
        val pro2 = vitureUsb(VitureProtocol.PRO2_PRODUCT_ID)
        field("failedSdkDevice").set(null, pro2)
        val initializing = RecordingDevice(hasImu = false)
        assertSame(initializing, Glasses.openVitureLink(pro2, true, unexpected, { initializing }, unexpected))
        assertFalse(initializing.closed)
        for (pid in listOf(0x1104, VitureProtocol.BEAST_PRODUCT_ID, 0xffff)) {
            val usb = vitureUsb(pid)
            field("failedSdkDevice").set(null, usb)
            assertSame(device, Glasses.openVitureLink(usb, true, { device }, unexpected, unexpected))
        }
    }

    @Test fun pro2FallsBackWhenTheSdkCannotOpen() {
        val usb = vitureUsb(VitureProtocol.PRO2_PRODUCT_ID)
        val fallback = RecordingDevice()
        val unexpected = { _: Long -> error("unexpected transport") }
        assertSame(device, Glasses.openVitureLink(usb, true, { device }, unexpected, unexpected))
        assertSame(fallback, Glasses.openVitureLink(usb, true, { null }, { fallback }, unexpected))
        assertSame(fallback, Glasses.openVitureLink(usb, false, unexpected, { fallback }, unexpected))
    }

    @Test fun legacyUsbFallbackRequiresAKnownDirectTransport() {
        val unexpected = { _: Long -> error("unexpected transport") }
        for (pid in listOf(0x1011, 0x1019, 0x1131)) {
            val usb = vitureUsb(pid)
            assertSame(device, Glasses.openVitureLink(usb, true, { device }, unexpected, unexpected))
            assertSame(device, Glasses.openVitureLink(usb, true, { null }, unexpected, { device }))
            assertSame(device, Glasses.openVitureLink(usb, false, unexpected, unexpected, { device }))
        }
        for (pid in listOf(0x1104, VitureProtocol.PHANTOM_PRODUCT_ID, 0xffff)) {
            val usb = vitureUsb(pid)
            assertNull(Glasses.openVitureLink(usb, true, { null }, unexpected, unexpected))
            assertNull(Glasses.openVitureLink(usb, false, unexpected, unexpected, unexpected))
        }
    }

    private fun rejectTrackingRestore() {
        if (field("linkDevice").get(null) == null) field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.vrActive)
        assertEquals(0, state.value.viture!!.nativeDof)

        device.failRestore = true
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.vrActive)
        assertNotNull(state.value.viture!!.error)
        assertEquals(0, state.value.viture!!.nativeDof)
        device.failRestore = false
    }

    private fun glasses(serial: String?) = vitureUsb(0x1131).also {
        ReflectionHelpers.setField(it, "mSerialNumber", serial)
    }

    private fun reconnect(serial: String?, refuse: Boolean = false) {
        Glasses::class.java.getDeclaredMethod("closeLink").apply { isAccessible = true }.invoke(Glasses)
        device = RecordingDevice().apply { failRestore = refuse }
        field("linkDevice").set(null, glasses(serial))
        field("link").set(null, device)
        finishInitialization()
    }

    private fun reconnectAfterRejectedRestore(original: String?, replacement: String?, refuse: Boolean = false) {
        field("linkDevice").set(null, glasses(original))
        rejectTrackingRestore()
        reconnect(replacement, refuse)
    }

    @Test fun failedSteamVrRestoreOffersTheExactModeAfterRetriesAndRejectsAStaleClick() {
        rejectTrackingRestore()
        device.failRestore = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val recovery = state.value.viture!!
        assertEquals(2, recovery.interruptedNativeDof)
        device.failRestore = false
        Glasses.restoreInterruptedTracking(recovery)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertNull(state.value.viture!!.interruptedNativeDof)
        val writes = device.controls.size
        Glasses.restoreInterruptedTracking(recovery)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(writes, device.controls.size)
    }

    @Test fun disablingHostTrackingKeepsThePendingHardwareRestore() {
        rejectTrackingRestore()
        Glasses.setHeadTracking(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
        assertEquals(2, device.controls.count { it == VitureSdk.CONTROL_NATIVE_DOF to 2f })
        assertFalse(settings.value.headTracking)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun reconnectRetriesRejectedTrackingRestoreWithoutAnotherStop() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        assertEquals(0f, device.nativeDof)
        device.failRestore = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
        assertEquals(2, device.controls.count { it == VitureSdk.CONTROL_NATIVE_DOF to 2f })
    }

    @Test fun reconnectRetriesAreBoundedAndAnExplicitHostChoiceCancelsThem() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(3, device.controls.count { it == VitureSdk.CONTROL_NATIVE_DOF to 2f })
        reconnect("serial-a", refuse = true)
        device.failRestore = false
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(0f, device.nativeDof)
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    private fun failSettingsCommit(context: Context, prefs: SharedPreferences) {
        field("app").set(null, object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun remove(key: String): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }
                        override fun commit(): Boolean {
                            editor.apply()
                            return false
                        }
                    }
                }
            }
        })
    }

    @Test fun delayedFirstPollingFailureRestoresTheModeAndPreservesANewerScreenChoice() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        settings.value = settings.value.copy(headTracking = false, gameOnGlasses = false)
        state.value = state.value.copy(supportsScreen3dof = true)
        finishInitialization()
        Glasses.set3dof(true)
        Glasses.setVrActive(false)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertEquals(2f, device.nativeDof)
        assertTrue(device.trackingRequests.isEmpty())
        Glasses.set3dof(false)
        device.failStart = true
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        clock.idle()
        assertEquals(2f, device.nativeDof)
        assertFalse(settings.value.headTracking)
        assertFalse(settings.value.screen3dof)
        assertTrue(settings.value.gameOnGlasses)
        assertNotNull(state.value.viture!!.error)
    }

    private fun sdkCallbacks(generation: Long = field("linkGeneration").getLong(null)) =
        Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, generation) as VitureSdkLink.Listener

    private fun firstSdkPose(listener: VitureSdkLink.Listener = sdkCallbacks()) {
        listener.onPose(floatArrayOf(0f, 0f, 0f, 1f), 100L, device.trackingPoll)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun idleSetupKeepsNativeTrackingAndOffCancelsTheDeferredHandoff() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        finishInitialization()
        assertTrue(settings.value.headTracking)
        assertEquals(2f, device.nativeDof)
        Glasses.setHeadTracking(false)
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(settings.value.headTracking)
        assertTrue(device.controls.isEmpty())
        assertEquals(2f, device.nativeDof)
    }

    @Test fun deferredScreenChoiceUsesTheSerialAcquiredOnTheSameLink() {
        field("linkDevice").set(null, glasses(null))
        device.nativeDof = 2f
        finishInitialization()
        state.value = state.value.copy(supportsScreen3dof = true)
        Glasses.set3dof(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())

        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        var staged: Any? = null
        device.beforeHandoff = {
            staged = prefs.all.filterKeys { it.startsWith("nativeRestore.") }.values.singleOrNull()
        }
        field("linkDevice").set(null, glasses("serial-a"))
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, staged)
        assertEquals(0f, device.nativeDof)
        assertTrue(settings.value.headTracking)
        assertEquals(GlassesSettings.PICTURE_SCREEN, settings.value.picture3d)
        firstSdkPose()
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun deferredHostChoiceRejectsAChangedKnownSerialEvenOnTheSameGeneration() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        field("linkDevice").set(null, glasses("serial-b"))
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertEquals(2f, device.nativeDof)
    }

    @Test fun setupHandoffCannotFollowAReplacementLink() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        reconnect("serial-b")
        device.nativeDof = 1f
        finishInitialization()
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertEquals(1f, device.nativeDof)
    }

    @Test fun losingTheLastConsumerBeforeAValidPoseDoesNotStrandTheTrial() {
        startIdentifiedTrial()
        Glasses.clearPoseSink(field("sink").get(null) as Glasses.PoseSink)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(2f, device.nativeDof)
        assertNull(field("hostTrial").get(null))
    }

    private fun startIdentifiedTrial(failRead: Boolean = false) {
        field("linkDevice").set(null, glasses("serial-a"))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        settings.value = settings.value.copy(headTracking = false)
        device.nativeDof = 2f
        finishInitialization()
        device.beforeHandoff = { device.failDofRead = failRead }
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        assertNotNull(field("vrNativeDof").get(null))
    }

    @Test fun unreadableNativeModeStillAllowsRollbackOfTheAcknowledgedOff() {
        startIdentifiedTrial(failRead = true)
        device.nativeMode = -1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(settings.value.headTracking)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun unreadableNativeModeDoesNotOverrideANewerLiveDof() {
        startIdentifiedTrial(failRead = true)
        device.nativeMode = -1f
        device.failDofRead = false
        device.nativeDof = 1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(0f), device.controls.map { it.second })
        assertEquals(1f, device.nativeDof)
    }

    @Test fun acceptedNativeModeOnSupersedesAnExplicitHostTrial() {
        attachGlasses()
        startIdentifiedTrial()
        Glasses.setVitureNativeMode(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertNull(field("hostTrial").get(null))
        assertNull(field("vrNativeDof").get(null))
        assertTrue(settings.value.headTracking)
        assertEquals(0f, device.nativeDof)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF, VitureSdk.CONTROL_NATIVE_MODE), device.controls.map { it.first })
    }

    @Test fun rejectedNativeModeOnKeepsTheOriginalTrialDeadline() {
        startIdentifiedTrial()
        device.failNativeMode = true
        Glasses.setVitureNativeMode(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertNotNull(field("hostTrial").get(null))
        clock.idleFor(Duration.ofSeconds(11))
        assertEquals(2f, device.nativeDof)
        assertFalse(settings.value.headTracking)
    }

    @Test fun confirmedOffStillRollsBackWhenPollAndDofReadbackFail() {
        startIdentifiedTrial()
        assertTrue(device.trackingEnabled)
        assertEquals(0, state.value.viture!!.nativeDof)
        device.failDofRead = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertFalse(device.trackingEnabled)
        assertFalse(settings.value.headTracking)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun rejectedTrialRollbackRetriesEvenIfConfirmedOffBecomesUnreadable() {
        startIdentifiedTrial()
        device.failRestore = true
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofMillis(10_050))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        device.failRestore = false
        device.failDofRead = true
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun identifiedTrialRollsBackWhenReadbackNeverLetsPollingStart() {
        startIdentifiedTrial(failRead = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(listOf(0f, 2f), device.controls.map { it.second })
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(settings.value.headTracking)
        assertNull(field("hostTrial").get(null))
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun identifiedTrialCannotReplayAnUnconfirmedRestoreOnAnotherPair() {
        startIdentifiedTrial(failRead = true)
        reconnect("serial-b")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun rejectedTrialRollbackOffersRecoveryAfterReadbackReturns() {
        startIdentifiedTrial(failRead = true)
        device.failRestore = true
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(11))
        assertFalse(settings.value.headTracking)
        assertNull(field("hostTrial").get(null))
        device.failDofRead = false
        device.failRestore = false
        finishInitialization()
        val recovery = state.value.viture!!
        assertEquals(2, recovery.interruptedNativeDof)
        Glasses.restoreInterruptedTracking(recovery)
        clock.idle()
        assertEquals(2f, device.nativeDof)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun exhaustedHostReadbackReportsFailureWithoutDiscardingRecovery() {
        startIdentifiedTrial(failRead = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertNotNull(state.value.viture!!.error)
        assertTrue(settings.value.headTracking)
        assertTrue(device.trackingRequests.isEmpty())
        assertNotNull(field("vrNativeDof").get(null))
        device.failDofRead = false
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        firstSdkPose()
        assertTrue(device.trackingEnabled)
        assertNull(field("vrNativeDof").get(null))
        assertNull(state.value.viture!!.error)
    }

    @Test fun lossBeforeFirstPoseRestoresTrackingOrRetainsRecoveryForTheSamePair() {
        startIdentifiedTrial()
        assertTrue(device.trackingEnabled)
        device.failRestore = true
        sdkCallbacks().onLost()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.poseReadFailed)
        assertTrue(device.closed)
        assertNull(field("link").get(null))
        assertTrue(device.controls.any { it == VitureSdk.CONTROL_NATIVE_DOF to 2f })
        assertFalse(settings.value.headTracking)
        reconnect("serial-b")
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun delayedPoseFromAnEarlierPollCannotCommitARestartedTrial() {
        startIdentifiedTrial()
        val first = checkNotNull(device.trackingPoll)
        val sink = field("sink").get(null) as Glasses.PoseSink
        Glasses.clearPoseSink(sink)
        shadowOf(Looper.getMainLooper()).idle()
        Glasses.setPoseSink(sink)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(first !== checkNotNull(device.trackingPoll))
        sdkCallbacks().onPose(floatArrayOf(0f, 0f, 0f, 1f), 100L, first)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(field("vrNativeDof").get(null))
        firstSdkPose()
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun firstValidPoseCommitsOnlyTheCurrentLinksTrial() {
        startIdentifiedTrial()
        firstSdkPose(sdkCallbacks(field("linkGeneration").getLong(null) - 1))
        assertNotNull(field("vrNativeDof").get(null))
        firstSdkPose()
        assertNull(field("vrNativeDof").get(null))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(0f, device.nativeDof)
        assertTrue(settings.value.headTracking)
    }

    @Test fun firstPoseCannotCommitHostTrackingIfTheRestoreRecordSurvives() {
        startIdentifiedTrial()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        failSettingsCommit(context, prefs)
        try {
            firstSdkPose()
            assertFalse(settings.value.headTracking)
            assertFalse(prefs.getBoolean("headTracking", true))
            assertEquals(2f, device.nativeDof)
            assertNotNull(state.value.viture!!.error)
            assertNull(field("hostTrial").get(null))
            assertTrue(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        } finally {
            field("app").set(null, context)
        }
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        firstSdkPose()
        assertTrue(settings.value.headTracking)
        assertEquals(0f, device.nativeDof)
        assertNull(field("vrNativeDof").get(null))
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun silentPoseStreamRollsBackAnAcceptedStart() {
        startIdentifiedTrial()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(2f, device.nativeDof)
        assertFalse(settings.value.headTracking)
        assertNotNull(state.value.viture!!.error)
    }

    @Test fun identifiedHostHandoffWaitsForReadbackBeforeTheFirstPollingAttempt() {
        field("linkDevice").set(null, glasses("serial-a"))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        finishInitialization()
        device.beforeHandoff = { device.failDofRead = true }
        Glasses.setHeadTracking(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertTrue(device.trackingRequests.isEmpty())
        assertEquals(0f, device.nativeDof)
        assertNotNull(field("vrNativeDof").get(null))
        device.failDofRead = false
        clock.idleFor(Duration.ofMillis(350))
        assertTrue(device.trackingEnabled)
        assertEquals(0f, device.nativeDof)
        assertTrue(settings.value.headTracking)
        assertNotNull(field("vrNativeDof").get(null))
        firstSdkPose()
        assertNull(field("vrNativeDof").get(null))
        assertNull(state.value.viture!!.error)
    }

    @Test fun rejectedExplicitHostPollingRestoresTheGlassesAndLeavesTheScreenChoiceUnchanged() {
        field("linkDevice").set(null, glasses("serial-a"))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        device.failStart = true
        settings.value = settings.value.copy(headTracking = false, gameOnGlasses = false)
        state.value = state.value.copy(supportsScreen3dof = true)
        finishInitialization()
        Glasses.set3dof(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.trackingRequests.contains(true))
        assertEquals(2f, device.nativeDof)
        assertTrue(state.value.viture!!.nativeTracking)
        assertNotNull(state.value.viture!!.error)
        assertFalse(settings.value.gameOnGlasses)
        assertFalse(settings.value.headTracking)
        assertFalse(settings.value.screen3dof)
        device.failStart = false
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        assertTrue(device.trackingEnabled)
        assertTrue(settings.value.headTracking)
    }

    @Test fun failedHostCommitDuringSteamVrRestoresNewlyDiscoveredNativeTracking() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        settings.value = settings.value.copy(headTracking = false)
        state.value = state.value.copy(vrActive = true, viture = state.value.viture!!.copy(nativeDof = null))
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        device.beforeHandoff = { failSettingsCommit(context, prefs) }
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.vrActive)
        assertNotNull(state.value.viture!!.error)
        assertEquals(2f, device.nativeDof)
        assertFalse(settings.value.headTracking)
        field("app").set(null, context)
        finishInitialization()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f, VitureSdk.CONTROL_NATIVE_DOF to 2f), device.controls)
        assertTrue(state.value.viture!!.nativeTracking)
    }

    @Test fun failedHostChoiceRestoresTheLiveModeInsteadOfTheLastNotification() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 1f
        finishInitialization()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        device.nativeDof = 2f
        device.beforeHandoff = { failSettingsCommit(context, prefs) }
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertTrue(state.value.viture!!.nativeTracking)
        assertFalse(settings.value.headTracking)
        assertNotNull(state.value.viture!!.error)
        field("app").set(null, context)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun choosingHostTrackingCannotOverwriteAnUnreadableModeOnAnIdentifiedPair() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        device.failDofRead = true
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertEquals(2f, device.nativeDof)
        assertNotNull(state.value.viture!!.error)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun failedHostCommitKeepsTheSavedPreferenceAndRetriesARejectedRollback() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        field("linkDevice").set(null, glasses("serial-a"))
        settings.value = settings.value.copy(headTracking = true)
        device.nativeDof = 2f
        finishInitialization()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertFalse(settings.value.headTracking)
        assertTrue(prefs.getBoolean("headTracking", false))
        device.failRestore = true
        device.beforeHandoff = { failSettingsCommit(context, prefs) }
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        assertTrue(settings.value.headTracking)
        assertTrue(prefs.getBoolean("headTracking", false))
        assertTrue(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        assertNotNull(state.value.viture!!.error)
        field("app").set(null, context)
        device.failRestore = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(2f, device.nativeDof)
        assertFalse(settings.value.headTracking)
        assertTrue(prefs.getBoolean("headTracking", false))
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun failedHostCommitRetainsRollbackWhenTheRetryCannotReadDof() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        device.failRestore = true
        device.beforeHandoff = { failSettingsCommit(context, prefs) }
        Glasses.setHeadTracking(true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        field("app").set(null, context)
        assertEquals(0f, device.nativeDof)
        device.failRestore = false
        device.failDofRead = true
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun failedRestoreDeletionRejectsExplicitTrackingChoicesUntilRetry() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        settings.value = settings.value.copy(headTracking = false)
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        failSettingsCommit(context, prefs)
        device.controls.clear()
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 1f)
        Glasses.setVitureNativeMode(false)
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        state.value = state.value.copy(supportsScreen3dof = true)
        Glasses.set3dof(true)
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertFalse(settings.value.headTracking)
        assertNotNull(state.value.viture!!.error)
        assertNotNull(field("vrNativeDof").get(null))
        assertTrue(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        assertFalse(prefs.getBoolean("headTracking", true))
        assertFalse(settings.value.screen3dof)
        field("app").set(null, context)
        Glasses.set3dof(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(settings.value.screen3dof)
        assertTrue(prefs.getBoolean("headTracking", false))
        assertEquals(GlassesSettings.PICTURE_SCREEN, prefs.getInt("picture3d", -1))
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun queuedAndStaleTrackingTogglesCannotDisableNativeTrackingOnAReplacement() {
        settings.value = settings.value.copy(headTracking = false)
        finishInitialization()
        val displayed = state.value.linkGeneration
        Glasses.setHeadTracking(true)
        Glasses.set3dof(true)
        reconnect("serial-b")
        device.nativeDof = 2f
        state.value = state.value.copy(supportsScreen3dof = true, viture = state.value.viture!!.copy(nativeDof = 2))
        assertNotEquals(displayed, state.value.linkGeneration)
        Glasses.setHeadTracking(true, displayed)
        Glasses.set3dof(true, displayed)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertEquals(2f, device.nativeDof)
        assertFalse(settings.value.headTracking)
        assertFalse(settings.value.screen3dof)
        Glasses.set3dof(true, state.value.linkGeneration)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        assertTrue(settings.value.screen3dof)
    }

    @Test fun queuedPanelWritesCannotReachReplacementGlasses() {
        finishInitialization()
        val panel = com.droiddeck.launcher.ui.VitureDeviceActions(state.value.viture!!.linkGeneration)
        panel.nativeMode(false)
        panel.control(VitureSdk.CONTROL_NATIVE_DOF, 1f, 0)
        reconnect("serial-b")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertEquals(1, state.value.viture!!.nativeMode)
        assertEquals(0, state.value.viture!!.nativeDof)
    }

    @Test fun stalePanelOffCannotCancelTheNewLinksPendingRestore() {
        finishInitialization()
        val panel = com.droiddeck.launcher.ui.VitureDeviceActions(state.value.viture!!.linkGeneration)
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        val pending = checkNotNull(field("vrNativeDof").get(null))
        panel.control(VitureSdk.CONTROL_NATIVE_DOF, 0f, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(pending, field("vrNativeDof").get(null))
        device.failRestore = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
    }

    @Test fun explicitOffCancelsSuspendedTrackingWithoutAnotherUsbWrite() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        device.controls.clear()
        device.failHandoff = true
        device.failRestore = false
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertNull(state.value.viture!!.error)
        assertNull(field("vrNativeDof").get(null))
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun explicitOffKeepsTheRestoreWhenReadbackCannotConfirmSuspension() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        device.controls.clear()
        device.failDofRead = true
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertNotNull(state.value.viture!!.error)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun rejectedOffKeepsTheScheduledRestoreRetry() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        device.nativeDof = 1f
        device.failHandoff = true
        device.failRestore = false
        device.controls.clear()
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(state.value.viture!!.error)
        device.nativeDof = 0f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f, VitureSdk.CONTROL_NATIVE_DOF to 2f), device.controls)
        assertEquals(2f, device.nativeDof)
    }

    @Test fun unidentifiedPairAcceptsHostTrackingWithoutTakingAnotherPairsRestore() {
        reconnectAfterRejectedRestore("serial-a", null)
        settings.value = settings.value.copy(headTracking = false)
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(state.value.viture!!.error)
        assertTrue(settings.value.headTracking)
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun unidentifiedOffOnlyRetiresTheRestoreIfTheSameLinkProvesItsSerial() {
        reconnectAfterRejectedRestore("serial-a", null)
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(state.value.viture!!.error)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 0f), device.controls)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertTrue(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        field("linkDevice").set(null, glasses("serial-a"))
        finishInitialization()
        assertTrue(prefs.all.keys.none { it.startsWith("nativeRestore.") })
        assertEquals(0f, device.nativeDof)
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun lateSerialOnAnotherPairDoesNotCancelTheOriginalRestore() {
        reconnectAfterRejectedRestore("serial-a", null)
        device.nativeDof = 1f
        finishInitialization()
        Glasses.setPoseSink(Glasses.PoseSink { _, _, _, _, _ -> })
        Glasses.setHeadTracking(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        field("linkDevice").set(null, glasses("serial-b"))
        finishInitialization()
        assertEquals(0f, device.nativeDof)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun sdkModeRestoredByPausingTrackingWinsOverTheOlderVrRestore() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        device.controls.clear()
        device.trackingEnabled = true
        device.dofOnPause = 1f
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1f, device.nativeDof)
        assertEquals(1, state.value.viture!!.nativeDof)
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun verifiedModeSurvivesAFailedSecondDofReadWithAHostPoseConsumer() {
        field("linkDevice").set(null, glasses("serial-a"))
        rejectTrackingRestore()
        assertNotNull(state.value.viture!!.error)
        settings.value = settings.value.copy(headTracking = true)
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        device.dofOnPause = 1f
        device.failAfterNextDof = true
        device.controls.clear()
        device.trackingRequests.clear()
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.failDofRead)
        assertEquals(1, state.value.viture!!.nativeDof)
        assertNull(state.value.viture!!.error)
        assertFalse(state.value.viture!!.busy)
        assertFalse(device.trackingEnabled)
        assertEquals(listOf(false), device.trackingRequests)
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun unknownModeAfterPauseCannotRestartHostPollingFromCachedOff() {
        field("linkDevice").set(null, glasses("serial-a"))
        rejectTrackingRestore()
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        device.dofOnPause = 1f
        device.failDofRead = true
        device.controls.clear()
        device.trackingRequests.clear()
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertNotNull(state.value.viture!!.error)
        assertNotNull(field("vrNativeDof").get(null))
        assertEquals(listOf(false), device.trackingRequests)
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, state.value.viture!!.nativeDof)
        assertEquals(listOf(false), device.trackingRequests)
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun failedControlWaitsForConfirmedOffBeforeResumingPolling() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        device.failRestore = true
        device.failDofRead = true
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 2f)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertEquals(listOf(false), device.trackingRequests)
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(0, state.value.viture!!.nativeDof)
        assertEquals(listOf(false, true), device.trackingRequests)
        assertEquals(2, device.stateReads)
    }

    @Test fun failedPauseWithUnknownDofStopsAfterTwoReadbackRetries() {
        prepareFailedPause()
        device.failDofRead = true
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 2f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(3, device.stateReads)
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertEquals(listOf(false), device.trackingRequests)
    }

    @Test fun rejectedChoiceCannotSwitchOffTrackingRestoredByTheSdk() {
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.trackingEnabled = true
        device.dofOnPause = 1f
        device.failRestore = true
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 2f)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DOF to 2f), device.controls)
        assertEquals(listOf(false), device.trackingRequests)
        assertEquals(1, state.value.viture!!.nativeDof)
        assertNotNull(state.value.viture!!.error)
        assertFalse(state.value.viture!!.busy)
    }

    @Test fun unavailableDofDefersRestoreUntilANewerModeCanBeVerified() {
        field("linkDevice").set(null, glasses("serial-a"))
        rejectTrackingRestore()
        device.controls.clear()
        device.failDofRead = true
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertNotNull(field("vrNativeDof").get(null))
        assertNotNull(state.value.viture!!.error)
        device.nativeDof = 1f
        device.failDofRead = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertEquals(1, state.value.viture!!.nativeDof)
        assertNull(state.value.viture!!.error)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun interruptedOffOffersManualRecoveryOnlyForTheSameGlasses() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertTrue(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        device.nativeDof = 1f
        var atWrite = emptyMap<String, Int>()
        device.beforeHandoff = {
            atWrite = prefs.all.filterKeys { it.startsWith("nativeRestore.") }.mapValues { it.value as Int }
        }
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(-2), atWrite.values.toList())
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
        val editor = prefs.edit()
        atWrite.forEach { (key, value) -> editor.putInt(key, value) }
        editor.commit()
        reconnect("serial-b")
        assertNull(state.value.viture!!.interruptedNativeDof)
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
        assertEquals(0f, device.nativeDof)
        val recovery = state.value.viture!!
        assertEquals(2, recovery.interruptedNativeDof)
        reconnect("serial-b")
        Glasses.restoreInterruptedTracking(recovery)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        Glasses.restoreInterruptedTracking(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertNull(state.value.viture!!.interruptedNativeDof)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun rejectedOffRestoresThePreviousObligationAcrossRestart() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        field("vrNativeDof").set(null, null)
        device.nativeDof = 1f
        device.failHandoff = true
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(state.value.viture!!.error)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun interruptedTrackingReplacementKeepsThePreviousModeRecoverable() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        val stage = Glasses::class.java.getDeclaredMethod("stageNativeChoice").apply { isAccessible = true }
        assertEquals(true, stage.invoke(Glasses))
        field("vrNativeDof").set(null, null)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun bypassRejectionWithoutDofReadbackKeepsTheDiskOnlyRestore() {
        field("linkDevice").set(null, glasses("serial-a"))
        rejectTrackingRestore()
        field("vrNativeDof").set(null, null)
        device.failDofRead = true
        device.failBypass = true
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = null))
        Glasses.setVitureNativeMode(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(state.value.viture!!.error)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun rejectedNativeChoiceRetainsPriorTrackingRestoreAcrossReconnect() {
        reconnectAfterRejectedRestore("serial-a", "serial-a", refuse = true)
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 1f)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(state.value.viture!!.error)
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun interruptedVrRestoresOnlyTheOriginalGlassesAfterProcessRestart() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        field("vrNativeDof").set(null, null)
        state.value = state.value.copy(vrActive = false)
        reconnect("serial-b")
        assertTrue(device.controls.isEmpty())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
        reconnect("serial-a")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun reconnectRestoresPendingTrackingForTheSameSerial() {
        reconnectAfterRejectedRestore("serial-a", "serial-a")
        assertEquals(2f, device.nativeDof)
    }

    @Test fun reusedUsbPathDoesNotRestoreTrackingToAnotherPair() {
        reconnectAfterRejectedRestore("serial-a", "serial-b")
        assertTrue(device.controls.isEmpty())
    }

    @Test fun steamVrRestoresTheLiveModeEvenIfTheChangeNotificationIsStillQueued() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 1))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
    }

    @Test fun steamVrSavesTheModeRestoredWhenPollingStops() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDof = 2f
        device.trackingEnabled = true
        device.dofOnPause = 1f
        state.value = state.value.copy(tracking = true, viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        device.dofOnPause = null
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1f, device.nativeDof)
    }

    @Test fun failedSdkRestoreAfterImuCloseKeepsTheSavedModeUntilRecovery() {
        field("linkDevice").set(null, glasses("serial-a"))
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        device.nativeDof = 2f
        finishInitialization()
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        device.trackingEnabled = true
        device.dofOnPause = 1f
        device.failPauseRestore = true
        device.failRestore = true
        device.trackingRequests.clear()
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(false), device.trackingRequests)
        assertFalse(device.trackingEnabled)
        assertEquals(0f, device.nativeDof)
        assertEquals(2, prefs.all.filterKeys { it.startsWith("nativeRestore.") }.values.single())
        reconnect("serial-a")
        assertEquals(2f, device.nativeDof)
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun failedSdkRestoreOnPauseWithoutASnapshotDoesNotInventANativeMode() {
        field("linkDevice").set(null, glasses("serial-a"))
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        device.trackingEnabled = true
        device.dofOnPause = 1f
        device.failPauseRestore = true
        state.value = state.value.copy(tracking = true, viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(false), device.trackingRequests)
        assertEquals(0f, device.nativeDof)
        assertTrue(device.controls.isEmpty())
        assertFalse(prefs.all.keys.any { it.startsWith("nativeRestore.") })
    }

    @Test fun unreadableOrAlreadyOffModeIsNeverReplacedFromTheCache() {
        field("linkDevice").set(null, glasses("serial-a"))
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        device.failDofRead = true
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(state.value.viture!!.error)
        assertNull(field("vrNativeDof").get(null))
        device.failDofRead = false
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun steamVrLeavesNativeTrackingOnUntilThePairCanBeIdentified() {
        field("linkDevice").set(null, glasses(null))
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
        device.nativeDof = 2f
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeDof = 2))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
        assertTrue(device.controls.isEmpty())
        assertFalse(state.value.tracking)
        assertNotNull(state.value.viture!!.error)
        assertNull(field("vrNativeDof").get(null))
        field("linkDevice").set(null, glasses("serial-a"))
        Glasses.setVrActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0f, device.nativeDof)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2f, device.nativeDof)
    }

    @Test fun noSerialDoesNotTransferTrackingAfterReconnect() {
        reconnectAfterRejectedRestore("serial-a", null)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun unchangedDofNotificationDoesNotCancelSteamVrTrackingRestore() {
        rejectTrackingRestore()
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(4, 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(2, state.value.viture!!.nativeDof)
    }

    @Test fun recoveryNotificationThatStillReportsOffKeepsTheRestoreRetry() {
        rejectTrackingRestore()
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeModePending = true, nativeDof = null))
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(4, 0)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2f, device.nativeDof)
        assertNull(field("vrNativeDof").get(null))
    }

    @Test fun repeatedSteamVrStopRetriesRejectedNativeTrackingUntilAccepted() {
        rejectTrackingRestore()
        repeat(2) {
            Glasses.setVrActive(false)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(2, device.controls.count { it == VitureSdk.CONTROL_NATIVE_DOF to 2f })
        assertEquals(2, state.value.viture!!.nativeDof)
        assertNull(state.value.viture!!.error)
    }

    @Test fun explicitNativeTrackingChoiceSupersedesRejectedRestore() {
        rejectTrackingRestore()
        Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 1f)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, state.value.viture!!.nativeDof)
    }

    @Test fun explicitHostTrackingChoiceSupersedesRejectedRestore() {
        rejectTrackingRestore()
        Glasses.setHeadTracking(true)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, state.value.viture!!.nativeDof)
        assertTrue(settings.value.headTracking)
    }

    @Test fun failedDisplayRollbackUsesReadbackAndWarnsAboutUncertainTracking() {
        device.nativeDisplay = 0x36
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        Glasses.setVitureDisplayMode(0x36)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0x36, state.value.viture!!.displayMode)
        assertTrue(state.value.viture!!.displaySelected)
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.viture_display_confirmed_tracking_failed),
            state.value.viture!!.error)
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x34)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(state.value.viture!!.displayMode)
        assertNotNull(state.value.viture!!.error)
    }

    private fun ultrawideOutput() {
        state.value = state.value.copy(width = 3840, height = 1080,
            viture = state.value.viture!!.copy(displayMode = 0x3d))
    }

    @Test fun acceptedDisplayWaitsForReadbackBeforeTreatingWideOutputAsStereo() {
        attachGlasses()
        ultrawideOutput()
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x37)
        shadowOf(Looper.getMainLooper()).idle()
        state.value = state.value.copy(width = 3840)
        assertNull(state.value.viture!!.displayMode)
        assertFalse(state.value.sbs)
        device.nativeDisplay = 0x37
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(state.value.sbs)
        assertEquals(0x37, state.value.viture!!.displayMode)
        assertNull(state.value.viture!!.error)
        assertEquals(1, device.controls.size)
    }

    @Test fun acceptedDisplayReadbackRetriesAreBounded() {
        attachGlasses()
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x37)
        shadowOf(Looper.getMainLooper()).idle()
        val initial = device.stateReads
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(initial + 2, device.stateReads)
        assertNull(state.value.viture!!.displayMode)
        assertFalse(state.value.sbs)
    }

    @Test fun acceptedStereoSwitchUpdatesLayoutWithoutAWidthChange() {
        ultrawideOutput()
        Glasses.set3d(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0x37, state.value.viture!!.displayMode)
        assertTrue(state.value.sbs)
        Glasses.set3d(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.sbs)
    }

    private fun startStereoBeforeNativeModeIsKnown() {
        field("linkDevice").set(null, glasses("serial-a"))
        prepareUnknownNativeMode()
        state.value = state.value.copy(height = 1080)
        finishInitialization()
        Glasses.setVrActive(true, auto3d = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertNotNull(field("vrDisplayRequest").get(null))
    }

    @Test fun automaticStereoWaitsForNativeModeAndWritesOnce() {
        startStereoBeforeNativeModeIsKnown()
        device.nativeMode = 1f
        device.nativeDisplay = 0x33
        Glasses.setVrActive(true, auto3d = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x37.toFloat()), device.controls)
        assertNull(field("vrDisplayRequest").get(null))
    }

    @Test fun automaticStereoReadsNativeModeAfterInitializationRetriesEnd() {
        startStereoBeforeNativeModeIsKnown()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(3))
        val reads = device.stateReads
        assertTrue(device.controls.isEmpty())
        device.nativeMode = 1f
        device.nativeDisplay = 0x33
        clock.idleFor(Duration.ofSeconds(3))
        assertTrue(device.stateReads > reads)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x37.toFloat()), device.controls)
        assertNull(field("vrDisplayRequest").get(null))
    }

    @Test fun automaticStereoStopsReadingAtTheRequestDeadline() {
        startStereoBeforeNativeModeIsKnown()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(21))
        val reads = device.stateReads
        assertNull(field("vrDisplayRequest").get(null))
        device.nativeMode = 1f
        clock.idleFor(Duration.ofSeconds(3))
        assertEquals(reads, device.stateReads)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun automaticStereoWaitingForNativeModeCannotFollowAReplacement() {
        startStereoBeforeNativeModeIsKnown()
        reopenWithDisplay("serial-b", 0x33)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrDisplayRequest").get(null))
    }

    @Test fun leavingVrCancelsStereoWhileNativeModeIsUnknown() {
        startStereoBeforeNativeModeIsKnown()
        Glasses.setVrActive(false)
        device.nativeMode = 1f
        device.nativeDisplay = 0x33
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrDisplayRequest").get(null))
    }

    @Test fun timeoutAndNewRunningReportRearmStereoOnTheGlassesHandler() {
        field("linkDevice").set(null, glasses("serial-a"))
        ultrawideOutput()
        Glasses.setVrActive(true, auto3d = true)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertTrue(state.value.sbs)
        Glasses.steamVrUnavailable(100) { false }
        Glasses.steamVrUnavailable(30_100) { false }
        clock.idle()
        assertFalse(state.value.vrActive)
        assertFalse(state.value.sbs)
        Glasses.setVrActive(true, auto3d = true)
        Glasses.setVrActive(true, auto3d = true)
        clock.idle()
        assertTrue(state.value.sbs)
        assertEquals(listOf(0x37, 0x33, 0x37), device.controls.map { it.second.toInt() })
    }

    private fun startConfirmedVrStereo() {
        ultrawideOutput()
        Glasses.setVrActive(true)
        Glasses.set3dForVr(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x37.toFloat()), device.controls)
        assertTrue(state.value.sbs)
    }

    @Test fun confirmedStereoDoesNotRestoreFlatToAnUnidentifiedReplacement() {
        field("linkDevice").set(null, glasses("serial-a"))
        startConfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertTrue(device.controls.isEmpty())
        field("linkDevice").set(null, glasses("serial-b"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertFalse((field("modeState").get(null) as GlassesModeState).restorePending)
    }

    @Test fun confirmedStereoRestoresOnceWhenOriginalSdkIdentityReturns() {
        field("linkDevice").set(null, glasses(null))
        device.displayIdentity = "sdk-a"
        startConfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertTrue(device.controls.isEmpty())
        device.displayIdentity = "sdk-a"
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    private fun startUnconfirmedVrStereo() {
        if (field("linkDevice").get(null) == null) field("linkDevice").set(null, glasses("serial-a"))
        ultrawideOutput()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVrActive(true)
        Glasses.set3dForVr(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x37.toFloat()), device.controls)
        assertNull(state.value.viture!!.displayMode)
        device.displayResult = 0
        device.nativeDisplay = 0x37
    }

    @Test fun delayedVrStereoConfirmationRestoresFlatModeExactlyOnce() {
        startUnconfirmedVrStereo()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(state.value.sbs)
        finishInitialization()
        assertFalse(state.value.switching3d)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37, 0x33), device.controls.map { it.second.toInt() })
        assertFalse(state.value.sbs)
    }

    @Test fun rejectedDisplaySelectionKeepsAutomaticStereoRestore() {
        startUnconfirmedVrStereo()
        device.displayResult = -7
        Glasses.setVitureDisplayMode(0x33)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.sbs)
        assertNotNull(state.value.viture!!.error)
        device.displayResult = 0
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37, 0x33, 0x33), device.controls.map { it.second.toInt() })
        assertFalse(state.value.sbs)
    }

    @Test fun rejectedManualToggleKeepsAutomaticStereoRestore() {
        startUnconfirmedVrStereo()
        device.displayResult = -7
        Glasses.set3d(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(state.value.sbs)
        device.displayResult = 0
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.sbs)
    }

    @Test fun vrStopWaitsForManualSelectionBeforeRestoringFlatMode() {
        startUnconfirmedVrStereo()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x3d)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idle()
        device.nativeDisplay = 0x3d
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        assertTrue(state.value.viture!!.ultrawide)
        assertTrue(state.value.viture!!.displaySelected)
        assertFalse((field("modeState").get(null) as GlassesModeState).restorePending)
    }

    @Test fun failedManualChoiceResumesTheDeferredVrRestore() {
        startUnconfirmedVrStereo()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x3d)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        device.displayResult = 0
        device.nativeDisplay = 0x37
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
        assertFalse(state.value.sbs)
    }

    @Test fun unreadableManualSelectionWaitsForEvidenceAndCanBeRetried() {
        stopWithUnconfirmedManualChoice()
        device.displayResult = 0
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        assertTrue(state.value.displayVerificationPending)
        device.nativeDisplay = 0x37
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
        assertFalse(state.value.sbs)
        assertFalse(state.value.displayVerificationPending)
        assertNull(field("pendingDisplay").get(null))
    }

    @Test fun delayedReadbackDefersTheFlatRestoreUntilTheRestartedVrSessionExits() {
        stopWithUnconfirmedManualChoice()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.displayVerificationPending)
        Glasses.setVrActive(true)
        Glasses.set3dForVr(true)
        main.idle()
        device.displayResult = 0
        device.nativeDisplay = 0x37
        main.idleFor(Duration.ofSeconds(2))
        assertTrue(state.value.vrActive)
        assertTrue(state.value.sbs)
        assertFalse(state.value.displayVerificationPending)
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
        assertFalse(state.value.sbs)
    }

    @Test fun aQueuedRunningUpdateSupersedesAnAlreadyPostedRestoreBeforeTheHandlerProcessesIt() {
        stopWithUnconfirmedManualChoice()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(8))
        assertTrue(state.value.displayVerificationPending)
        device.displayResult = 0
        device.nativeDisplay = 0x37
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        main.runOneTask()
        assertFalse(state.value.displayVerificationPending)
        assertTrue((field("modeState").get(null) as GlassesModeState).restorePending)
        Glasses.setVrActive(true)
        assertFalse(state.value.vrActive)
        main.idle()
        assertTrue(state.value.vrActive)
        assertTrue(state.value.sbs)
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        main.idle()
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun aPreparedStartDefersTheOldRestoreBeforeRunningReachesTheUi() {
        stopWithUnconfirmedManualChoice()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(8))
        var prepared = false
        Glasses.prepareSteamVrStart { prepared = true }
        main.idle()
        assertTrue(prepared)
        device.displayResult = 0
        device.nativeDisplay = 0x37
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        Glasses.setVrActive(false)
        main.idle()
        assertTrue(state.value.sbs)
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        Glasses.setVrActive(true)
        main.idle()
        assertTrue(state.value.sbs)
        Glasses.setVrActive(false)
        main.idle()
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
    }

    private fun acknowledgeStartWithDeferredRestore() {
        stopWithUnconfirmedManualChoice()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(8))
        Glasses.prepareSteamVrStart {}
        device.displayResult = 0
        device.nativeDisplay = 0x37
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        Glasses.steamVrStartReturned()
        main.idle()
        assertTrue(state.value.sbs)
        assertFalse(state.value.displayVerificationPending)
    }

    @Test fun acknowledgedStartStuckAtReadyReleasesTheRestoreAfterTheGracePeriod() {
        acknowledgeStartWithDeferredRestore()
        val main = shadowOf(Looper.getMainLooper())
        repeat(29) {
            Glasses.setVrActive(false)
            main.idleFor(Duration.ofSeconds(1))
        }
        assertTrue(state.value.sbs)
        main.idleFor(Duration.ofSeconds(1))
        assertFalse(state.value.sbs)
        main.idleFor(Duration.ofSeconds(90))
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun unavailableStatusCannotKeepTheRestoreBlockedOrExpireANewerLaunch() {
        acknowledgeStartWithDeferredRestore()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(20))
        Glasses.prepareSteamVrStart {}
        Glasses.steamVrStartReturned()
        main.idleFor(Duration.ofSeconds(20))
        assertTrue(state.value.sbs)
        main.idleFor(Duration.ofSeconds(10))
        assertFalse(state.value.sbs)
        assertFalse((field("steamVrSpatialGate").get(null) as SteamVrSpatialGate).waiting)
    }

    @Test fun runningCancelsTheStartupTimeoutUntilTheNewSessionStops() {
        acknowledgeStartWithDeferredRestore()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(29))
        Glasses.setVrActive(true)
        main.idleFor(Duration.ofSeconds(90))
        assertTrue(state.value.sbs)
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        Glasses.setVrActive(false)
        main.idle()
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun cancellingAPreparedStartResumesTheDeferredFlatWriteOnce() {
        stopWithUnconfirmedManualChoice()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(8))
        Glasses.prepareSteamVrStart()
        device.displayResult = 0
        device.nativeDisplay = 0x37
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        main.idle()
        assertTrue(state.value.sbs)
        assertFalse(state.value.displayVerificationPending)
        Glasses.cancelSteamVrStart()
        Glasses.cancelSteamVrStart()
        main.idle()
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
        assertFalse(state.value.sbs)
    }

    @Test fun runningWhileTheRestoreWaitsForThePoseLockCancelsTheWrite() = cancelPendingRestore(false)

    @Test fun runningAfterTheDisplayCheckStillCancelsTheNativeWrite() = cancelPendingRestore(true)

    private fun cancelPendingRestore(atControl: Boolean) {
        stopWithUnconfirmedManualChoice()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(8))
        device.displayResult = 0
        device.nativeDisplay = 0x37
        if (atControl) device.beforeControlLock = { Glasses.setVrActive(true) }
        else device.beforeDisplayLock = {
            device.beforeDisplayLock = null
            Glasses.setVrActive(true)
        }
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        main.idle()
        assertTrue(state.value.vrActive)
        assertTrue(state.value.sbs)
        assertTrue((field("modeState").get(null) as GlassesModeState).restorePending)
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        Glasses.setVrActive(false)
        main.idle()
        assertEquals(listOf(0x37, 0x3d, 0x33), device.controls.map { it.second.toInt() })
    }

    private fun stopAfterManualReadbacksExpire(display: Int) {
        startUnconfirmedVrStereo()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(2, device.controls.size)
        device.displayResult = 0
        device.nativeDisplay = display
        settings.value = settings.value.copy(resolutionVr = "1920x1200", resolution2d = "1920x1080")
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun lateStopWaitsForReadbackBeforeOverwritingAnAppliedChoice() {
        stopAfterManualReadbacksExpire(-7)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertTrue(state.value.displayVerificationPending)
        device.nativeDisplay = 0x3d
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        assertTrue(state.value.viture!!.displaySelected)
        assertFalse(state.value.displayVerificationPending)
    }

    @Test fun lateStopPreservesANewlyConfirmedManualChoice() {
        stopAfterManualReadbacksExpire(0x3d)
        assertEquals(listOf(0x37, 0x3d), device.controls.map { it.second.toInt() })
        assertTrue(state.value.viture!!.displaySelected)
    }

    private fun reopenWithDisplay(serial: String?, display: Int, sdkIdentity: String? = null) {
        Glasses::class.java.getDeclaredMethod("closeLink").apply { isAccessible = true }.invoke(Glasses)
        device = RecordingDevice().apply { nativeDisplay = display; displayIdentity = sdkIdentity }
        field("linkDevice").set(null, glasses(serial))
        field("link").set(null, device)
        val owners = Glasses::class.java.getDeclaredMethod("returningDisplayOwners").apply { isAccessible = true }
        Glasses::class.java.getDeclaredMethod("resumeDisplayChoice", owners.returnType)
            .apply { isAccessible = true }.invoke(Glasses, owners.invoke(Glasses))
        state.value = state.value.copy(connected = true)
        finishInitialization()
    }

    private fun stopWithUnconfirmedManualChoice() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x3d)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun stopWithDifferentIdentitySources() {
        field("linkDevice").set(null, glasses(null))
        device.displayIdentity = "sdk-a"
        startUnconfirmedVrStereo()
        field("linkDevice").set(null, glasses("serial-a"))
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x3d)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun verifiedReopenRestoresOnlyAfterRetryConfirmsStereo() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay("serial-a", -7)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertTrue(state.value.displayVerificationPending)
        assertTrue(device.controls.isEmpty())
        device.nativeDisplay = 0x37
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.displayVerificationPending)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertNull(field("pendingDisplay").get(null))
    }

    @Test fun delayedOwnerVerificationRestartsManualReadbacks() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, -7)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(device.controls.isEmpty())
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(device.controls.isEmpty())
        device.nativeDisplay = 0x37
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun verifiedReopenAcceptsLateConfirmationBeforeRestoring() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay("serial-a", -7)
        device.nativeDisplay = 0x3d
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(device.controls.isEmpty())
        assertTrue(state.value.viture!!.displaySelected)
        assertFalse((field("modeState").get(null) as GlassesModeState).restorePending)
    }

    @Test fun mixedIdentitySourcesPreserveRestoreWhenManualWriteDidNotApply() {
        stopWithDifferentIdentitySources()
        reopenWithDisplay("serial-a", 0x37, "sdk-a")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun missingManualSerialCannotCancelVerifiedVrRestoreWhenChoiceDidNotApply() {
        stopWithDifferentIdentitySources()
        reopenWithDisplay(null, 0x37, "sdk-a")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(device.controls.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(19))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertFalse(state.value.sbs)
    }

    private fun assertNoRestoreAfterManualIdentityTimeout(display: Int, identity: String) {
        stopWithDifferentIdentitySources()
        reopenWithDisplay(null, display, identity)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertTrue(device.controls.isEmpty())
    }

    @Test fun missingManualSerialPreservesAnAppliedChoice() = assertNoRestoreAfterManualIdentityTimeout(0x3d, "sdk-a")

    @Test fun missingManualSerialDoesNotAuthorizeAnotherPair() = assertNoRestoreAfterManualIdentityTimeout(0x37, "sdk-b")

    @Test fun missingManualSerialRequiresDisplayReadback() = assertNoRestoreAfterManualIdentityTimeout(-7, "sdk-a")

    @Test fun deferredRestoreRetriesFreshReadsAndIgnoresCachedStereo() {
        assertNoRestoreAfterManualIdentityTimeout(-7, "sdk-a")
        state.value = state.value.copy(viture = state.value.viture!!.copy(nativeMode = 1, displayMode = 0x37))
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeMode = -7f
        device.nativeDisplay = 0x3d
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100))
        assertEquals(0x37, state.value.viture!!.displayMode)
        assertTrue(device.controls.isEmpty())
        assertNotNull(field("pendingDisplay").get(null))
        device.nativeMode = 1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(state.value.viture!!.displaySelected)
        assertTrue(device.controls.isEmpty())
        assertNull(field("pendingDisplay").get(null))
    }

    @Test fun deferredRestoreSurvivesAnotherUnverifiedReopenUntilLateOwnerAndDisplayRead() {
        assertNoRestoreAfterManualIdentityTimeout(-7, "sdk-a")
        reopenWithDisplay(null, 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertTrue(device.controls.isEmpty())
        assertNotNull(field("pendingDisplay").get(null))
        device.displayIdentity = "sdk-a"
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun deferredRestoreStopsPollingAfterBoundedReadbacks() {
        assertNoRestoreAfterManualIdentityTimeout(-7, "sdk-a")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        val reads = device.stateReads
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(reads, device.stateReads)
        assertTrue(device.controls.isEmpty())
    }

    private fun readAfterManualIdentityTimeout(display: Int, identity: String = "sdk-a") {
        assertNoRestoreAfterManualIdentityTimeout(-7, "sdk-a")
        field("linkDevice").set(null, glasses("serial-a"))
        device.displayIdentity = identity
        device.nativeDisplay = display
        Glasses.setVitureControl(VitureSdk.CONTROL_FILM, 0.5f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
    }

    @Test fun verifiedRestoreSurvivesMissingManualSerialAndDisplayUntilLaterReadback() {
        readAfterManualIdentityTimeout(0x37)
        assertEquals(listOf(VitureSdk.CONTROL_FILM to 0.5f, VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertNull(field("pendingDisplay").get(null))
    }

    @Test fun lateManualConfirmationCancelsVerifiedRestore() {
        readAfterManualIdentityTimeout(0x3d)
        assertEquals(listOf(VitureSdk.CONTROL_FILM to 0.5f), device.controls)
        assertTrue(state.value.viture!!.displaySelected)
    }

    @Test fun lateReadbackCannotRestoreOnAnotherSdkOwner() {
        readAfterManualIdentityTimeout(0x37, "sdk-b")
        assertEquals(listOf(VitureSdk.CONTROL_FILM to 0.5f), device.controls)
    }

    @Test fun mixedIdentitySourcesWaitForBothBeforeAcceptingManualChoice() {
        stopWithDifferentIdentitySources()
        reopenWithDisplay("serial-a", 0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertNotNull(field("pendingDisplay").get(null))
        device.displayIdentity = "sdk-a"
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.viture!!.displaySelected)
        assertTrue(device.controls.isEmpty())
        assertFalse((field("modeState").get(null) as GlassesModeState).restorePending)
    }

    @Test fun reconnectRestoresFlatIfManualChoiceDidNotApply() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay("serial-a", 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun missingSerialDefersTheRestoreUntilTheOriginalPairIsIdentified() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(device.controls.isEmpty())
        assertNotNull(field("pendingDisplay").get(null))
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun unreadableSerialKeepsManualEvidenceWithoutChangingTheReplacementDisplay() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, 0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertNotNull(field("pendingDisplay").get(null))
        assertFalse(state.value.viture!!.displaySelected)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(19))
        assertTrue(state.value.displayVerificationPending)
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.viture_display_identity_unknown),
            state.value.viture!!.error)
        assertTrue(device.controls.isEmpty())
        assertFalse((field("modeState").get(null) as GlassesModeState).restorePending)
    }

    private fun expireVrRestoreOnReconnectedPair() {
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        assertTrue(state.value.sbs)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(23))
        assertTrue(state.value.displayVerificationPending)
    }

    @Test fun expiredVrRestoreWaitsForMatchingSerialAndRetriesOnlyOnce() {
        expireVrRestoreOnReconnectedPair()
        val modes = field("modeState").get(null) as GlassesModeState
        assertTrue(modes.verifyingVrDisplay)
        assertFalse(modes.restorePending)
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        field("linkDevice").set(null, glasses("serial-a"))
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertFalse(state.value.displayVerificationPending)
        assertFalse(modes.restorePending)
    }

    @Test fun expiredVrRestoreNeverWritesToAPairWithADifferentSerial() {
        expireVrRestoreOnReconnectedPair()
        field("linkDevice").set(null, glasses("serial-b"))
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertFalse(state.value.displayVerificationPending)
    }

    @Test fun vrStopWaitsForSerialEvenWithoutAManualDisplayChoice() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(device.controls.isEmpty())
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun freshManualReadbackWinsWhileTheInheritedOwnerIsUnknown() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, 0x37)
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x33)
        shadowOf(Looper.getMainLooper()).idle()
        device.nativeDisplay = 0x33
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertTrue(state.value.viture!!.displaySelected)
        assertEquals(0x33, state.value.viture!!.displayMode)
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.viture_display_confirmed_tracking_failed),
            state.value.viture!!.error)
        assertNull((field("modeState").get(null) as GlassesModeState).identityDeadline)
        assertEquals(1, device.controls.size)
    }

    @Test fun mismatchedLocalReadbackClearsTheRequestWithoutTrustingTheNewPair() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, 0x37)
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        Glasses.setVitureDisplayMode(0x33)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(field("pendingDisplay").get(null))
        assertNotNull((field("modeState").get(null) as GlassesModeState).identityDeadline)
        assertFalse(state.value.viture!!.displaySelected)
        device.displayResult = 0
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x33, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun matchingSdkIdentityAllowsRestoreWithoutAnAndroidSerial() {
        field("linkDevice").set(null, glasses(null))
        device.displayIdentity = "sdk-a"
        startUnconfirmedVrStereo()
        reopenWithDisplay("late-serial", 0x37, "sdk-a")
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun lateSdkIdentityCanVerifyTheReturningPair() {
        field("linkDevice").set(null, glasses(null))
        device.displayIdentity = "sdk-a"
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertTrue(device.controls.isEmpty())
        device.displayIdentity = "sdk-a"
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun differentSdkIdentityCannotInheritTheRestore() {
        field("linkDevice").set(null, glasses(null))
        device.displayIdentity = "sdk-a"
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37, "sdk-b")
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
    }

    @Test fun manualStereoTakesOwnershipAfterAutomaticStereoOnTheSameUnidentifiedLink() {
        waitForStereoOwner()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(0x37), device.controls.map { it.second.toInt() })
        Glasses.set3d(true)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        main.idle()
        assertTrue(state.value.sbs)
        assertEquals(listOf(0x37, 0x37), device.controls.map { it.second.toInt() })
        assertNull(state.value.viture!!.error)
    }

    @Test fun unidentifiedStereoRequiresExplicitRecoveryOnTheCurrentLink() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        val previous = state.value.viture!!
        reopenWithDisplay(null, 0x37)
        Glasses.restoreVitureDisplay(previous)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        Glasses.restoreVitureDisplay(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertFalse(state.value.sbs)
    }

    @Test fun rejectedManualChoiceRetainsTheInheritedIdentityWait() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, 0x37)
        val pending = field("pendingDisplay").get(null)
        device.displayResult = -7
        Glasses.setVitureDisplayMode(0x33)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull((field("modeState").get(null) as GlassesModeState).identityDeadline)
        assertEquals(pending, field("pendingDisplay").get(null))
        device.displayResult = 0
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x33, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun expiredOwnerWaitStillBlocksSettersAndRetryCannotWriteToUnverifiedGlasses() {
        assertNoRestoreAfterManualIdentityTimeout(-7, "sdk-a")
        reopenWithDisplay(null, 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(27))
        val unknown = RuntimeEnvironment.getApplication().getString(R.string.viture_display_identity_unknown)
        assertEquals(unknown, state.value.viture!!.error)
        val before = settings.value
        Glasses.setSbsHz(90)
        Glasses.setRefreshHz(60)
        Glasses.setResolution(GlassesDisplayProfile.THREE_D, "1920x1080")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, settings.value)
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
        assertTrue(state.value.displayVerificationPending)
        assertEquals(unknown, state.value.viture!!.error)
        device.displayIdentity = "sdk-a"
        field("linkDevice").set(null, glasses("serial-a"))
        Glasses.retryVitureDisplayVerification(state.value.viture!!)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertFalse(state.value.displayVerificationPending)
        assertNull(state.value.viture!!.error)
    }

    @Test fun identityWaitRejectsUnsatisfiedRateAndResolutionChanges() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay(null, 0x37)
        val before = settings.value
        Glasses.setSbsHz(90)
        Glasses.setRefreshHz(60)
        Glasses.setResolution(GlassesDisplayProfile.THREE_D, "1920x1080")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, settings.value)
        assertTrue(device.controls.isEmpty())
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.viture_display_identifying),
            state.value.viture!!.error)
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertNull(state.value.viture!!.error)
        Glasses.setRefreshHz(60)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(60, settings.value.refreshHz)
    }

    @Test fun tintReadbackCanFinishTheDeferredVrRestoreBeforeTheIdentityTimer() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        field("linkDevice").set(null, glasses("serial-a"))
        Glasses.setVitureControl(VitureSdk.CONTROL_FILM, 0.5f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_FILM to 0.5f, VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()),
            device.controls)
    }

    @Test fun secondReopenCannotExtendTheOriginalIdentityDeadline() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        Glasses::class.java.getDeclaredMethod("closeLink").apply { isAccessible = true }.invoke(Glasses)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        reopenWithDisplay(null, 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.displayVerificationPending)
        assertTrue(device.controls.isEmpty())
        assertFalse((field("modeState").get(null) as GlassesModeState).restorePending)
    }

    private fun waitForStereoOwner() {
        field("linkDevice").set(null, glasses(null))
        ultrawideOutput()
        Glasses.setVrActive(true)
        Glasses.set3dForVr(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
    }

    @Test fun disablingGameOutputCancelsStereoWhileWaitingForIdentity() {
        waitForStereoOwner()
        Glasses.setGameOnGlasses(false)
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(settings.value.gameOnGlasses)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun acceptedRawDisplayWriteSupersedesWaitingStereo() {
        waitForStereoOwner()
        Glasses.sendMode(0x33)
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x33), device.displays)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun acceptedFlatToggleSupersedesWaitingStereo() {
        waitForStereoOwner()
        Glasses.set3d(false)
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun rejectedManualChoicesLeaveWaitingStereoIntact() {
        waitForStereoOwner()
        device.displayResult = -7
        device.failBypass = true
        Glasses.set3d(false)
        Glasses.setVitureDisplayMode(0x33)
        Glasses.setVitureDisplayMode(-1)
        Glasses.setVitureNativeMode(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(field("vrDisplayRequest").get(null))
        device.displayResult = 0
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.sbs)
        assertEquals(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x37.toFloat(), device.controls.last())
    }

    @Test fun manualStereoConfirmedBeforeTheWidthChangeIsNotOwnedByVr() {
        field("linkDevice").set(null, glasses("serial-a"))
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x37)
        Glasses.setVrActive(true)
        Glasses.set3dForVr(true)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        device.displayResult = 0
        device.nativeDisplay = 0x37
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(1920, state.value.width)
        assertTrue(state.value.viture!!.displaySelected)
        assertNull(field("vrDisplayRequest").get(null))
        Glasses.set3dForVr(true)
        main.idle()
        state.value = state.value.copy(sbs = true, width = 3840)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        main.idle()
        assertTrue(state.value.sbs)
        assertEquals(listOf(0x37), device.controls.map { it.second.toInt() })
    }

    @Test fun delayedConfirmationOfAnEarlierFlatChoicePreservesTheNewVrRequest() {
        field("linkDevice").set(null, glasses("serial-a"))
        ultrawideOutput()
        state.value = state.value.copy(sbs = true, viture = state.value.viture!!.copy(displayMode = 0x37))
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x33)
        Glasses.setVrActive(true)
        Glasses.set3dForVr(true)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        assertEquals(listOf(0x33), device.controls.map { it.second.toInt() })
        device.displayResult = 0
        device.nativeDisplay = 0x33
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x33, 0x37), device.controls.map { it.second.toInt() })
        assertTrue(state.value.sbs)
    }

    @Test fun waitingStereoResumesAfterManualReadbackShowsTheWriteFailed() {
        waitForStereoOwner()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x33)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(listOf(0x33), device.controls.map { it.second.toInt() })
        field("linkDevice").set(null, glasses("serial-a"))
        device.nativeDisplay = 0x3d
        device.displayResult = 0
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x33, 0x37), device.controls.map { it.second.toInt() })
    }

    @Test fun rejectedRawDisplayWriteDoesNotCancelAutomaticStereo() {
        waitForStereoOwner()
        device.rejectDisplay = true
        Glasses.sendMode(0x33)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x33), device.displays)
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x37), device.controls.map { it.second.toInt() })
    }

    @Test fun stereoWithoutASerialRestoresOnTheSameOpenLink() {
        waitForStereoOwner()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.sbs)
        assertTrue((field("modeState").get(null) as GlassesModeState).missingVrOwner)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        main.idle()
        assertEquals(listOf(0x37, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun confirmedSeriallessStereoCannotRestoreOnAReplacementLink() {
        waitForStereoOwner()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.sbs)
        reopenWithDisplay("serial-b", 0x37)
        Glasses.setVrActive(false)
        Glasses.set3dForVr(false)
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
    }

    @Test fun unconfirmedSeriallessStereoCannotRestoreOnAReplacementLink() {
        waitForStereoOwner()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(0x37), device.controls.map { it.second.toInt() })
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
    }

    @Test fun unidentifiedOriginalCannotAuthorizeStereoOnAnotherPair() {
        waitForStereoOwner()
        reopenWithDisplay("serial-b", 0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.viture_display_identity_unknown),
            state.value.viture?.error)
    }

    @Test fun identityReadAtCloseMustMatchBeforeReissuingStereo() {
        waitForStereoOwner()
        field("linkDevice").set(null, glasses("serial-a"))
        reopenWithDisplay("serial-b", 0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertNull(field("vrDisplayRequest").get(null))
    }

    private fun reopenLegacy(serial: String) {
        Glasses::class.java.getDeclaredMethod("closeLink").apply { isAccessible = true }.invoke(Glasses)
        field("linkDevice").set(null, glasses(serial))
        field("link").set(null, object : GlassesLink by device {})
        state.value = state.value.copy(connected = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    @Test fun verifiedLegacyFallbackReissuesStereoOnce() {
        waitForStereoOwner()
        field("linkDevice").set(null, glasses("serial-a"))
        reopenLegacy("serial-a")
        assertEquals(1, device.displays.size)
        assertTrue(state.value.switching3d)
    }

    @Test fun legacyStereoRestoreWaitsForTheVerifiedPair() {
        waitForStereoOwner()
        field("linkDevice").set(null, glasses("serial-a"))
        reopenLegacy("serial-a")
        assertEquals(1, device.displays.size)
        reopenWithDisplay(null, 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(device.controls.isEmpty())
        field("linkDevice").set(null, glasses("serial-b"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
    }

    @Test fun unverifiedLegacyFallbackReportsTheCancelledStereoRequest() {
        waitForStereoOwner()
        reopenLegacy("serial-b")
        assertTrue(device.displays.isEmpty())
        assertNull(field("vrDisplayRequest").get(null))
        assertEquals(RuntimeEnvironment.getApplication().getString(R.string.viture_display_identity_unknown),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test fun waitingStereoRequestVerifiesTheReopenedLinksIdentityOnce() {
        waitForStereoOwner()
        field("linkDevice").set(null, glasses("serial-a"))
        val original = device
        Glasses::class.java.getDeclaredMethod("closeLink").apply { isAccessible = true }.invoke(Glasses)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
        reopenWithDisplay("serial-a", 0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(original.controls.isEmpty())
        assertEquals(listOf(0x37), device.controls.map { it.second.toInt() })
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun rawStereoWriteDoesNotCancelVrRestore() {
        field("linkDevice").set(null, glasses("serial-a"))
        startConfirmedVrStereo()
        Glasses.sendMode(0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37), device.displays)
        assertEquals(listOf(0x37, 0x33), device.controls.map { it.second.toInt() })
    }

    @Test fun stopCancelsTheWaitForAnOriginalStereoOwner() {
        waitForStereoOwner()
        Glasses.setVrActive(false)
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
    }

    @Test fun lateOriginalIdentityIsCapturedBeforeTheStereoWrite() {
        waitForStereoOwner()
        field("linkDevice").set(null, glasses("serial-a"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(state.value.sbs)
        reopenWithDisplay("serial-a", 0x37)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun lateReplacementSerialCannotClaimTheVrRestore() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        reopenWithDisplay(null, 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        field("linkDevice").set(null, glasses("serial-b"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(device.controls.isEmpty())
    }

    @Test fun reconnectPreservesAConfirmedManualChoice() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay("serial-a", 0x3d)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertTrue(state.value.viture!!.displaySelected)
        assertTrue(state.value.viture!!.ultrawide)
    }

    @Test fun replacementCannotInheritTheManualChoiceOrTheRestore() {
        stopWithUnconfirmedManualChoice()
        reopenWithDisplay("serial-b", 0x37)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(device.controls.isEmpty())
        assertFalse(state.value.viture!!.displaySelected)
    }

    @Test fun linkReopenBeforeStereoConfirmationKeepsAutomaticRestore() {
        field("linkDevice").set(null, glasses("serial-a"))
        startUnconfirmedVrStereo()
        reopenWithDisplay("serial-a", 0x37)
        assertTrue(state.value.sbs)
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertFalse(state.value.sbs)
    }

    @Test fun stoppingVrBeforeReadbackRestoresFlatAndInvalidatesTheRetry() {
        startUnconfirmedVrStereo()
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        Glasses.setVrActive(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x37, 0x33), device.controls.map { it.second.toInt() })
        assertEquals(0x33, state.value.viture!!.displayMode)
        assertFalse(state.value.sbs)
        assertFalse(state.value.switching3d)
    }

    @Test fun laterDeviceReadSettlesManualSelectionAfterRetriesRunOut() {
        (field("modeState").get(null) as GlassesModeState).startVr()
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x36)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(state.value.viture!!.displaySelected)
        device.nativeDisplay = 0x36
        finishInitialization()
        assertTrue(state.value.viture!!.displaySelected)
        Glasses.set3dForVr(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, device.controls.size)
    }

    @Test fun acceptedDisplayChangeDiscardsTheOldLayoutUntilFreshReadback() {
        attachGlasses()
        ultrawideOutput()
        device.nativeMode = -7f
        device.nativeDisplay = 0x37
        Glasses.setVitureDisplayMode(0x37)
        shadowOf(Looper.getMainLooper()).idle()
        state.value = state.value.copy(width = 3840)
        assertTrue(device.controls.contains(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x37.toFloat()))
        assertNull(state.value.viture!!.displayMode)
        assertFalse(state.value.sbs)
        device.nativeMode = 1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(0x37, state.value.viture!!.displayMode)
        assertTrue(state.value.sbs)
    }

    @Test fun rollbackReadbackUpdatesStereoWithoutAWidthChange() {
        state.value = state.value.copy(width = 3840, viture = state.value.viture!!.copy(displayMode = 0x3d))
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = 0x37
        Glasses.setVitureDisplayMode(0x37)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(state.value.sbs)
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x3d)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(state.value.sbs)
        device.nativeDisplay = 0x3d
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertTrue(state.value.viture!!.ultrawide)
        assertFalse(state.value.sbs)
    }

    @Test fun laterDisplayChoiceCancelsUnconfirmedReadback() {
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setVitureDisplayMode(0x37)
        shadowOf(Looper.getMainLooper()).idle()
        device.nativeDisplay = 0x34
        Glasses.setVitureDisplayMode(0x34)
        shadowOf(Looper.getMainLooper()).idle()
        device.nativeDisplay = 0x37
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(0x34, state.value.viture!!.displayMode)
    }

    @Test fun refreshChangesWaitForAKnownDisplayShapeInBothProfiles() {
        val initial = state.value.viture!!
        settings.value = settings.value.copy(refreshHz = 60, sbsHz = 60)
        for (unknown in listOf(initial.copy(nativeMode = null), initial.copy(displayMode = null), initial.copy(displayMode = 999))) {
            for (stereo in listOf(false, true)) {
                state.value = state.value.copy(sbs = stereo, viture = unknown)
                if (stereo) Glasses.setSbsHz(90) else Glasses.setRefreshHz(120)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(60, settings.value.refreshHz)
                assertEquals(60, settings.value.sbsHz)
                assertNotNull(state.value.viture!!.error)
                assertTrue(device.controls.isEmpty())
                assertTrue(device.displays.isEmpty())
            }
        }
        state.value = state.value.copy(sbs = false, viture = initial)
        Glasses.setRefreshHz(120)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(120, settings.value.refreshHz)
        assertEquals(0x36, state.value.viture!!.displayMode)
    }

    @Test fun refreshRateChangeReconcilesDelayedReadback() {
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setRefreshHz(120)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(state.value.viture!!.displayMode)
        device.nativeDisplay = 0x36
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
        assertEquals(0x36, state.value.viture!!.displayMode)
        assertTrue(state.value.viture!!.displaySelected)
    }

    @Test fun nativeRefreshPreservesAdvancedResolutionOverSavedProfiles() {
        for (vr in listOf(false, true)) {
            state.value = state.value.copy(vrActive = vr, viture = state.value.viture!!.copy(displayMode = 0x34))
            settings.value = settings.value.copy(resolution2d = "1920x1080", resolutionVr = "1920x1080")
            device.controls.clear()

            Glasses.setRefreshHz(120)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x36.toFloat()), device.controls)
            assertEquals(0x36, state.value.viture!!.displayMode)
            assertEquals("1920x1080", settings.value.resolution2d)
            assertEquals("1920x1080", settings.value.resolutionVr)
        }
    }

    @Test fun refreshPreservesUltrawideShape() {
        state.value = state.value.copy(width = 3840, viture = state.value.viture!!.copy(displayMode = 0x40))
        settings.value = settings.value.copy(resolution2d = "1920x1080")

        Glasses.setRefreshHz(60)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x40.toFloat()), device.controls)
        assertTrue(state.value.viture!!.ultrawide)
    }

    @Test fun bypassFallbackRefreshesNativeTrackingAndDisplayWithoutAnSdkEvent() {
        state.value = state.value.copy(width = 3840, sbs = true,
            viture = state.value.viture!!.copy(nativeMode = 0, displayMode = 0x45))
        device.nativeMode = 1f
        device.nativeDof = 2f
        device.nativeDisplay = 0x3a
        Glasses.setSbsHz(90)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x45), device.displays)
        assertEquals(1, state.value.viture!!.nativeMode)
        assertEquals(0x3a, state.value.viture!!.displayMode)
        assertTrue(state.value.viture!!.nativeTracking)
    }

    @Test fun stereoRefreshPreservesBypassResolution() {
        device.nativeMode = 0f
        state.value = state.value.copy(width = 3840, sbs = true,
            viture = state.value.viture!!.copy(nativeMode = 0, displayMode = 0x45))
        settings.value = settings.value.copy(resolution3d = "1920x1080")

        Glasses.setSbsHz(90)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(0x45), device.displays)
        assertEquals(0x45, state.value.viture!!.displayMode)
        assertTrue(device.controls.isEmpty())
    }

    @Test fun rejectedNativeResolutionKeepsThePreviousPreferenceAndAllowsTheSameRetry() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("glasses", Context.MODE_PRIVATE)
        val clock = shadowOf(Looper.getMainLooper())
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1200")
        clock.idle()
        device.controls.clear()
        device.displayResult = -7
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        clock.idle()
        assertEquals("1920x1200", settings.value.resolution2d)
        assertEquals("1920x1200", prefs.getString("resolution2d", null))
        assertEquals(0x36, state.value.viture!!.displayMode)
        assertEquals(app.getString(R.string.viture_control_failed, -7), state.value.viture!!.error)
        device.displayResult = 0
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        clock.idle()
        assertEquals(listOf(0x33, 0x33), device.controls.map { it.second.toInt() })
        assertEquals("1920x1080", prefs.getString("resolution2d", null))
        assertNull(state.value.viture!!.error)
    }

    @Test fun rejectedInheritedAndExplicitVrResolutionLeaveBothProfilesUnchanged() {
        state.value = state.value.copy(vrActive = true)
        settings.value = settings.value.copy(resolution2d = "1920x1200")
        val previous = settings.value
        device.displayResult = -7
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        Glasses.setResolution(GlassesDisplayProfile.VR, "1920x1080")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(0x33, 0x33), device.controls.map { it.second.toInt() })
        assertEquals(previous, settings.value)
    }

    @Test fun rejectedRateKeepsTheSavedRefreshAndAllowsRetry() {
        settings.value = settings.value.copy(refreshHz = 60)
        device.displayResult = -7
        Glasses.setRefreshHz(120)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(60, settings.value.refreshHz)
        assertNotNull(state.value.viture!!.error)
        device.displayResult = 0
        Glasses.setRefreshHz(120)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(120, settings.value.refreshHz)
        assertNull(state.value.viture!!.error)
    }

    @Test fun unconfirmedResolutionStillReconcilesTheAcceptedWrite() {
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        val clock = shadowOf(Looper.getMainLooper())
        clock.idle()
        assertEquals("1920x1080", settings.value.resolution2d)
        assertNull(state.value.viture!!.displayMode)
        device.nativeDisplay = 0x33
        clock.idleFor(Duration.ofMillis(350))
        assertEquals(0x33, state.value.viture!!.displayMode)
        assertTrue(state.value.viture!!.displaySelected)
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        clock.idle()
        assertEquals(1, device.controls.size)
    }

    @Test fun reselectingTheSavedResolutionRetriesAMismatchedDelayedReadback() {
        val clock = shadowOf(Looper.getMainLooper())
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = -7
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        clock.idle()
        device.nativeDisplay = 0x36
        clock.idleFor(Duration.ofMillis(350))
        assertEquals("1920x1080", settings.value.resolution2d)
        assertEquals(0x36, state.value.viture!!.displayMode)
        device.displayResult = 0
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        clock.idle()
        assertEquals(listOf(0x33, 0x33), device.controls.map { it.second.toInt() })
        assertEquals(0x33, state.value.viture!!.displayMode)
        assertNull(state.value.viture!!.error)
    }

    @Test fun inheritedVrResolutionRetriesOnlyTheActiveProfileAndComparesTheEntireMode() {
        state.value = state.value.copy(vrActive = true)
        val clock = shadowOf(Looper.getMainLooper())
        device.displayResult = VitureSdk.NATIVE_DISPLAY_UNCONFIRMED
        device.nativeDisplay = 0x31
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        clock.idle()
        assertEquals(0x31, state.value.viture!!.displayMode)
        device.displayResult = 0
        repeat(2) { Glasses.setResolution(GlassesDisplayProfile.THREE_D, "1920x1200") }
        clock.idle()
        assertEquals(1, device.controls.size)
        repeat(2) { Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080") }
        clock.idle()
        assertEquals(listOf(0x33, 0x33), device.controls.map { it.second.toInt() })
        assertEquals(0x33, state.value.viture!!.displayMode)
        assertTrue(settings.value.resolutionVr.isEmpty())
    }

    @Test fun resolutionCanBeRetriedOnceTheNativeDisplayModeIsKnown() {
        val previous = state.value.viture!!
        state.value = state.value.copy(viture = previous.copy(nativeMode = null))
        val before = settings.value
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, settings.value)
        assertNotNull(state.value.viture!!.error)
        assertTrue(device.controls.isEmpty())
        assertTrue(device.displays.isEmpty())

        state.value = state.value.copy(viture = previous)
        Glasses.setResolution(GlassesDisplayProfile.TWO_D, "1920x1080")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("1920x1080", settings.value.resolution2d)
        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
    }

    @Test fun explicitVrResolutionStillChangesTheAdvancedDisplayShape() {
        state.value = state.value.copy(vrActive = true)
        settings.value = settings.value.copy(resolutionVr = "1920x1200")

        Glasses.setResolution(GlassesDisplayProfile.VR, "1920x1080")
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(VitureSdk.CONTROL_NATIVE_DISPLAY to 0x33.toFloat()), device.controls)
        assertEquals(0x33, state.value.viture!!.displayMode)
        assertEquals("1920x1080", settings.value.resolutionVr)
    }

    @Test fun delayedInitializationRetriesUnknownNativeStateBeforeStartingTracking() {
        prepareUnknownNativeMode()
        finishInitialization()
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertTrue(device.trackingRequests.isEmpty())

        device.nativeMode = 1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))

        assertEquals(2, device.stateReads)
        assertTrue(state.value.viture!!.nativeTrackingKnown)
        assertEquals(listOf(true), device.trackingRequests)
        assertTrue(state.value.tracking)
    }

    @Test fun unavailableNativeStateRetriesAreBoundedAndLeaveTrackingOff() {
        prepareUnknownNativeMode()
        finishInitialization()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

        assertEquals(3, device.stateReads)
        assertFalse(state.value.viture!!.nativeTrackingKnown)
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(state.value.tracking)
    }

    @Test fun explicitTrackingRetriesAfterInitializationReadsExpire() {
        prepareUnknownNativeMode()
        finishInitialization()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(Duration.ofSeconds(2))
        Glasses.setHeadTracking(false)
        Glasses.setHeadTracking(true)
        clock.idle()
        assertEquals(4, device.stateReads)
        assertTrue(device.trackingRequests.isEmpty())
        device.nativeMode = 1f
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(5, device.stateReads)
        assertEquals(listOf(true), device.trackingRequests)
        assertTrue(settings.value.headTracking)
        assertTrue(state.value.tracking)
    }

    @Test fun recoveryNotificationCompletesThePendingVirtualScreenRequest() {
        prepareUnknownNativeMode()
        state.value = state.value.copy(supportsScreen3dof = true)
        val clock = shadowOf(Looper.getMainLooper())
        Glasses.setHeadTracking(false)
        Glasses.set3dof(true)
        clock.idle()
        assertFalse(settings.value.screen3dof)
        device.nativeMode = 1f
        val listener = Glasses::class.java.getDeclaredMethod("sdkListener", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, field("linkGeneration").getLong(null)) as VitureSdkLink.Listener
        listener.onDeviceState(4, 0)
        clock.idleFor(Duration.ofSeconds(1))
        assertTrue(settings.value.screen3dof)
        assertTrue(settings.value.headTracking)
        assertTrue(state.value.tracking)
        assertEquals(listOf(true), device.trackingRequests)
    }

    @Test fun explicitTrackingReadsAreBoundedAndCancelledByANewerChoice() {
        prepareUnknownNativeMode()
        val clock = shadowOf(Looper.getMainLooper())
        Glasses.setHeadTracking(true)
        clock.idleFor(Duration.ofSeconds(2))
        assertEquals(3, device.stateReads)
        assertTrue(device.trackingRequests.isEmpty())
        assertNotNull(state.value.viture!!.error)
        Glasses.setHeadTracking(true)
        Glasses.setHeadTracking(false)
        clock.idle()
        device.nativeMode = 1f
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(4, device.stateReads)
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(settings.value.headTracking)
    }

    @Test fun disablingTheVirtualScreenCancelsItsPendingTrackingRead() {
        prepareUnknownNativeMode()
        state.value = state.value.copy(supportsScreen3dof = true)
        val clock = shadowOf(Looper.getMainLooper())
        Glasses.set3dof(true)
        Glasses.set3dof(false)
        clock.idle()
        device.nativeMode = 1f
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals(1, device.stateReads)
        assertFalse(settings.value.screen3dof)
        assertTrue(device.trackingRequests.isEmpty())
    }

    @Test fun delayedInitializationDoesNotReadOrStartADetachedLink() {
        prepareUnknownNativeMode()
        finishInitialization()
        field("link").set(null, null)
        device.nativeMode = 1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))

        assertEquals(1, device.stateReads)
        assertTrue(device.trackingRequests.isEmpty())
        assertFalse(state.value.tracking)
    }

    private fun prepareSavedStereoFailure() {
        val usb = vitureUsb(0x1104)
        ReflectionHelpers.setField(usb, "mSerialNumber", "serial-a")
        field("linkDevice").set(null, usb)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("sbsFailed", setOf("1104", "1019")).commit()
        state.value = state.value.copy(width = 3840, sbsSupport = GlassesState.SBS_FAILS, supportsDisplayModeControl = true)
        device.nativeDisplay = 0x37
    }

    @Test fun initialReadUsesCurrentWidthEvenWhenSteamVrHandoffReadsAgain() {
        prepareSavedStereoFailure()
        state.value = state.value.copy(vrActive = true)
        device.nativeDof = 2f

        Glasses::class.java.getDeclaredMethod("readVitureDevice", VitureDeviceLink::class.java,
            VitureDeviceState::class.java, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, device, null, true, 1920)

        assertEquals(2, device.stateReads)
        assertFalse(state.value.sbs)
        assertEquals(GlassesState.SBS_FAILS, state.value.sbsSupport)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertEquals(setOf("1104", "1019"), prefs.getStringSet("sbsFailed", null))
    }

    @Test fun delayedStereoConfirmationClearsFailureForThisDeviceOnly() {
        prepareUnknownNativeMode()
        prepareSavedStereoFailure()
        finishInitialization()
        assertFalse(state.value.can3d)
        device.nativeMode = 1f
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertTrue(state.value.sbs)
        assertTrue(state.value.can3d)
        assertEquals(GlassesState.SBS_WORKS, state.value.sbsSupport)
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        assertEquals(setOf("1019"), prefs.getStringSet("sbsFailed", null))
    }

    @Test fun delayedNativeDisplayReadCorrectsStereoClassification() {
        for (code in listOf(0x37, 0x40)) {
            prepareUnknownNativeMode()
            state.value = state.value.copy(width = 3840, sbs = true)
            device.nativeDisplay = code
            finishInitialization()
            assertFalse(state.value.sbs)

            device.nativeMode = 1f
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            assertEquals(code == 0x40, state.value.viture!!.ultrawide)
            assertEquals(code == 0x37, state.value.sbs)
        }
    }

    @Test fun wideOutputRequiresKnownNativeStereoLayout() {
        val unknown = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE)
        assertFalse(Glasses.isStereoDisplay(3840, unknown))
        assertFalse(Glasses.isStereoDisplay(3840, unknown.copy(nativeMode = 1)))
        assertFalse(Glasses.isStereoDisplay(3840, unknown.copy(nativeMode = 1, displayMode = 0x40)))
        assertFalse(Glasses.isStereoDisplay(3840, unknown.copy(nativeMode = 1, displayMode = 0x34)))
        assertTrue(Glasses.isStereoDisplay(3840, unknown.copy(nativeMode = 1, displayMode = 0x37)))
        assertTrue(Glasses.isStereoDisplay(3840, unknown.copy(nativeMode = 0, displayMode = 0x45)))
        assertFalse(Glasses.isStereoDisplay(1920, unknown.copy(nativeMode = 1, displayMode = 0x37)))
        assertTrue(Glasses.isStereoDisplay(3840, null))
        assertTrue(Glasses.isStereoDisplay(3840, VitureDeviceState(displayMode = 0x42)))
    }

    @Test fun delayedDisplayReadRetriesAfterTrackingStateIsKnown() {
        prepareUnknownNativeMode()
        state.value = state.value.copy(width = 3840)
        device.nativeMode = 1f
        device.nativeDisplay = -1
        finishInitialization()
        assertTrue(state.value.viture!!.nativeTrackingKnown)
        assertFalse(state.value.sbs)

        device.nativeDisplay = 0x37
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))

        assertEquals(2, device.stateReads)
        assertTrue(state.value.sbs)
    }

    private fun prepareUnknownNativeMode() {
        state.value = state.value.copy(viture = VitureDeviceState(capabilities = VitureSdk.CAP_NATIVE))
        device.nativeMode = -1f
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
    }

    private fun finishInitialization() {
        Glasses::class.java.getDeclaredMethod("finishLinkInitialization", GlassesLink::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(Glasses, device, 3)
    }

    private fun prepareFailedPause() {
        state.value = state.value.copy(tracking = true)
        device.trackingEnabled = true
        device.failStop = true
        field("sink").set(null, Glasses.PoseSink { _, _, _, _, _ -> })
    }

    private class RecordingDevice(override val hasImu: Boolean = true) : VitureDeviceLink {
        var closed = false
        override var trackingEnabled = false
        var trackingPoll: Any? = null
        override fun setImu(enabled: Boolean, poll: Any?): Boolean {
            trackingPoll = poll
            return super<VitureDeviceLink>.setImu(enabled, poll)
        }
        var failStop = false
        var failStart = false
        var nativeMode = 1f
        var nativeDof = 0f
        var dofOnPause: Float? = null
        var failPauseRestore = false
        var failRestore = false
        var failBypass = false
        var failNativeMode = false
        var failHandoff = false
        var beforeHandoff: (() -> Unit)? = null
        var beforeDofRead: (() -> Unit)? = null
        var beforeControlLock: (() -> Unit)? = null
        var beforeDisplayLock: (() -> Unit)? = null
        var failDofRead = false
        var failAfterNextDof = false
        var failRecenter = false
        var failReset = false
        override var displayIdentity: String? = null
        var nativeDisplay = 0x34
        var rejectDisplay = false
        var displayResult = 0
        var stateReads = 0
        var trackingDuringRead: Boolean? = null
        var trackingBeforeRestart: Boolean? = null
        var originAtRestart = -1L
        val trackingRequests = mutableListOf<Boolean>()
        val controls = mutableListOf<Pair<Int, Float>>()
        val displays = mutableListOf<Int>()

        override fun deviceCapabilities(): Int {
            stateReads++
            trackingDuringRead = Glasses.state.value.tracking
            return VitureSdk.CAP_NATIVE
        }

        override fun deviceValue(key: Int): Float = when (key) {
            VitureSdk.VALUE_NATIVE_MODE -> nativeMode
            VitureSdk.VALUE_NATIVE_DOF -> if (failDofRead) -1f else nativeDof.also {
                beforeDofRead?.also { beforeDofRead = null }?.invoke()
                if (failAfterNextDof) failDofRead = true
            }
            VitureSdk.VALUE_NATIVE_DISPLAY -> nativeDisplay.toFloat()
            else -> -4f
        }

        override fun deviceDisplayMode() = displays.lastOrNull() ?: 0x41

        override fun writeDisplay(code: Int, nativeMode: Boolean, allowed: () -> Boolean): Int? {
            beforeDisplayLock?.invoke()
            return super<VitureDeviceLink>.writeDisplay(code, nativeMode, allowed)
        }

        override fun deviceControl(command: Int, value: Float, extra: Int, allowed: () -> Boolean): Int? {
            beforeControlLock?.also { beforeControlLock = null }?.invoke()
            if (!allowed()) return null
            controls += command to value
            if (command == VitureSdk.CONTROL_NATIVE_DISPLAY) return displayResult
            if (command == VitureSdk.CONTROL_NATIVE_MODE && (failNativeMode || value == 0f && failBypass)) return -7
            if (command == VitureSdk.CONTROL_CARINA_RECENTER && failRecenter) return -10
            if (command == VitureSdk.CONTROL_CARINA_RESET && failReset) return -10
            if (command == VitureSdk.CONTROL_NATIVE_DOF) {
                if (failRestore && value > 0f) return -7
                if (value == 0f) beforeHandoff?.invoke()
                if (failHandoff && value == 0f) return -7
                nativeDof = value
            }
            return 0
        }

        override fun send(msgId: Int, payload: ByteArray): Boolean = when (msgId) {
            VitureProtocol.MSG_IMU -> {
                val enabled = payload[0].toInt() != 0
                trackingRequests += enabled
                if (!enabled && !failPauseRestore) dofOnPause?.let { nativeDof = it }
                if (enabled) {
                    trackingBeforeRestart = Glasses.state.value.tracking
                    originAtRestart = SpatialTracking.session.originGeneration
                }
                trackingEnabled = enabled && !failStart
                if (enabled) !failStart else !failStop
            }
            VitureProtocol.MSG_DISPLAY -> {
                displays += payload[0].toInt() and 0xff
                !rejectDisplay
            }
            else -> true
        }

        override fun close() { closed = true }
    }
}
