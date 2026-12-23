package com.droiddeck.launcher.glasses

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.gpu.SteamVr
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

data class GlassesState(
    val present: Boolean = false,
    val model: String = "VITURE",
    val controllable: Boolean = false,
    val permission: Glasses.Permission = Glasses.Permission.NONE,
    val connected: Boolean = false,
    val displayId: Int = Display.INVALID_DISPLAY,
    val width: Int = 0,
    val height: Int = 0,
    val hz: Float = 0f,
    val sbs: Boolean = false,
    val switching3d: Boolean = false,
    val brightness: Int = -1,
    val volume: Int = -1,
    val brightnessMax: Int = 8,
    val volumeMax: Int = 8,
    val sunblock: Boolean = false,
    val hardwareControls: Boolean = true,
    val supportsDisplayModeControl: Boolean = true,
    val hasSunblock: Boolean = true,
    val controlError: String? = null,
    val poseReadFailed: Boolean = false,
    val poseRetryPending: Boolean = false,
    val tracking: Boolean = false,
    val diagonalFovDeg: Float = 46f,
    val noSignal: Boolean = false,
    val sbsSupport: Int = SBS_UNKNOWN,
    val sbs90: Boolean = false,
    val rates2d: List<Int> = listOf(60, 90, 120),
    val experimental: Boolean = false,
    val supportsScreen3dof: Boolean = false,
    val supports30Hz: Boolean = false,
    val supportsSpatial: Boolean = false,
    val resolutions: List<GlassesResolution> = emptyList(),
    val vrActive: Boolean = false,
    val vrTrackingRecovery: Boolean = false,
    val vitureDetected: Boolean = false,
    val vitureSdkAvailable: Boolean = false,
    val vitureSdkSaved: Boolean = false,
    val vitureSdkRestartRequired: Boolean = false,
    val vitureSdkSessionOnly: Boolean = false,
    val viture: VitureDeviceState? = null,
    val displayVerificationPending: Boolean = false,
    val vitureUsbName: String? = null,
    val linkGeneration: Long = 0L,
) {
    val hasDisplay: Boolean get() = displayId != Display.INVALID_DISPLAY
    val usable: Boolean get() = hasDisplay && !noSignal
    val canControl: Boolean get() = connected && controllable
    val spatialConnected: Boolean get() = canControl && supportsSpatial
    fun usesSpatialControllers(settings: GlassesSettings) = spatialConnected && settings.positionalTracking &&
        (settings.handControllers || settings.joyConTracking)
    val can3d: Boolean get() = canControl && supportsDisplayModeControl && !noSignal && sbsSupport != SBS_FAILS
    val verticalFovDeg: Float get() {
        val half = Math.toRadians(diagonalFovDeg / 2.0)
        val aspect = if (width > 0 && height > 0)
            width.toDouble() / (if (sbs) 2 else 1) / height else 16.0 / 9.0
        val v = kotlin.math.atan(kotlin.math.tan(half) / kotlin.math.sqrt(1 + aspect * aspect))
        return Math.toDegrees(2 * v).toFloat()
    }

    companion object {
        const val SBS_UNKNOWN = 0
        const val SBS_WORKS = 1
        const val SBS_FAILS = -1
    }
}

data class GlassesSettings(
    val refreshHz: Int = 120,
    val sbsHz: Int = 60,
    val resolution2d: String = "",
    val resolution3d: String = "",
    val resolutionVr: String = "",
    val sunblock: Boolean? = null,
    val gameOnGlasses: Boolean = true,
    val headTracking: Boolean = true,
    val auto3d: Boolean = false,
    val picture3d: Int = PICTURE_AUTO,
    val screenWidthDm: Int = 20,
    val screenDistanceDm: Int = 30,
    val vrFovDeg: Int = VR_FOV_DEFAULT,
    val positionalTracking: Boolean = false,
    val handControllers: Boolean = false,
    val joyConTracking: Boolean = false,
    val steadyHandAim: Boolean = false,
    val eyeHeightCm: Int = 160,
) {
    val screen3dof: Boolean get() = picture3d == PICTURE_SCREEN && headTracking

    companion object {
        const val VR_FOV_MIN = 24
        const val VR_FOV_MAX = 90
        const val VR_FOV_DEFAULT = 90
        const val PICTURE_AUTO = 0
        const val PICTURE_SCREEN = 1
        const val PICTURE_SBS = 2
    }
}

@SuppressLint("StaticFieldLeak")
object Glasses {
    enum class Permission { NONE, ASKING, DENIED, GRANTED }

    fun interface PoseSink {
        fun onPose(x: Float, y: Float, z: Float, w: Float, timeNs: Long)
    }

    private const val TAG = "Glasses"
    private const val ACTION_PERMISSION = "com.droiddeck.launcher.glasses.USB_PERMISSION"
    private const val PREFS = "glasses"
    private const val KEY_SBS_FAILED = "sbsFailed"
    private const val KEY_PERMISSION_DENIED = "permissionDenied"
    private const val SBS_CONFIRM_MS = 20_000L

    private val _state = MutableStateFlow(GlassesState())
    val state: StateFlow<GlassesState> = _state.asStateFlow()
    private val _settings = MutableStateFlow(GlassesSettings())
    val settings: StateFlow<GlassesSettings> = _settings.asStateFlow()
    private val _calibration = MutableStateFlow(GlassesCalibrationState())
    val calibration: StateFlow<GlassesCalibrationState> = _calibration.asStateFlow()
    private lateinit var calibrationStore: RayNeoCalibrationStore
    private var calibrationKey: String? = null
    private var calibrationRevision = 0L

    private lateinit var app: Context
    private lateinit var handler: Handler
    private lateinit var usb: UsbManager
    private lateinit var displays: DisplayManager
    @Volatile private var link: GlassesLink? = null
    @Volatile private var linkGeneration = 0L
    private var linkDevice: UsbDevice? = null
    private var failedSdkDevice: UsbDevice? = null
    private var sdkLossPending = false
    private var recoveryPoll: Any? = null
    private var lostVrRestoreKey: String? = null
    private var retriedSdkDevice: UsbDevice? = null
    private var restoreSdkOnAttach = false
    private var pendingPermissionDevice: UsbDevice? = null
    private var model: GlassesModel? = null
    private var asked = false
    private var lastModeSentAt = 0L
    private val modeState = GlassesModeState(SBS_CONFIRM_MS)
    private val confirmMode = Runnable { refresh() }
    private val steamVrSpatialGate = SteamVrSpatialGate()
    private val expireSteamVrStart = Runnable {
        if (steamVrSpatialGate.waiting) cancelPreparedStart()
    }
    private val resumeSteamVrSpatial = Runnable { updateSpatialMode() }
    private var glassesMode = 0
    private var autoModeSent = false
    private var nativeHostTracking: Boolean? = null
    private var nativeChoiceWithoutSerial = false
    private data class DeferredHost(val generation: Long, val key: String?, val previous: GlassesSettings,
        val screen: Long?, val grant: AgentAccess.CommandGrant?)
    private var deferredHost: DeferredHost? = null
    private data class NativeRestore(
        val dof: Int, val generation: Long, val key: String?, var temporary: Boolean = true,
        val server: SteamVr.Server? = null,
    ) {
        var retryOffered = false
        var acknowledgedOff = false
        var rollbackOnUnknown = false
        var linkRetryPending = false
        var finishLoss: (() -> Unit)? = null
    }
    private var vrNativeDof: NativeRestore? = null
    private var vrServers = emptyMap<String, SteamVr.Server>()
    private data class HostTrial(val restore: NativeRestore, val previous: GlassesSettings, val screen: Long?,
                                 val poll: Any? = null)
    @Volatile private var hostTrial: HostTrial? = null
    private var nativeFallback = false
    private var vrUnavailableSince: Long? = null
    private var vrStereoRequested = false
    private var trackingChoice = 0L
    private var hostRequest = 0L
    private var screenChoice = 0L
    private data class PendingDisplay(val code: Int, val forVr: Boolean, val manual: Boolean,
        val ownerKey: String? = null, val inherited: Boolean = false,
        val readbackExhausted: Boolean = false, val awaitingEvidence: Boolean = false, val onApplied: () -> Unit)
    private var pendingDisplay: PendingDisplay? = null
    private class VrDisplayRequest(val generation: Long, val deadline: Long) {
        var owner: String? = null
        var nextModeRead = SystemClock.uptimeMillis() + 1_000L
    }
    private var vrDisplayRequest: VrDisplayRequest? = null
    private var verifiedVrGeneration: Long? = null

    @Volatile private var sink: PoseSink? = null
    private val poseObservers = java.util.concurrent.CopyOnWriteArraySet<PoseSink>()
    @Volatile private var probe: ((ByteArray?, FloatArray?) -> Unit)? = null
    @Volatile private var latest: FloatArray? = null
    @Volatile private var imuPackets = 0L
    private val simulating = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
    private val frames = ArrayDeque<String>()

    fun init(context: Context) {
        if (::handler.isInitialized) return
        app = context.applicationContext
        SpatialTracking.initialize(app)
        usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        displays = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        _settings.value = load()
        calibrationStore = RayNeoCalibrationStore(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
        handler = Handler(HandlerThread("droiddeck-glasses").apply { start() }.looper)
        handler.post {
            if (steamVrSpatialGate.waiting) scheduleSteamVrStartTimeout()
            runCatching {
                restoreSdkOnAttach = VitureSdkImport.hasSavedSdk(app)
                publish { it.copy(vitureSdkSaved = restoreSdkOnAttach) }
            }.onFailure { Log.w(TAG, "Could not inspect imported VITURE SDK", it) }
            val filter = IntentFilter(ACTION_PERMISSION).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(receiver, filter, null, handler)
            displays.registerDisplayListener(displayListener, handler)
            refresh()
        }
    }

    fun rescan() = post { refresh() }

    fun retryPoseReads() = post {
        if (!_state.value.poseReadFailed || _state.value.poseRetryPending || sdkLossPending || currentHostTrial() != null) return@post
        // An open SDK reader that timed out without a pose has spent its retry.
        val current = link
        retriedSdkDevice = if (current is VitureDeviceLink && current.hasImu) linkDevice else null
        closeLink()
        refresh(ask = true)
    }

    internal suspend fun removeVitureSdk(grant: AgentAccess.CommandGrant?) = sdkOperation {
        VitureSdkImport.remove(app) { grant?.isValid(app) != false }
        restoreSdkOnAttach = false
        publish { it.copy(vitureSdkSaved = false, vitureSdkRestartRequired = it.vitureSdkAvailable) }
    }

    internal suspend fun installVitureSdk(prepared: VitureSdkImport.Prepared) = sdkOperation {
        check(!VitureSdk.available) { "VITURE SDK is already active" }
        prepared.install(VitureSdk::loadImported)
        restoreSdkOnAttach = false
        publish { it.copy(vitureSdkAvailable = true, vitureSdkSaved = prepared.persisted,
            vitureSdkSessionOnly = !prepared.persisted, controlError = null) }
        runCatching {
            if (linkDevice?.vendorId == VitureProtocol.VENDOR_ID) closeLink()
            refresh()
        }.onFailure {
            Log.w(TAG, "SDK imported but glasses reconnection failed", it)
            publish { state -> state.copy(controlError = app.getString(R.string.glasses_connection_failed)) }
        }
        check(prepared.persisted) { app.getString(R.string.viture_sdk_session_only) }
    }

    private suspend fun sdkOperation(action: () -> Unit): Unit = suspendCoroutine { result ->
        if (!::handler.isInitialized) {
            result.resumeWithException(IllegalStateException("Glasses are not initialized"))
        } else if (!handler.post {
            try {
                action()
                result.resume(Unit)
            } catch (error: Exception) {
                result.resumeWithException(error)
            }
        }) {
            result.resumeWithException(IllegalStateException("Glasses service is unavailable"))
        }
    }

    fun startCalibration() = post {
        val l = link as? RayNeoLink ?: return@post
        if (!l.ready || _calibration.value.running || simulating.get() != null) return@post
        _calibration.value = _calibration.value.copy(phase = CalibrationPhase.SETTLING, progress = 0)
        l.startCalibration(++calibrationRevision)
        updateImu()
    }

    fun cancelCalibration() = post {
        (link as? RayNeoLink)?.cancelCalibration(++calibrationRevision, calibrationKey?.let(calibrationStore::load))
        _calibration.value = _calibration.value.copy(phase = CalibrationPhase.IDLE, progress = 0)
        updateImu()
    }

    fun resetCalibration() = post {
        (link as? RayNeoLink)?.resetCalibration(++calibrationRevision)
        calibrationKey?.let { calibrationStore.save(it, null) }
        _calibration.value = _calibration.value.copy(saved = false, phase = CalibrationPhase.IDLE, progress = 0)
        updateImu()
    }

    fun query() = post {
        val l = link ?: return@post
        listOf(VitureProtocol.MSG_GET_DISPLAY, VitureProtocol.MSG_GET_BRIGHTNESS, VitureProtocol.MSG_GET_VOLUME, VitureProtocol.MSG_GET_IMU).forEachIndexed { i, msg ->
            handler.postDelayed({ if (link === l) l.send(msg) }, VitureLink.COMMAND_GAP_MS * i)
        }
    }

    fun sendMode(mode: Int) = post {
        if (!_state.value.canControl || !_state.value.supportsDisplayModeControl) return@post
        if (link?.send(VitureProtocol.MSG_DISPLAY, byteArrayOf(mode.toByte())) == true) {
            vrDisplayRequest = null
            lastModeSentAt = SystemClock.uptimeMillis()
        }
    }

    fun requestControl() = post {
        asked = false
        refresh(ask = true)
    }

    private fun waitingForDisplayIdentity(): Boolean {
        if (expireDisplayChoice()) return modeState.identityDeadline != null
        if (modeState.identityDeadline == null) return false
        publish { it.copy(viture = it.viture?.copy(error = app.getString(R.string.viture_display_identifying))) }
        return true
    }

    private fun canChangeRefreshRate(): Boolean {
        if (waitingForDisplayIdentity()) return false
        val device = _state.value.viture
        if (device?.supportsNative != true || device.selectedDisplayMode != null) return true
        vitureError(-10)
        return false
    }

    fun setRefreshHz(hz: Int) = post {
        if (!canChangeRefreshRate()) return@post
        if (hz == 30 && (_state.value.sbs || !GlassesRendering.native30HzAvailable(_settings.value, _state.value))) return@post
        setDisplayPreference(!_state.value.sbs, refresh = true) {
            it.copy(refreshHz = if (hz == 30) 30 else hz.coerceIn(60, 120))
        }
    }

    fun setSbsHz(hz: Int) = post {
        if (!canChangeRefreshRate()) return@post
        if (hz == 30 && (!_state.value.sbs || !GlassesRendering.native30HzAvailable(_settings.value, _state.value))) return@post
        setDisplayPreference(hz != 30 && _state.value.sbs && _state.value.can3d, refresh = true) {
            it.copy(sbsHz = when { hz == 30 -> 30; hz >= 90 -> 90; else -> 60 })
        }
    }

    fun setResolution(profile: GlassesDisplayProfile, value: String) = post {
        if (waitingForDisplayIdentity()) return@post
        val s = _state.value
        if (s.viture?.supportsNative == true && s.viture.displayModes.isEmpty()) {
            vitureError(-10)
            return@post
        }
        val choice = if (value == "auto") "" else value
        if (choice.isNotEmpty() && s.resolutions.none { it.key == choice }) return@post
        val active = GlassesDisplayModes.profile(s.sbs, s.vrActive)
        val inheritedByVr = s.vrActive && _settings.value.resolutionVr.isEmpty() &&
            profile == GlassesDisplayModes.profile(s.sbs, false)
        val applyNow = (profile == active || inheritedByVr) && s.canControl && !s.switching3d &&
            model?.resolutions?.isNotEmpty() == true
        if (GlassesDisplayModes.choice(_settings.value, profile) == choice &&
            (!applyNow || s.viture?.supportsNative != true)) return@post
        setDisplayPreference(applyNow) { when (profile) {
            GlassesDisplayProfile.TWO_D -> it.copy(resolution2d = choice)
            GlassesDisplayProfile.THREE_D -> it.copy(resolution3d = choice)
            GlassesDisplayProfile.VR -> it.copy(resolutionVr = choice)
        } }
    }

    private fun setDisplayPreference(applyNow: Boolean, refresh: Boolean = false, change: (GlassesSettings) -> GlassesSettings) {
        val s = _state.value
        if (applyNow && s.viture?.supportsNative == true) {
            sendMode(s.sbs, preserveDisplayShape = refresh, preference = change(_settings.value))
            return
        }
        update(change)
        if (!applyNow) return
        if (refresh && !s.sbs) applyMode(force = true) else sendMode(s.sbs, preserveDisplayShape = refresh)
    }

    fun prepareSteamVrStart(onPrepared: (() -> Unit)? = null) {
        if (!::handler.isInitialized) {
            steamVrSpatialGate.prepare()
            onPrepared?.invoke()
            return
        }
        post {
            val prepared = steamVrSpatialGate.prepare()
            if (prepared) {
                handler.removeCallbacks(resumeSteamVrSpatial)
                updateSpatialMode()
            }
            if (prepared || onPrepared != null) scheduleSteamVrStartTimeout()
            onPrepared?.invoke()
        }
    }

    // Allow for the start RPC and initial status read before the normal startup grace period.
    private fun scheduleSteamVrStartTimeout(delayMs: Long = 90_000L) {
        handler.removeCallbacks(expireSteamVrStart)
        if (steamVrSpatialGate.waiting) handler.postDelayed(expireSteamVrStart, delayMs)
    }

    internal fun steamVrStartReturned() = post { scheduleSteamVrStartTimeout(30_000L) }

    fun cancelSteamVrStart() {
        if (!::handler.isInitialized) {
            steamVrSpatialGate.cancel()
            return
        }
        post { cancelPreparedStart() }
    }

    private fun cancelPreparedStart() {
        val wasWaiting = steamVrSpatialGate.waiting
        steamVrSpatialGate.cancel()
        handler.removeCallbacks(expireSteamVrStart)
        handler.removeCallbacks(resumeSteamVrSpatial)
        updateSpatialMode()
        if (wasWaiting && !_state.value.vrActive) {
            resumePendingRestore()
            retryLostVrRestore()
        }
    }

    // A deferred restore may already be ahead of RUNNING in the glasses handler queue.
    private val queuedVrStarts = java.util.concurrent.atomic.AtomicInteger()

    fun setVrActive(on: Boolean, auto3d: Boolean = false) {
        if (!::handler.isInitialized) return
        if (on) queuedVrStarts.incrementAndGet()
        val posted = handler.post {
            if (on) queuedVrStarts.decrementAndGet()
            updateVrActive(on)
            if (on && auto3d && !vrStereoRequested && _state.value.can3d) {
                vrStereoRequested = true
                requestVrStereo()
            }
        }
        if (!posted && on) queuedVrStarts.decrementAndGet()
    }

    internal fun steamVrUnavailable(now: Long = SystemClock.uptimeMillis(), serverAlive: (SteamVr.Server?) -> Boolean? = {
        SteamVr.ownerRunning(it)
    }) = post {
        val current = _state.value
        if (!current.vrActive || current.viture?.supportsNative != true || queuedVrStarts.get() != 0) {
            vrUnavailableSince = null
            return@post
        }
        val since = vrUnavailableSince ?: now.also { vrUnavailableSince = it }
        // Frozen guests cannot answer polls, but their processes remain visible.
        if (now - since >= 30_000L) {
            vrUnavailableSince = null
            val alive = serverAlive(vrNativeDof?.server)
            if (queuedVrStarts.get() != 0) return@post
            if (alive == false) updateVrActive(false)
            else publish { it.copy(vrTrackingRecovery = alive == null && vrNativeDof?.temporary == true) }
        }
    }

    private fun updateVrActive(on: Boolean) {
        vrUnavailableSince = null
        val s = _state.value
        val manualAtExit = !on && pendingDisplay?.manual == true
        val trackingChanged = steamVrSpatialGate.setRunning(on, SystemClock.uptimeMillis())
        if (trackingChanged) {
            handler.removeCallbacks(expireSteamVrStart)
            handler.removeCallbacks(resumeSteamVrSpatial)
            steamVrSpatialGate.deadline?.let {
                Log.i(TAG, "SteamVR RUNNING; spatial resume scheduled at uptime ${it}ms")
                handler.postAtTime(resumeSteamVrSpatial, it)
            }
        }
        if (s.vrActive != on || s.vrTrackingRecovery) publish { it.copy(vrActive = on, vrTrackingRecovery = false) }
        if (on && s.viture?.nativeTracking == true) syncVitureTracking(s.viture)
        if (!on) {
            vrStereoRequested = false
            vrServers = emptyMap()
            nativeFallback = false
            if (hostTrial?.restore?.temporary == true) hostTrial = null
            vrNativeDof?.takeUnless { it === hostTrial?.restore }?.let { restoreNativeTracking(it) }
            if (s.vrActive) retryLostVrRestore()
        }
        if (s.vrActive == on) {
            if (trackingChanged) updateSpatialMode()
            return
        }
        val previous = GlassesDisplayModes.selected(_settings.value, s)
        val restore2d = !on && stopVrDisplay()
        val stereo = (s.sbs || modeState.pendingStereo) && !restore2d
        val selected = GlassesDisplayModes.selected(_settings.value, _state.value, stereo)
        if (!manualAtExit && pendingDisplay?.manual != true && s.canControl && s.usable && (restore2d ||
            (previous != selected && model?.resolutions?.isNotEmpty() == true)) &&
            !(on && _settings.value.auto3d && !s.sbs)) sendMode(stereo)
        updateSpatialMode()
    }

    fun set3d(on: Boolean) = post {
        val s = _state.value
        if (!s.canControl || (on && s.noSignal)) return@post
        if (on) {
            markSbsFailed(linkDevice?.productId, false)
            rememberSbs(GlassesState.SBS_UNKNOWN)
        }
        sendMode(on, manual = true)
    }

    internal fun restoreVitureDisplay(device: VitureDeviceState) = post {
        val state = _state.value
        if (state.viture !== device || state.vrActive || !state.canControl || device.busy ||
            device.selectedDisplayMode?.stereo != true) return@post
        sendMode(false, manual = true)
    }

    fun set3dForVr(on: Boolean) = post {
        val s = _state.value
        if (on) {
            if (!s.can3d) return@post
            requestVrStereo()
        } else if (stopVrDisplay() && s.canControl) {
            sendMode(false)
        }
    }

    private fun requestVrStereo() {
        val request = VrDisplayRequest(linkGeneration, SystemClock.uptimeMillis() + SBS_CONFIRM_MS)
        vrDisplayRequest = request
        startVrDisplay(request, 3)
    }

    private fun startVrDisplay(request: VrDisplayRequest, retries: Int) {
        if (request !== vrDisplayRequest) return
        vrDisplayRequest = null
        val state = _state.value
        fun retry(remaining: Int) {
            vrDisplayRequest = request
            handler.postDelayed({ startVrDisplay(request, remaining) }, 300)
        }
        val now = SystemClock.uptimeMillis()
        val selectedStereo = state.viture?.let { it.displaySelected && it.selectedDisplayMode?.stereo == true } == true
        if (pendingDisplay?.manual != true && (modeState.pendingStereo || state.sbs || selectedStereo)) {
            // Android can still report the old stereo width after a flat write succeeded.
            if (now < request.deadline && modeState.awaitingFlat(now)) retry(retries)
            return
        }
        val reopened = request.generation != linkGeneration
        val expected = request.owner
        if (now >= request.deadline || (reopened && expected == null)) {
            return reportMissingVrOwner()
        }
        if (pendingDisplay?.manual == true || (reopened && (link == null || !state.can3d))) return retry(retries)
        if (!state.can3d) return
        val owner = if (expected != null) lookupDisplayOwner(expected) else displayOwnerKey()
        if (expected != null && owner == null) return retry(retries)
        if (expected != null && owner != expected) return reportMissingVrOwner()
        val device = state.viture
        val sdk = link as? VitureDeviceLink
        if (sdk != null && (device == null || device.supportsNative &&
                (device.nativeModePending || device.displayModes.isEmpty()))) {
            if (expected == null) request.owner = owner
            retry(retries)
            if (now >= request.nextModeRead) {
                request.nextModeRead = now + 1_000L
                readVitureDevice(sdk)
            }
            return
        }
        if (!reopened && link is VitureDeviceLink && owner == null && retries > 0) return retry(retries - 1)
        sendMode(true, forVr = true, vrOwner = owner)
    }

    private fun reportMissingVrOwner() {
        val message = app.getString(R.string.viture_display_identity_unknown)
        publish { it.copy(viture = it.viture?.copy(error = message)) }
        Toast.makeText(app, message, Toast.LENGTH_LONG).show()
    }

    private fun stopVrDisplay(): Boolean {
        vrDisplayRequest = null
        if (pendingDisplay?.forVr == true) pendingDisplay = null
        val restore = modeState.stopVr()
        val pending = pendingDisplay?.takeIf { it.manual } ?: return restore
        if (pending.awaitingEvidence || (restore && pending.readbackExhausted)) {
            if (!pending.awaitingEvidence) pendingDisplay = pending.copy(awaitingEvidence = true)
            verifyPendingDisplay()
        }
        return false
    }

    internal fun retryVitureDisplayVerification(device: VitureDeviceState) = post {
        val state = _state.value
        if (state.viture !== device || state.vrActive || !state.canControl || device.busy) return@post
        verifyPendingDisplay()
    }

    private fun verifyPendingDisplay() {
        if (pendingDisplay?.awaitingEvidence != true && !modeState.verifyingVrDisplay) return
        val sdk = link as? VitureDeviceLink ?: return
        readVitureDevice(sdk)
        retryDisplayEvidence()
    }

    fun setBrightness(level: Int) = post {
        val s = _state.value
        if (!s.canControl || s.brightnessMax == 0) return@post
        val v = level.coerceIn(0, s.brightnessMax)
        if (link?.send(VitureProtocol.MSG_BRIGHTNESS, byteArrayOf(v.toByte(), 0)) == true && link !is XrealLink)
            publish { it.copy(brightness = v) }
    }

    fun setVolume(level: Int) = post {
        val s = _state.value
        if (!s.canControl || s.volumeMax == 0) return@post
        val v = level.coerceIn(0, s.volumeMax)
        if (link?.send(VitureProtocol.MSG_VOLUME, byteArrayOf(v.toByte(), 0)) == true) publish { it.copy(volume = v) }
    }

    fun setSunblock(on: Boolean) = post {
        update { it.copy(sunblock = on) }
        sendFilm(on)
    }

    fun setVitureTint(level: Int, generation: Long) = post(generation = generation) {
        val maximum = _state.value.viture?.filmMax?.takeIf { it > 0 } ?: return@post
        controlViture(VitureSdk.CONTROL_FILM, level.coerceIn(0, maximum).toFloat() / maximum)
    }

    internal fun setVitureControl(command: Int, value: Float = 0f, extra: Int = 0, generation: Long = linkGeneration) =
        postControl(generation = generation, requiresCommands = when (command) {
            VitureSdk.CONTROL_NATIVE_DOF, VitureSdk.CONTROL_NATIVE_MODE, VitureSdk.CONTROL_NATIVE_RECENTER,
            VitureSdk.CONTROL_CARINA_RESET, VitureSdk.CONTROL_CARINA_RECENTER, VitureSdk.CONTROL_IMU_RATE,
            VitureSdk.CONTROL_CARINA_AUTO_EXPOSURE, VitureSdk.CONTROL_CARINA_MANUAL_EXPOSURE,
            VitureSdk.CONTROL_DEFAULT_DISPLAY, VitureSdk.CONTROL_DISPLAY_BUTTON -> true
            else -> false
        }) { grant ->
            controlViture(command, value, extra, grant = grant)
        }

    internal fun restoreInterruptedTracking(device: VitureDeviceState) = postControl { grant ->
        val state = _state.value
        if (state.viture !== device || device.busy) return@postControl
        if (state.vrActive) {
            val pending = vrNativeDof ?: return@postControl
            if (!state.vrTrackingRecovery || !pending.temporary || pending.generation != linkGeneration ||
                queuedVrStarts.get() != 0 || device.nativeDof != 0) return@postControl
            val key = pending.key
            if (key == null || nativeRestoreKey() != key || savedNativeRestore(key) != pending.dof) {
                vitureError(-10)
                return@postControl
            }
            if (pending.linkRetryPending || grant?.isValid(app) == false) return@postControl
            nativeFallback = true
            restoreNativeTracking(pending, grant = grant)
            return@postControl
        }
        val saved = device.interruptedNativeDof ?: return@postControl
        if (queuedVrStarts.get() != 0 || device.nativeMode != 1 || device.nativeDof != 0) return@postControl
        val key = nativeRestoreKey() ?: return@postControl vitureError(-10)
        val recorded = savedNativeRestore(key)
        val pending = vrNativeDof
        if (recorded == saved && pending?.retryOffered == true && pending.key == key &&
            pending.dof == saved && pending.generation == linkGeneration) {
            restoreNativeTracking(pending, grant = grant)
            return@postControl
        }
        if (recorded != -saved) {
            vitureError(-10)
            return@postControl
        }
        controlViture(VitureSdk.CONTROL_NATIVE_DOF, saved.toFloat(), grant = grant)
    }

    fun setVitureNativeMode(native: Boolean, generation: Long = linkGeneration) = postControl(generation) { grant ->
        val tall = _state.value.height == 1200
        controlViture(VitureSdk.CONTROL_NATIVE_MODE, if (native) 1f else 0f,
            if (native) { if (tall) 0x34 else 0x31 } else { if (tall) 0x41 else 0x31 }, grant = grant)
    }

    private fun acceptManualDisplay(superseded: VrDisplayRequest? = vrDisplayRequest) {
        if (vrDisplayRequest === superseded) vrDisplayRequest = null
        modeState.manualDisplayAccepted()
    }

    fun setVitureDisplayMode(mode: Int, generation: Long = linkGeneration) = post(generation = generation) {
        val current = _state.value.viture ?: return@post
        if (current.displayModes.none { it.code == mode }) return@post
        if (current.nativeMode == 1) controlViture(VitureSdk.CONTROL_NATIVE_DISPLAY, mode.toFloat())
        else {
            val sdk = link as? VitureSdkLink ?: return@post
            val accepted = sdk.send(VitureProtocol.MSG_DISPLAY, byteArrayOf(mode.toByte()))
            if (accepted) {
                pendingDisplay = null
                acceptManualDisplay()
                readVitureDevice(sdk, current.copy(displaySelected = true, error = null))
                retryDisplayReadback(sdk)
                refresh()
            } else vitureError(-7)
        }
    }

    fun saveVitureDefaultDisplay(generation: Long) = postControl(generation) { grant ->
        val mode = (link as? VitureSdkLink)?.deviceDisplayMode() ?: return@postControl
        if (mode >= 0) controlViture(VitureSdk.CONTROL_DEFAULT_DISPLAY, mode.toFloat(), grant = grant) else vitureError(mode)
    }

    private fun vitureError(code: Int) = publish {
        it.copy(viture = it.viture?.copy(busy = false, error = app.getString(R.string.viture_control_failed, code)))
    }

    private fun settleNativeDisplay(readback: VitureDeviceState): VitureDeviceState {
        val local = pendingDisplay?.takeIf { it.manual && !it.inherited }
        val localResult = local != null && (readback.nativeMode == 0 ||
            (readback.nativeMode == 1 && readback.displayMode != null))
        val verifyingOwner = modeState.identityDeadline != null
        if (!localResult && verifyingOwner) {
            if (expireDisplayChoice()) {
                if (local == null && (modeState.vrOwnerKey == null || modeState.identityDeadline != null)) {
                    return readback.copy(error = app.getString(R.string.viture_display_identity_unknown))
                }
            } else {
                resumeDisplayChoice(returningDisplayOwners() ?: return readback)
            }
        }
        val clearError = readback.error != null && (readback.error == app.getString(R.string.viture_display_identifying) ||
            (verifyingOwner && modeState.identityDeadline == null && readback.error == app.getString(R.string.viture_display_identity_unknown)))
        val device = if (clearError) readback.copy(error = null) else readback
        val pending = pendingDisplay ?: return device
        if (pending.awaitingEvidence && pending.inherited) {
            val owner = modeState.vrOwnerKey ?: return device
            if (verifiedVrGeneration != linkGeneration || lookupDisplayOwner(owner) != owner) return device
            val manualOwner = pending.ownerKey?.let { lookupDisplayOwner(it) }
            if (manualOwner != null && manualOwner != pending.ownerKey) {
                pendingDisplay = null
                modeState.manualDisplayAccepted()
                return device
            }
        }
        if (pending.awaitingEvidence) {
            if (device.nativeMode == 0 || (device.nativeMode == 1 && device.selectedDisplayMode?.stereo == false && device.displayMode != pending.code)) {
                pendingDisplay = null
                modeState.manualDisplayAccepted()
                return device
            }
            if (device.nativeMode != 1 || device.selectedDisplayMode == null) return device
        }
        if (device.nativeMode == 0) {
            pendingDisplay = null
            if (pending.manual) resumePendingRestore()
            return device
        }
        if (device.nativeMode != 1 || device.selectedDisplayMode == null) {
            if (pending.manual && pending.inherited && verifiedVrGeneration == linkGeneration && modeState.vrOwnerKey != null) {
                pendingDisplay = pending.copy(awaitingEvidence = true)
                retryDisplayEvidence()
            }
            return device
        }
        pendingDisplay = null
        if (device.displayMode != pending.code) {
            if (pending.forVr && device.selectedDisplayMode?.stereo == false) modeState.manual()
            if (pending.manual) resumePendingRestore()
            return device
        }
        if (pending.manual && device.selectedDisplayMode?.stereo == true) vrDisplayRequest = null
        pending.onApplied()
        return device.copy(displaySelected = true, error = app.getString(R.string.viture_display_confirmed_tracking_failed))
    }

    private fun reconcileNativeDisplay(sdk: VitureDeviceLink, pending: PendingDisplay, retries: Int = 2) {
        val previous = _state.value.viture ?: return
        pendingDisplay = pending
        val actual = sdk.deviceValue(VitureSdk.VALUE_NATIVE_DISPLAY).takeIf { it.isFinite() && it >= 0 }?.toInt()
        val device = settleNativeDisplay(previous.copy(displayMode = actual, busy = false,
            error = app.getString(R.string.viture_display_unconfirmed)))
        publish { it.copy(viture = device, sbs = isStereoDisplay(it.width, device), switching3d = modeState.pendingStereo) }
        if (pendingDisplay !== pending) return
        if (retries > 0) {
            retryNativeDisplay(sdk, pending, retries - 1)
        } else if (pending.manual) {
            pendingDisplay = pending.copy(readbackExhausted = true, awaitingEvidence = modeState.restorePending)
            retryDisplayEvidence()
        }
    }

    private fun retryNativeDisplay(sdk: VitureDeviceLink, pending: PendingDisplay, retries: Int) {
        handler.postDelayed({
            if (link === sdk && pendingDisplay === pending && _state.value.viture?.nativeMode == 1) {
                reconcileNativeDisplay(sdk, pending, retries)
            }
        }, 300)
    }

    private enum class DofAction { USER, HOST, SUSPEND, RESTORE }

    private fun controlViture(command: Int, value: Float, extra: Int = 0, dofAction: DofAction = DofAction.USER,
        hostKey: String? = null, grant: AgentAccess.CommandGrant? = null): Boolean {
        if (grant?.isValid(app) == false) return false
        val sdk = link as? VitureDeviceLink ?: return false
        val old = _state.value.viture ?: return false
        if (!value.isFinite()) return false
        if (_state.value.vrActive && command == VitureSdk.CONTROL_NATIVE_DOF && value > 0 &&
            !(dofAction == DofAction.RESTORE && nativeFallback)) {
            vitureError(-10)
            return false
        }
        if (dofAction == DofAction.USER && (command == VitureSdk.CONTROL_NATIVE_DOF || command == VitureSdk.CONTROL_NATIVE_MODE)) {
            hostRequest++
            deferredHost = null
        }
        val explicitTracking = dofAction == DofAction.USER && (command == VitureSdk.CONTROL_NATIVE_DOF ||
            (command == VitureSdk.CONTROL_NATIVE_MODE && (value == 0f || currentHostTrial() != null ||
                vrNativeDof?.rollbackOnUnknown == true)))
        publish { it.copy(viture = old.copy(busy = true, error = null)) }
        val originReset = command == VitureSdk.CONTROL_CARINA_RESET || command == VitureSdk.CONTROL_CARINA_RECENTER
        val allowHandoff = command != VitureSdk.CONTROL_NATIVE_DOF
        val pause = originReset || command == VitureSdk.CONTROL_NATIVE_MODE || command == VitureSdk.CONTROL_NATIVE_DOF
        // Pausing the SDK poller can restore a different native mode, even if closing the IMU fails.
        fun readAfterFailure() {
            val previous = if (pause && old.supportsNative) {
                old.copy(nativeModePending = true, nativeDof = null, busy = false)
            } else old.copy(busy = false)
            readVitureDevice(sdk, previous, allowHandoff)
            if (pause && _state.value.viture?.nativeTrackingKnown == false)
                retryHostTrackingReadback(sdk, 2, allowHandoff, unknownOnly = true)
        }
        val pausePoll = pause && sdk.trackingEnabled
        if (pausePoll) {
            val paused = sdk.send(VitureProtocol.MSG_IMU, byteArrayOf(0))
            publish { it.copy(tracking = sdk.trackingEnabled && !sdkLossPending) }
            if (!paused) {
                readAfterFailure()
                vitureError(-10)
                return false
            }
        }
        var linkOnlyRestore: NativeRestore? = null
        if (dofAction != DofAction.USER) {
            val mode = sdk.deviceValue(VitureSdk.VALUE_NATIVE_MODE)
            // Only an acknowledged Off on this link can be rolled back without normal readback.
            val rollback = dofAction == DofAction.RESTORE && vrNativeDof?.let {
                it.rollbackOnUnknown && it.generation == linkGeneration && (it.key == null || it.key == nativeRestoreKey())
            } == true
            val liveDof = if (mode == 1f || (mode < 0f && rollback)) sdk.deviceValue(VitureSdk.VALUE_NATIVE_DOF) else null
            val anonymousHost = dofAction == DofAction.HOST && hostKey == null
            val dof = if (anonymousHost && !pausePoll && old.nativeTracking && liveDof != null && liveDof < 0f)
                old.nativeDof?.toFloat() else liveDof
            val active = dof == 1f || dof == 2f
            val suspendNative = dofAction != DofAction.RESTORE
            if (grant?.isValid(app) == false) {
                readAfterFailure()
                return false
            }
            if (mode == 0f || (suspendNative && dof == 0f) || (!suspendNative && active)) {
                if (mode < 0f) {
                    readAfterFailure()
                    return true
                }
                val verified = old.copy(nativeMode = mode.toInt(), nativeDof = dof?.toInt(),
                    nativeModePending = false, busy = false, error = null)
                readVitureDevice(sdk, verified, allowHandoff = false)
                return true
            }
            if (suspendNative && active) {
                // Stopping the IMU may have changed the mode since the last notification.
                val key = if (dofAction == DofAction.HOST) hostKey else nativeRestoreKey()
                val pending = NativeRestore(checkNotNull(dof).toInt(), linkGeneration, key,
                    temporary = dofAction == DofAction.SUSPEND,
                    server = if (dofAction == DofAction.SUSPEND) SteamVr.sceneServer(
                        File(app.filesDir, ".wayland-rt/droiddeck-steamvr/scene-focus.json")) else null)
                if (anonymousHost) linkOnlyRestore = pending
                else if (saveNativeRestore(pending)) vrNativeDof = pending
                else {
                    readAfterFailure()
                    vitureError(-10)
                    return false
                }
            } else if (dof != 0f && !(rollback && dof != null && dof < 0f)) {
                readAfterFailure()
                vitureError(-10)
                return false
            }
        }
        val explicitOff = explicitTracking && command == VitureSdk.CONTROL_NATIVE_DOF && value == 0f
        if (explicitTracking && !explicitOff && !stageNativeChoice()) {
            readAfterFailure()
            vitureError(-10)
            return false
        }
        val allowed = { grant?.isValid(app) != false }
        val rc = if (explicitOff) explicitNativeOff(sdk, allowed) else sdk.deviceControl(command, value, extra, allowed)
        if (rc == null) {
            if (hostKey != null) clearNativeRestore(key = hostKey)
            readAfterFailure()
            return false
        }
        if (command == VitureSdk.CONTROL_CARINA_RESET) SpatialTracking.invalidateOrigin(_settings.value.eyeHeightCm / 100f)
        val handoff = command == VitureSdk.CONTROL_NATIVE_MODE && value == 1f && !old.nativeTracking
        if (rc == 0) {
            if (dofAction == DofAction.HOST) {
                nativeFallback = false
                // Without a serial the trial can roll back only on this connection.
                linkOnlyRestore?.let { vrNativeDof = it }
            }
            if (dofAction == DofAction.SUSPEND || dofAction == DofAction.HOST) {
                vrNativeDof?.let { disabled ->
                    disabled.acknowledgedOff = true
                    disabled.rollbackOnUnknown = true
                    awaitHostPose(disabled)
                }
            }
            if (explicitTracking) nativeChoiceWithoutSerial = vrNativeDof == null && nativeRestoreKey() == null
            val choiceSaved = !explicitTracking || explicitOff || clearNativeRestore(accepted = true)
            if (command == VitureSdk.CONTROL_NATIVE_MODE || command == VitureSdk.CONTROL_NATIVE_DOF) trackingChoice++
            if (command == VitureSdk.CONTROL_NATIVE_DISPLAY || command == VitureSdk.CONTROL_NATIVE_MODE) pendingDisplay = null
            val next = when (command) {
                VitureSdk.CONTROL_NATIVE_DOF -> old.copy(nativeDof = value.toInt().takeIf { it in 1..2 })
                VitureSdk.CONTROL_DISPLAY_BUTTON -> old.copy(displayButtonEnabled = value != 0f)
                VitureSdk.CONTROL_DEFAULT_DISPLAY -> old.copy(defaultDisplay = value.toInt())
                VitureSdk.CONTROL_CARINA_AUTO_EXPOSURE -> old.copy(automaticExposure = true)
                VitureSdk.CONTROL_CARINA_MANUAL_EXPOSURE -> old.copy(automaticExposure = false,
                    exposureMs = value.coerceIn(0.01f, 8f), exposureGain = extra.coerceIn(0, 15))
                VitureSdk.CONTROL_NATIVE_MODE -> old.copy(nativeMode = value.toInt(), nativeDof = null,
                    nativeModePending = true, displayMode = extra, displaySelected = true)
                VitureSdk.CONTROL_NATIVE_DISPLAY -> old.copy(displayMode = null, displaySelected = true)
                else -> old
            }
            if (command == VitureSdk.CONTROL_CARINA_RECENTER) SpatialTracking.invalidateOrigin(_settings.value.eyeHeightCm / 100f)
            readVitureDevice(sdk, next.copy(busy = false, error = null), allowHandoff)
            if (command == VitureSdk.CONTROL_NATIVE_MODE && !handoff) retryHostTrackingReadback(sdk, 2, allowHandoff = true)
            else if (handoff || (command == VitureSdk.CONTROL_NATIVE_DOF && value == 0f)) retryHostTrackingReadback(sdk, 2)
            if (command == VitureSdk.CONTROL_FILM) update { it.copy(sunblock = null) }
            if (originReset) SpatialTracking.recenter(false)
            if (command == VitureSdk.CONTROL_NATIVE_MODE || command == VitureSdk.CONTROL_NATIVE_DISPLAY) {
                acceptManualDisplay()
                retryDisplayReadback(sdk)
                refresh()
            }
            if (!choiceSaved) vitureError(-10)
        } else if (command == VitureSdk.CONTROL_NATIVE_DISPLAY && rc == VitureSdk.NATIVE_DISPLAY_UNCONFIRMED) {
            val superseded = vrDisplayRequest
            reconcileNativeDisplay(sdk, PendingDisplay(value.toInt(), forVr = false, manual = true, ownerKey = displayOwnerKey()) {
                acceptManualDisplay(superseded)
            })
        } else {
            readAfterFailure()
            vitureError(rc)
        }
        updateImu()
        return rc == 0
    }

    private fun retryDisplayReadback(sdk: VitureDeviceLink, remaining: Int = 2) {
        fun incomplete() = link === sdk && pendingDisplay == null &&
            _state.value.viture?.let { it.displaySelected && it.selectedDisplayMode == null } == true
        if (remaining == 0 || !incomplete()) return
        handler.postDelayed({
            if (!incomplete()) return@postDelayed
            readVitureDevice(sdk)
            retryDisplayReadback(sdk, remaining - 1)
        }, 300)
    }

    private fun retryHostTrackingReadback(sdk: VitureDeviceLink, remaining: Int, allowHandoff: Boolean = false,
        unknownOnly: Boolean = false) {
        val device = _state.value.viture ?: return
        if (device.nativeTrackingKnown && (unknownOnly || allowHandoff || !device.nativeTracking)) return
        if (remaining == 0) {
            if (link === sdk && currentHostTrial() != null) vitureError(-10)
            return
        }
        val choice = trackingChoice
        handler.postDelayed({
            if (link !== sdk || choice != trackingChoice || _state.value.viture == null) return@postDelayed
            if (unknownOnly && _state.value.viture?.nativeTrackingKnown != false) return@postDelayed
            readVitureDevice(sdk, allowHandoff = allowHandoff)
            if (choice == trackingChoice) retryHostTrackingReadback(sdk, remaining - 1, allowHandoff, unknownOnly)
        }, 300)
    }

    private fun readVitureDevice(sdk: VitureDeviceLink, previous: VitureDeviceState? = _state.value.viture,
        allowHandoff: Boolean = true, width: Int = _state.value.width) {
        val readback = VitureDeviceState.read(sdk, previous, (model as? VitureProtocol.Model)?.family)
            .copy(linkGeneration = linkGeneration)
        if (link !== sdk) return
        // Retained values are for presentation only. Reconcile pending writes against this read.
        settleNativeChoice()
        val device = settleNativeDisplay(readback).retainingNativeTracking(previous).withTrackingRecovery()
        val stereo = isStereoDisplay(width, device)
        if (stereo) confirmStereo(linkDevice?.productId)
        publish { it.copy(viture = device, brightnessMax = device.brightnessMax ?: it.brightnessMax,
            volumeMax = device.volumeMax ?: it.volumeMax, hasSunblock = (device.filmMax ?: 0) > 0,
            width = width, sbs = stereo, switching3d = modeState.pendingStereo,
            sunblock = device.film?.let { voltage -> voltage > 0 } ?: it.sunblock) }
        syncVitureTracking(device, allowHandoff)
    }

    private fun nativeRestoreKey(source: UsbDevice? = linkDevice): String? {
        val device = source?.takeIf { it.vendorId == VitureProtocol.VENDOR_ID } ?: return null
        val serial = runCatching { device.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(serial.toByteArray())
        return "nativeRestore.${device.productId}.${VitureSpatialIdentity.fromSerialHash(hash) ?: return null}"
    }

    private fun settleNativeChoice() {
        if (!nativeChoiceWithoutSerial || vrNativeDof != null) return
        val key = nativeRestoreKey() ?: return
        if (clearNativeRestore(key = key)) nativeChoiceWithoutSerial = false
    }

    private fun VitureDeviceState.withTrackingRecovery(): VitureDeviceState {
        val key = if (nativeMode == 1 && nativeDof == 0) nativeRestoreKey() else null
        val saved = key?.let(::savedNativeRestore)
        val pending = vrNativeDof
        val mode = when {
            saved == -1 || saved == -2 -> -saved
            pending?.retryOffered == true && pending.key == key && pending.generation == Glasses.linkGeneration &&
                saved == pending.dof -> saved
            else -> null
        }
        return copy(interruptedNativeDof = mode)
    }

    private fun explicitNativeOff(sdk: VitureDeviceLink, allowed: () -> Boolean): Int? {
        val queued = vrNativeDof
        val key = queued?.key ?: nativeRestoreKey()
        val saved = key?.let(::savedNativeRestore) ?: 0
        if (queued == null && saved == 0) return sdk.deviceControl(VitureSdk.CONTROL_NATIVE_DOF, 0f, allowed = allowed)

        if (sdk.deviceValue(VitureSdk.VALUE_NATIVE_MODE) != 1f) return -10
        val dof = sdk.deviceValue(VitureSdk.VALUE_NATIVE_DOF)
        if (!allowed()) return null
        when (dof) {
            0f -> return if (clearNativeRestore(key = key)) 0 else -10
            1f, 2f -> Unit
            else -> return -10
        }
        // An interrupted Off cannot be distinguished from an accepted Off. Keep the prior
        // mode as a negative value for manual recovery only, never an automatic write.
        if (key != null && saved in 1..2 && !stageNativeChoice(key, saved, -saved)) return -10
        val rc = sdk.deviceControl(VitureSdk.CONTROL_NATIVE_DOF, 0f, allowed = allowed)
        if (rc == 0) {
            if (!clearNativeRestore(accepted = true, key = key)) Log.w(TAG, "Could not clear interrupted Off")
        } else if (saved in 1..2 && !saveNativeRestore(NativeRestore(saved, linkGeneration, key))) {
            Log.w(TAG, "Could not persist native tracking restore after rejected Off")
        }
        return rc
    }

    private fun saveNativeRestore(pending: NativeRestore): Boolean {
        val key = pending.key ?: return false
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = savedNativeRestore(key)
        if (prefs.edit().remove("$key.replacing").putInt(key, pending.dof).commit()) {
            vrServers = if (pending.server != null) vrServers + (key to pending.server) else vrServers - key
            return true
        }
        prefs.edit().apply { if (previous == 0) remove(key) else putInt(key, previous) }.apply()
        return false
    }

    private fun savedNativeRestore(key: String): Int {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getInt(key, prefs.getInt("$key.replacing", 0))
    }

    private fun stageNativeChoice(): Boolean {
        val key = vrNativeDof?.key ?: nativeRestoreKey() ?: return true
        val saved = savedNativeRestore(key)
        return saved !in 1..2 || stageNativeChoice(key, saved, saved)
    }

    private fun stageNativeChoice(key: String, saved: Int, staged: Int): Boolean {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.edit().apply { remove(key); putInt("$key.replacing", staged) }.commit()) return true
        prefs.edit().remove("$key.replacing").putInt(key, saved).apply()
        vitureError(-10)
        return false
    }

    private fun clearNativeRestore(accepted: Boolean = false, key: String? = vrNativeDof?.key ?: nativeRestoreKey()): Boolean {
        if (key != null) {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = savedNativeRestore(key)
            if (saved != 0 && !prefs.edit().remove(key).remove("$key.replacing").commit()) {
                // SharedPreferences updates its memory cache even when the disk write fails.
                if (accepted) {
                    vrNativeDof = null
                    hostTrial = null
                    prefs.edit().remove(key).remove("$key.replacing").apply()
                } else {
                    prefs.edit().remove("$key.replacing").putInt(key, saved).apply()
                    vitureError(-10)
                }
                return false
            }
        }
        vrNativeDof = null
        hostTrial = null
        return true
    }

    internal fun retryLostVrRestore(retry: Boolean = true, open: (UsbDevice) -> VitureDeviceLink? = {
        VitureSdkLink.open(usb, it, File(app.noBackupFilesDir, "viture"), listener = null)
    }) {
        val key = lostVrRestoreKey ?: return
        fun deferred() = link != null || _state.value.vrActive || queuedVrStarts.get() != 0 || steamVrSpatialGate.waiting
        if (deferred()) return
        val failed = failedSdkDevice
        val saved = savedNativeRestore(key)
        if (failed == null || saved !in 1..2) {
            lostVrRestoreKey = null
            return
        }
        fun owner(): UsbDevice? {
            val device = usb.deviceList[failed.deviceName]
            if (device == null || device.vendorId != failed.vendorId || device.productId != failed.productId) {
                lostVrRestoreKey = null
                return null
            }
            if (!usb.hasPermission(device)) return null
            val serialKey = nativeRestoreKey(device) ?: return null
            if (serialKey == key) return device
            lostVrRestoreKey = null
            return null
        }
        // A failed pose worker must stay stopped until the user retries tracking.
        runCatching {
            val controls = open(owner() ?: return@runCatching) ?: return@runCatching
            try {
                val mode = controls.deviceValue(VitureSdk.VALUE_NATIVE_MODE)
                val dof = if (mode == 1f) controls.deviceValue(VitureSdk.VALUE_NATIVE_DOF) else null
                if (owner() == null) return@runCatching
                if (savedNativeRestore(key) != saved || deferred()) return
                if (mode == 0f || dof == 1f || dof == 2f ||
                    (dof == 0f && controls.deviceControl(VitureSdk.CONTROL_NATIVE_DOF, saved.toFloat()) == 0)) {
                    if (clearNativeRestore(key = key)) lostVrRestoreKey = null
                    return
                }
            } finally {
                controls.close()
            }
        }.onFailure { Log.w(TAG, "VITURE tracking restore after pose loss failed", it) }
        if (retry && lostVrRestoreKey == key) {
            val generation = linkGeneration
            handler.postDelayed({
                if (generation == linkGeneration && lostVrRestoreKey == key) retryLostVrRestore(false, open)
            }, 300)
        }
    }

    private fun restoreNativeTracking(pending: NativeRestore, retries: Int = 2, grant: AgentAccess.CommandGrant? = null) {
        if (vrNativeDof !== pending || linkGeneration != pending.generation || (_state.value.vrActive && !nativeFallback)) return
        if (pending.linkRetryPending) return
        val choice = trackingChoice
        pending.retryOffered = false
        // A failed rollback can read Off once and lose readback before its next attempt.
        if (!pending.temporary || nativeFallback) pending.rollbackOnUnknown = pending.acknowledgedOff
        if (controlViture(VitureSdk.CONTROL_NATIVE_DOF, pending.dof.toFloat(), dofAction = DofAction.RESTORE, grant = grant)) {
            clearNativeRestore()
            return
        }
        val revoked = grant?.isValid(app) == false
        if (revoked && pending === vrNativeDof && _state.value.vrActive) {
            nativeFallback = false
            updateImu()
        }
        if (retries == 0 || revoked) {
            if (pending === vrNativeDof && pending.key != null && !_state.value.vrActive) {
                pending.retryOffered = true
                publish { it.copy(viture = it.viture?.withTrackingRecovery()) }
            }
            return
        }
        pending.linkRetryPending = pending.key == null
        handler.postDelayed({
            if (pending.generation != linkGeneration) return@postDelayed
            pending.linkRetryPending = false
            val device = _state.value.viture
            if (choice == trackingChoice || (pending.finishLoss == null && device?.nativeMode == 1 &&
                    device.nativeDof == 0 && !device.nativeModePending)) {
                restoreNativeTracking(pending, retries - 1, grant)
            }
            if (!pending.linkRetryPending) pending.finishLoss?.invoke()
        }, 300)
    }

    private fun syncVitureTracking(device: VitureDeviceState, allowHandoff: Boolean = true) {
        if (!device.nativeTrackingKnown) return
        vrNativeDof?.let {
            it.rollbackOnUnknown = false
            if (device.nativeMode != 1 || device.nativeDof != 0) it.acknowledgedOff = false
        }
        if (allowHandoff && device.supportsNative && vrNativeDof == null && !nativeChoiceWithoutSerial) {
            val key = nativeRestoreKey()
            val saved = key?.let(::savedNativeRestore)
            if (saved != null && saved in 1..2) {
                if (device.nativeMode == 1 && device.nativeDof == 0) {
                    val pending = NativeRestore(saved, linkGeneration, key, server = vrServers[key])
                    vrNativeDof = pending
                    if (!_state.value.vrActive) {
                        restoreNativeTracking(pending)
                        return
                    }
                    awaitHostPose(pending)
                } else clearNativeRestore()
            }
        }
        if (allowHandoff && _state.value.vrActive && !nativeFallback && device.nativeTracking) {
            controlViture(VitureSdk.CONTROL_NATIVE_DOF, 0f, dofAction = DofAction.SUSPEND)
            return
        }
        if (device.nativeTracking) {
            if (nativeHostTracking == null) nativeHostTracking = _settings.value.headTracking
            if (deferredHost == null && _settings.value.headTracking) update { it.copy(headTracking = false) }
        } else {
            deferredHost = null
            nativeHostTracking?.let { saved ->
                nativeHostTracking = null
                update { it.copy(headTracking = saved) }
            }
        }
        updateImu()
    }

    private fun enableHostTracking(screen: Boolean = false, readsLeft: Int = 3, grant: AgentAccess.CommandGrant? = null) {
        if (grant?.isValid(app) == false) return saveHostPreference(screen)
        val request = ++hostRequest
        if (link !is VitureDeviceLink) {
            update { it.copy(headTracking = true, gameOnGlasses = screen || it.gameOnGlasses,
                picture3d = if (screen) GlassesSettings.PICTURE_SCREEN else it.picture3d) }
            return
        }
        if (_state.value.viture?.nativeTrackingKnown == false) {
            val sdk = link as? VitureDeviceLink ?: return
            val screenRequest = screenChoice
            readVitureDevice(sdk, _state.value.viture?.copy(error = null), allowHandoff = false)
            if (link !== sdk || request != hostRequest) return
            if (_state.value.viture?.nativeTrackingKnown != true) {
                if (readsLeft == 1) vitureError(-10)
                else handler.postDelayed({
                    if (link === sdk && request == hostRequest && (!screen || screenChoice == screenRequest)) {
                        enableHostTracking(screen, readsLeft - 1, grant)
                    }
                }, 300)
                return
            }
        }
        val device = _state.value.viture
        val previous = _settings.value
        val savedHeadTracking = nativeHostTracking ?: previous.headTracking
        val next = previous.copy(headTracking = true, gameOnGlasses = screen || previous.gameOnGlasses,
            picture3d = if (screen) GlassesSettings.PICTURE_SCREEN else previous.picture3d)
        val previousRestore = vrNativeDof
        val key = previousRestore?.key ?: nativeRestoreKey()
        if (grant?.isValid(app) == false) return saveHostPreference(screen)
        if (device?.nativeTracking == true && !_state.value.vrActive && !hasPoseConsumer()) {
            // Setup can select host tracking before any view is ready to consume poses.
            val pending = deferredHost
            deferredHost = DeferredHost(linkGeneration, key,
                pending?.previous ?: previous.copy(headTracking = savedHeadTracking),
                if (screen) screenChoice else pending?.screen, grant)
            nativeHostTracking = true
            update { next }
            return
        }
        deferredHost = null
        if (device?.nativeTracking == true && key == null) {
            // Without a serial, a durable hardware restore could target a different pair.
            val suspended = nativeHostTracking
            nativeHostTracking = null
            if (!settingsEditor(next).commit() ||
                !controlViture(VitureSdk.CONTROL_NATIVE_DOF, 0f, dofAction = DofAction.HOST, grant = grant)) {
                nativeHostTracking = suspended
                if (grant?.isValid(app) == false) return saveHostPreference(screen)
                settingsEditor(previous.copy(headTracking = suspended ?: previous.headTracking)).apply()
                vitureError(-10)
                return
            }
        } else if (device?.nativeTracking == true && key != null) {
            if (!controlViture(VitureSdk.CONTROL_NATIVE_DOF, 0f, dofAction = DofAction.HOST, hostKey = key, grant = grant)) {
                if (grant?.isValid(app) == false) saveHostPreference(screen)
                return
            }
        }
        val saved = key?.let(::savedNativeRestore)
        val disabled = vrNativeDof?.takeIf { it !== previousRestore }
        val activeTrial = currentHostTrial()
        val trial = (disabled ?: activeTrial?.restore?.takeIf { it.temporary })?.let {
            HostTrial(it, previous.copy(headTracking = savedHeadTracking), screenChoice.takeIf { screen }, activeTrial?.poll)
        } ?: activeTrial
        if (key != null && saved != null && saved in 1..2) {
            val editor = settingsEditor(next).remove("$key.replacing")
            if (trial == null) editor.remove(key)
            if (!editor.commit()) {
                settingsEditor(previous.copy(headTracking = savedHeadTracking))
                    .remove("$key.replacing").putInt(key, saved).apply()
                disabled?.let { pending ->
                    // SteamVR must not immediately suspend the mode restored by this rollback.
                    if (_state.value.vrActive) nativeFallback = true
                    restoreNativeTracking(pending)
                }
                vitureError(-10)
                return
            }
        } else {
            val editor = settingsEditor(next)
            if (key != null && saved != null && saved < 0) {
                editor.remove(key).remove("$key.replacing")
                publish { it.copy(viture = it.viture?.copy(interruptedNativeDof = null)) }
            }
            editor.apply()
        }
        nativeChoiceWithoutSerial = key == null
        // Adopting a SteamVR suspension keeps its poll and deadline until the first pose.
        trial?.restore?.temporary = false
        hostTrial = trial
        vrNativeDof = trial?.restore
        if (nativeHostTracking != null) nativeHostTracking = true
        _settings.value = next
        updateImu()
    }

    fun setSbsSupport(support: Int) = post {
        val s = support.coerceIn(GlassesState.SBS_FAILS, GlassesState.SBS_WORKS)
        markSbsFailed(linkDevice?.productId, s == GlassesState.SBS_FAILS)
        rememberSbs(s)
    }
    fun setGameOnGlasses(on: Boolean) = post {
        if (!on) {
            screenChoice++
            vrDisplayRequest = null
        }
        val s = _state.value
        if (!on && s.canControl && (s.sbs || modeState.pendingStereo || pendingDisplay?.forVr == true)) {
            sendMode(false, manual = true)
        }
        update {
            it.copy(
                gameOnGlasses = on,
                picture3d = if (!on && it.picture3d == GlassesSettings.PICTURE_SCREEN)
                    GlassesSettings.PICTURE_AUTO else it.picture3d,
            )
        }
    }
    private fun postTrackingChoice(on: Boolean, generation: Long, screen: Boolean, bridge: Boolean = false) {
        val target = link
        val preferenceOnly = on && agentPreferenceOnly(target)
        val grant = if (on && target is VitureDeviceLink && !preferenceOnly) AgentAccess.requireCommandsForUiAction() else null
        post {
            val sameLink = generation == linkGeneration && link === target
            if (!bridge && !sameLink) return@post
            val allowHandoff = sameLink && !preferenceOnly && (!bridge || target != null)
            when {
                screen -> applyScreenTracking(on, allowHandoff, grant)
                !on -> disableHostTracking(updatePolling = sameLink)
                allowHandoff -> enableHostTracking(grant = grant)
                else -> saveHostPreference(screen = false)
            }
        }
    }

    fun set3dof(on: Boolean, generation: Long = linkGeneration) = postTrackingChoice(on, generation, screen = true)

    private fun agentPreferenceOnly(target: GlassesLink?): Boolean {
        if (target !is VitureDeviceLink || AgentAccess.commandsAllowedForUiAction()) return false
        val device = _state.value.viture ?: return false
        return device.nativeTrackingKnown && !device.nativeTracking
    }

    internal fun setAgent3dof(on: Boolean) = postTrackingChoice(on, linkGeneration, screen = true, bridge = true)

    private fun applyScreenTracking(on: Boolean, allowHandoff: Boolean, grant: AgentAccess.CommandGrant?) {
        if (!_state.value.supportsScreen3dof) return
        screenChoice++
        if (on && !allowHandoff) saveHostPreference(screen = true)
        else if (on) enableHostTracking(screen = true, grant = grant)
        else update { it.copy(picture3d = if (it.picture3d == GlassesSettings.PICTURE_SCREEN)
            GlassesSettings.PICTURE_AUTO else it.picture3d) }
    }
    fun setPositionalTracking(on: Boolean) = post {
        if (!_state.value.spatialConnected || _settings.value.positionalTracking == on) return@post
        update { it.copy(positionalTracking = on, handControllers = it.handControllers && on,
            joyConTracking = it.joyConTracking && on) }
        if (!on) SpatialTracking.setControllers(false, false)
        closeLink()
        refresh()
    }
    fun setHandControllers(on: Boolean) = post {
        val wanted = on && _settings.value.positionalTracking && _state.value.spatialConnected
        update { it.copy(handControllers = wanted, joyConTracking = it.joyConTracking && !wanted) }
        SpatialTracking.setControllers(wanted, _settings.value.joyConTracking)
    }
    fun setSteadyHandAim(on: Boolean) = post {
        update { it.copy(steadyHandAim = on) }
        SpatialTracking.setSteadyHandAim(on)
    }
    fun setJoyConTracking(on: Boolean) = post {
        val wanted = on && _settings.value.positionalTracking && _state.value.spatialConnected
        update { it.copy(joyConTracking = wanted, handControllers = it.handControllers && !wanted) }
        SpatialTracking.setControllers(_settings.value.handControllers, wanted)
    }
    fun setEyeHeight(cm: Int) = post { update { it.copy(eyeHeightCm = cm.coerceIn(50, 250)) } }
    fun setSpatialFloor() = SpatialTracking.setFloor(_settings.value.eyeHeightCm / 100f)
    fun restartSpatialTracking() = post {
        if (_state.value.spatialConnected && _settings.value.positionalTracking) { closeLink(); refresh() }
    }

    internal fun setAgentHeadTracking(on: Boolean) = postTrackingChoice(on, linkGeneration, screen = false, bridge = true)

    private fun saveHostPreference(screen: Boolean) {
        // A connection made after this preference request cannot authorize a device write.
        val native = nativeHostTracking != null || _state.value.viture?.nativeTracking == true
        if (native) nativeHostTracking = true
        update { it.copy(headTracking = !native, gameOnGlasses = screen || it.gameOnGlasses,
            picture3d = if (screen) GlassesSettings.PICTURE_SCREEN else it.picture3d) }
    }

    fun setHeadTracking(on: Boolean, generation: Long = linkGeneration) = postTrackingChoice(on, generation, screen = false)

    private fun disableHostTracking(updatePolling: Boolean) {
        hostRequest++
        deferredHost = null
        hostTrial = hostTrial?.let { it.copy(previous = it.previous.copy(headTracking = false)) }
        if (nativeHostTracking != null) nativeHostTracking = false
        update { it.copy(headTracking = false) }
        if (updatePolling) updateImu()
    }

    fun setAuto3d(on: Boolean) = post { update { it.copy(auto3d = on) } }
    fun setPicture3d(picture: Int) = post {
        screenChoice++
        update { it.copy(picture3d = picture.coerceIn(0, 2)) }
    }
    fun setScreenWidthDm(dm: Int) = post { update { it.copy(screenWidthDm = dm.coerceIn(5, 200)) } }
    fun setScreenDistanceDm(dm: Int) = post { update { it.copy(screenDistanceDm = dm.coerceIn(5, 200)) } }
    fun setVrFovDeg(deg: Int) = post { update { it.copy(vrFovDeg = deg.coerceIn(GlassesSettings.VR_FOV_MIN, GlassesSettings.VR_FOV_MAX)) } }

    fun outputHz(): Int = GlassesRendering.outputHz(_settings.value, _state.value)
    fun outputResolution(): GlassesResolution? = _state.value.viture?.takeIf { it.supportsNative }
        ?.selectedDisplayMode?.presentationResolution ?: GlassesDisplayModes.selected(_settings.value, _state.value)

    fun glassesDisplay(): Display? = _state.value.displayId.takeIf { it != Display.INVALID_DISPLAY }?.let { displays.getDisplay(it) }

    fun setPoseSink(s: PoseSink) {
        synchronized(this) { sink = s }
        post { updateImu() }
    }

    fun clearPoseSink(s: PoseSink) {
        synchronized(this) { if (sink === s) sink = null }
        post { updateImu() }
    }

    internal fun addPoseObserver(observer: PoseSink) {
        poseObservers.add(observer)
        post { updateImu() }
    }

    internal fun removePoseObserver(observer: PoseSink) {
        poseObservers.remove(observer)
        post { updateImu() }
    }

    fun simulate(seconds: Int, holdYaw: Double? = null, holdPitch: Double? = null): Boolean {
        val hold = holdYaw != null || holdPitch != null
        val t = Thread({
            val start = SystemClock.elapsedRealtimeNanos()
            val end = start + seconds * 1_000_000_000L
            while (SystemClock.elapsedRealtimeNanos() < end && simulating.get() === Thread.currentThread()) {
                val now = SystemClock.elapsedRealtimeNanos()
                val t = (now - start) / 1e9
                val yaw = if (hold) holdYaw ?: 0.0 else 40.0 * sin(t * 2 * Math.PI / 6.0)
                val pitch = if (hold) holdPitch ?: 0.0 else 15.0 * sin(t * 2 * Math.PI / 4.0)
                val roll = if (hold) 0.0 else 5.0 * sin(t * 2 * Math.PI / 5.0)
                val q = VitureProtocol.eulerZxy(roll.toFloat(), pitch.toFloat(), yaw.toFloat())
                deliver(q, now)
                SystemClock.sleep(4)
            }
            simulating.compareAndSet(Thread.currentThread(), null)
        }, "glasses-simulate")
        if (!simulating.compareAndSet(null, t)) return false
        t.start()
        return true
    }

    fun stopSimulation() {
        simulating.set(null)
    }

    fun status(): JSONObject {
        val s = _state.value
        val g = _settings.value
        val q = latest
        return JSONObject()
            .put("present", s.present).put("model", s.model).put("controllable", s.controllable)
            .put("permission", s.permission.name).put("connected", s.connected)
            .put("controlError", s.controlError ?: JSONObject.NULL)
            .put("experimental", s.experimental)
            .put("supportsScreen3dof", s.supportsScreen3dof)
            .put("supportsDisplayModeControl", s.supportsDisplayModeControl)
            .put("supportsSpatial", s.supportsSpatial)
            .put("vitureDetected", s.vitureDetected).put("vitureSdkAvailable", s.vitureSdkAvailable)
            .put("viture", s.viture?.let { device ->
                JSONObject().put("capabilities", device.capabilities)
                    .put("brightnessMax", device.brightnessMax ?: JSONObject.NULL)
                    .put("volumeMax", device.volumeMax ?: JSONObject.NULL)
                    .put("filmMax", device.filmMax ?: JSONObject.NULL).put("filmLevel", device.filmLevel ?: JSONObject.NULL)
                    .put("dutyCycle", device.dutyCycle ?: JSONObject.NULL)
                    .put("nativeMode", device.nativeMode ?: JSONObject.NULL).put("nativeDof", device.nativeDof ?: JSONObject.NULL)
                    .put("displayMode", device.displayMode ?: JSONObject.NULL).put("ultrawide", device.ultrawide)
                    .put("displayDistance", device.distance ?: JSONObject.NULL).put("displaySize", device.size ?: JSONObject.NULL)
                    .put("sideMode", device.side ?: JSONObject.NULL).put("imuRate", device.imuRate ?: JSONObject.NULL)
                    .put("imuRateMask", device.imuRateMask).put("cameraVid", device.cameraVid).put("cameraPid", device.cameraPid)
                    .put("automaticExposure", device.automaticExposure).put("exposureMs", device.exposureMs.toDouble())
                    .put("exposureGain", device.exposureGain).put("busy", device.busy).put("error", device.error ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
            .put("firmware", (link as? VitureSdkLink)?.firmware ?: JSONObject.NULL)
            .put("spatialSdk", (link as? VitureSdkLink)?.spatialDiagnostics()?.let {
                JSONObject().put("status",it[0]).put("callbackAgeMs",it[1]).put("cameraPoseDeltaMs",it[2])
            } ?: JSONObject.NULL)
            .put("spatial", SpatialTracking.diagnosticStatus())
            .put("supports30Hz", s.supports30Hz).put("vrActive", s.vrActive)
            .put("resolutions", JSONArray(s.resolutions.map { it.key }))
            .put("display", if (s.hasDisplay) JSONObject().put("id", s.displayId).put("width", s.width).put("height", s.height).put("hz", s.hz.toDouble()) else JSONObject.NULL)
            .put("sbs", s.sbs).put("deviceMode", glassesMode).put("switching3d", s.switching3d)
            .put("brightness", s.brightness).put("volume", s.volume)
            .put("brightnessMax", s.brightnessMax).put("volumeMax", s.volumeMax).put("sunblock", s.sunblock)
            .put("tracking", s.tracking).put("simulating", simulating.get() != null).put("imuPackets", imuPackets)
            .put("calibration", JSONObject().put("supported", _calibration.value.supported)
                .put("saved", _calibration.value.saved).put("phase", _calibration.value.phase.name)
                .put("progress", _calibration.value.progress))
            .put("badFrames", link?.badFrames ?: 0L)
            .put("pose", q?.let { JSONArray().put(it[0].toDouble()).put(it[1].toDouble()).put(it[2].toDouble()).put(it[3].toDouble()) } ?: JSONObject.NULL)
            .put("fovDeg", s.diagonalFovDeg.toDouble()).put("noSignal", s.noSignal).put("sbsSupport", s.sbsSupport)
            .put("settings", JSONObject().put("refreshHz", g.refreshHz).put("sbsHz", g.sbsHz).put("sunblock", g.sunblock ?: JSONObject.NULL)
                .put("gameOnGlasses", g.gameOnGlasses).put("headTracking", g.headTracking).put("auto3d", g.auto3d)
                .put("screen3dof", g.screen3dof)
                .put("resolution2d", g.resolution2d).put("resolution3d", g.resolution3d).put("resolutionVr", g.resolutionVr)
                .put("positionalTracking", g.positionalTracking).put("handControllers", g.handControllers)
                .put("joyConTracking", g.joyConTracking).put("eyeHeightCm", g.eyeHeightCm)
                .put("steadyHandAim", g.steadyHandAim)
                .put("picture3d", g.picture3d).put("screenWidthDm", g.screenWidthDm).put("screenDistanceDm", g.screenDistanceDm)
                .put("vrFovDeg", g.vrFovDeg))
    }

    fun recentFrames(): JSONArray = synchronized(frames) { JSONArray(frames.toList()) }

    fun sendRaw(msgId: Int, payload: ByteArray): Boolean {
        val l = link ?: return false
        return l.send(msgId, payload)
    }

    private fun postControl(generation: Long? = null, requiresCommands: Boolean = true,
        block: (AgentAccess.CommandGrant?) -> Unit) {
        // Compose invokes agent clicks synchronously. The glasses handler runs on a different thread.
        val grant = if (requiresCommands) AgentAccess.requireCommandsForUiAction() else null
        post(generation) {
            if (grant?.isValid(app) != false) block(grant)
        }
    }

    private fun post(generation: Long? = null, block: () -> Unit) {
        if (!::handler.isInitialized) return
        if (generation == null) handler.post(block)
        else handler.post { if (generation == linkGeneration) block() }
    }

    private fun publish(transform: (GlassesState) -> GlassesState) {
        val updated = transform(_state.value)
        val next = if (updated.vrTrackingRecovery && (updated.viture?.nativeDof != 0 ||
            vrNativeDof?.temporary != true || updated.linkGeneration != linkGeneration)) {
            updated.copy(vrTrackingRecovery = false)
        } else updated
        val waiting = next.viture != null && (pendingDisplay?.awaitingEvidence == true ||
            (modeState.verifyingVrDisplay && SystemClock.uptimeMillis() >= (modeState.identityDeadline ?: Long.MAX_VALUE)))
        _state.value = if (next.displayVerificationPending == waiting && next.linkGeneration == linkGeneration) next
            else next.copy(displayVerificationPending = waiting, linkGeneration = linkGeneration)
    }

    private fun update(transform: (GlassesSettings) -> GlassesSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        settingsEditor(next.copy(headTracking = nativeHostTracking ?: next.headTracking)).apply()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = intent.device() ?: pendingPermissionDevice
                    pendingPermissionDevice = null
                    Log.i(TAG, "USB permission ${if (granted) "granted" else "denied"}")
                    if (granted) {
                        markPermissionDenied(device, false)
                    } else {
                        if (device != null && isDeviceAttached(device)) markPermissionDenied(device, true)
                        publish { it.copy(permission = Permission.DENIED) }
                    }
                    refresh()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (intent.device()?.let { isGlassesVendor(it.vendorId) } == true) asked = false
                    refresh()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (intent.device()?.let { isGlassesVendor(it.vendorId) } == true) {
                    val detached = intent.device()
                    if (detached != null && detached.deviceName == pendingPermissionDevice?.deviceName) pendingPermissionDevice = null
                    if (detached == failedSdkDevice) {
                        failedSdkDevice = null
                        lostVrRestoreKey = null
                    }
                    if (detached == retriedSdkDevice) retriedSdkDevice = null
                    refresh()
                }
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) = refresh()
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == _state.value.displayId || displayId != Display.DEFAULT_DISPLAY) refresh()
        }
    }

    private fun refresh(ask: Boolean = false, directRecovery: UsbDevice? = null) {
        val devices = usb.deviceList.values.filter {
            it.vendorId == VitureProtocol.VENDOR_ID || deviceModel(it) != null
        }
        // Unplugging the glasses must allow a restart without executing an imported SDK.
        if (restoreSdkOnAttach && devices.any { it.vendorId == VitureProtocol.VENDOR_ID }) {
            restoreSdkOnAttach = false
            runCatching {
                VitureSdkImport.installedDirectory(app)?.let(VitureSdk::loadImported)
            }.onFailure { Log.w(TAG, "Could not restore imported VITURE SDK", it) }
        }
        val known = devices.mapNotNull { device ->
            deviceModel(device)?.let { device to it }
        }
        val namedViture = devices.firstOrNull { device ->
            device.vendorId == VitureProtocol.VENDOR_ID &&
                VitureProtocol.isGlassesProductName(runCatching { device.productName }.getOrNull())
        }
        val selected = known.firstOrNull { canOpenModel(it.second) } ?: known.firstOrNull()
        val device = selected?.first
        if (device != failedSdkDevice) {
            failedSdkDevice = null
            lostVrRestoreKey = null
        }
        if (device != retriedSdkDevice) retriedSdkDevice = null
        val detected = selected?.second
        val controllable = detected?.let(::canOpenModel) == true
        val permitted = controllable && device != null && (detected is XrealModel || usb.hasPermission(device))
        if (permitted) markPermissionDenied(device, false)
        val denied = controllable && device != null && !permitted && permissionDenied(device)
        val identity = device?.let {
            GlassesModeState.Device(it.productId, if (permitted) runCatching { it.serialNumber }.getOrNull() else null)
        }
        if (modeState.updateDevice(identity, SystemClock.uptimeMillis())) {
            pendingDisplay = null
            rememberSbs(if (identity != null && sbsFailed(identity.productId)) GlassesState.SBS_FAILS else GlassesState.SBS_UNKNOWN)
        }
        if (device == null || (linkDevice != null && linkDevice?.deviceName != device.deviceName)) closeLink()
        model = detected
        val display = findDisplay(devices.isNotEmpty())
        val mode = display?.mode
        val width = mode?.physicalWidth ?: 0
        val height = mode?.physicalHeight ?: 0
        if (controllable && device != null && !permitted && (ask || (!asked && !denied)) && _state.value.permission != Permission.ASKING) askPermission(device)
        if (device != null && permitted && link == null) openLink(device, width, device == directRecovery)
        if ((modeState.identityDeadline != null || pendingDisplay?.awaitingEvidence == true) && identity?.serial != null) {
            (link as? VitureDeviceLink)?.let { readVitureDevice(it, width = width) }
            retryDisplayEvidence()
        }
        val m = when (link) {
            is VitureV2Link -> VitureProtocol.model(VitureProtocol.PRO2_PRODUCT_ID, null)
            is VitureLink -> device?.let { VitureProtocol.model(it.productId, runCatching { it.productName }.getOrNull()) }
            else -> detected
        }
        model = m
        val sbsByDisplay = isStereoDisplay(width, _state.value.viture)
        val noSignal = display != null && width in 1 until 1280
        if (sbsByDisplay) confirmStereo(device?.productId)
        else if (modeState.observe(false, SystemClock.uptimeMillis()) == GlassesModeState.Confirmation.FAILED) {
            Log.w(TAG, "3D signal was not confirmed at ${width}x$height; restoring 2D")
            if (noSignal) markSbsFailed(device?.productId, true)
            rememberSbs(GlassesState.SBS_FAILS)
        }
        val present = device != null || display != null || namedViture != null
        if (!present) vrStereoRequested = false
        publish {
            it.copy(
                present = present,
                vitureDetected = namedViture != null || known.any { it.first.vendorId == VitureProtocol.VENDOR_ID } ||
                    display?.let { output -> output.name.contains("VITURE", ignoreCase = true) ||
                        displayName(output)?.contains("VITURE", ignoreCase = true) == true } == true,
                vitureSdkAvailable = VitureSdk.available,
                vitureUsbName = linkDevice?.deviceName,
                model = m?.name ?: namedViture?.let { runCatching { it.productName }.getOrNull() }
                    ?: display?.let(::displayName) ?: "VITURE",
                controllable = controllable,
                permission = when {
                    !controllable -> Permission.NONE
                    permitted -> Permission.GRANTED
                    it.permission == Permission.ASKING -> Permission.ASKING
                    denied -> Permission.DENIED
                    else -> Permission.NONE
                },
                connected = link?.ready == true,
                poseReadFailed = it.poseReadFailed && failedSdkDevice != null,
                poseRetryPending = it.poseRetryPending && failedSdkDevice != null,
                controlError = when {
                    m is VitureProtocol.Model && m.needsSdk && !VitureSdk.available -> app.getString(R.string.viture_sdk_required)
                    device == null || link?.ready == true -> null
                    else -> it.controlError
                },
                displayId = display?.displayId ?: Display.INVALID_DISPLAY,
                width = width, height = height, hz = mode?.refreshRate ?: 0f,
                sbs = sbsByDisplay,
                switching3d = modeState.pendingStereo,
                brightnessMax = it.viture?.brightnessMax ?: m?.brightnessMax ?: 8,
                volumeMax = it.viture?.volumeMax ?: m?.volumeMax ?: 8,
                sunblock = if (m is XrealModel || it.viture != null) it.sunblock else _settings.value.sunblock ?: it.sunblock,
                hardwareControls = m?.hardwareControls == true &&
                    (device?.vendorId == VitureProtocol.VENDOR_ID || m is XrealModel || m is RokidModel),
                supportsDisplayModeControl = m?.supportsDisplayModeControl == true,
                hasSunblock = it.viture?.let { device -> (device.filmMax ?: 0) > 0 } ?: (m?.hasSunblock == true),
                diagonalFovDeg = (link as? RayNeoLink)?.diagonalFovDeg ?: m?.diagonalFovDeg ?: 46f,
                tracking = it.tracking && link != null,
                noSignal = noSignal,
                sbs90 = m?.supportsSbs90(mode?.let { GlassesResolution(width / (if (sbsByDisplay) 2 else 1), height) }) == true,
                rates2d = displayRefreshRates(m, display),
                experimental = m is XrealModel || (m is VitureProtocol.Model && m.family == VitureProtocol.Family.PRO2 && !m.needsSdk),
                supportsScreen3dof = link?.hasImu == true,
                supports30Hz = display?.let(::supports30Hz) == true,
                supportsSpatial = (link as? VitureSdkLink)?.isCarina == true,
                resolutions = m?.resolutions?.takeIf { modes -> modes.isNotEmpty() }
                    ?: display?.supportedModes.orEmpty().filter { mode ->
                        mode.physicalWidth >= 1280 && (mode.physicalWidth >= 3000) == sbsByDisplay
                    }.map { mode -> GlassesResolution(mode.physicalWidth / (if (sbsByDisplay) 2 else 1), mode.physicalHeight) }
                        .distinct().sortedWith(compareBy({ size -> size.height }, { size -> size.width })),
            )
        }
        if (link != null) applyMode(force = false)
        scheduleModeCheck()
    }

    internal fun isGlassesVendor(vid: Int) = vid == VitureProtocol.VENDOR_ID || RayNeoModel.isVendor(vid) ||
        vid == XrealModel.VENDOR_ID || vid == RokidModel.VENDOR_ID

    internal fun isStereoDisplay(width: Int, device: VitureDeviceState?): Boolean = width >= 3000 &&
        if (device?.supportsNative == true) device.selectedDisplayMode?.stereo == true else device?.ultrawide != true

    internal fun supports30Hz(display: Display): Boolean {
        val current = display.mode
        return display.supportedModes.any {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight &&
                abs(it.refreshRate - 30f) < 0.5f
        }
    }

    internal fun displayRefreshRates(model: GlassesModel?, display: Display?): List<Int> {
        val fallback = model?.rates2d ?: listOf(60, 90, 120)
        if (model?.usesAndroidRefreshRates != true || display == null) return fallback
        val current = display.mode
        return display.supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }.mapNotNull { it.refreshRate.takeIf { rate -> rate.isFinite() && rate >= 59f }?.roundToInt() }
            .distinct().sorted().ifEmpty { listOf(60) }
    }

    private fun canOpenModel(m: GlassesModel): Boolean = m.controllable &&
        (m !is VitureProtocol.Model || !m.needsSdk || VitureSdk.available)

    internal fun deviceModel(device: UsbDevice): GlassesModel? {
        val name = runCatching { device.productName }.getOrNull()
        return if (device.vendorId == VitureProtocol.VENDOR_ID) {
            VitureSdk.marketName(device.productId)?.let(VitureProtocol::sdkModel)
                ?: VitureProtocol.model(device.productId, name)
        }
        else XrealModel.model(device.vendorId, device.productId)
            ?: RokidModel.model(device.vendorId, device.productId, name)
            ?: RayNeoModel.model(device.vendorId, device.productId, name)
    }

    internal fun isGlassesDisplayName(name: String) =
        name.contains("VITURE", ignoreCase = true) || RayNeoModel.isDisplay(name) || XrealModel.isDisplay(name) ||
            RokidModel.isDisplay(name)

    private fun findDisplay(usbPresent: Boolean): Display? {
        return selectGlassesDisplay(displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).toList(), usbPresent)
    }

    internal fun selectGlassesDisplay(displays: List<Display>, usbPresent: Boolean): Display? {
        val candidates = displays
            .filter { it.displayId != Display.DEFAULT_DISPLAY && it.flags and Display.FLAG_PRESENTATION != 0 }
        return candidates.firstOrNull { display ->
            isGlassesDisplayName(display.name) ||
                (Build.VERSION.SDK_INT >= 31 && display.deviceProductInfo?.let { product ->
                    product.name?.let(::isGlassesDisplayName) == true ||
                        RayNeoModel.isDisplayProduct(product.name, product.manufacturerPnpId, product.productId)
                } == true)
        }
            ?: candidates.singleOrNull()?.takeIf { usbPresent && unnamedPanel(it) }
    }

    private fun unnamedPanel(d: Display): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return d.deviceProductInfo?.name.isNullOrBlank()
    }

    private fun displayName(d: Display): String? {
        if (Build.VERSION.SDK_INT >= 31) d.deviceProductInfo?.name?.takeIf { it.isNotBlank() }?.let { return it }
        return d.name
    }

    private fun askPermission(device: UsbDevice) {
        asked = true
        pendingPermissionDevice = device
        publish { it.copy(permission = Permission.ASKING) }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags)
        runCatching { usb.requestPermission(device, pi) }.onFailure { Log.w(TAG, "requestPermission", it) }
    }

    private fun updateSpatialMode() {
        val current = link as? VitureSdkLink ?: return
        if (!current.ready || !current.isCarina || current.spatialEnabled ==
            steamVrSpatialGate.spatialEnabled(_settings.value.positionalTracking, SystemClock.uptimeMillis())) return
        val device = linkDevice
        closeLink()
        refresh()
        val resumed = link as? VitureSdkLink
        if (!current.spatialEnabled && resumed?.isCarina == true && resumed.spatialEnabled &&
            device != null && linkDevice?.deviceName == device.deviceName) SpatialTracking.recenter(false)
    }

    internal fun openVitureLink(device: UsbDevice, sdkAvailable: Boolean, openSdk: (Long) -> GlassesLink?,
        openV2: (Long) -> GlassesLink?, openLegacy: (Long) -> GlassesLink?): GlassesLink? {
        var candidate = linkGeneration
        val retry = failedSdkDevice == device && failedSdkDevice?.productId == device.productId
        fun sdk() = if (sdkAvailable) openSdk(++candidate) else null
        fun direct(): GlassesLink? {
            if (device.productId == VitureProtocol.PRO2_PRODUCT_ID) return openV2(++candidate)
            if (VitureProtocol.model(device.productId, null)?.needsSdk != false) return null
            return openLegacy(++candidate)
        }
        val preferDirect = retry && (device.productId == VitureProtocol.PRO2_PRODUCT_ID ||
            (retriedSdkDevice == device && retriedSdkDevice?.productId == device.productId))
        val opened = if (preferDirect) direct() ?: sdk()
            else sdk()?.also { if (retry) retriedSdkDevice = device } ?: direct()
        // Only the adopted reader may deliver callbacks queued during USB negotiation.
        linkGeneration = if (opened != null) candidate else candidate + 1
        return opened
    }

    private fun openLink(device: UsbDevice, width: Int, directOnly: Boolean) {
        val generation = ++linkGeneration
        val spatial = steamVrSpatialGate.spatialEnabled(_settings.value.positionalTracking, SystemClock.uptimeMillis())
        calibrationKey = calibrationStore.key(device.vendorId, device.productId,
            runCatching { device.serialNumber }.getOrNull(), model?.name.orEmpty())
        val l = if (device.vendorId == VitureProtocol.VENDOR_ID) {
            openVitureLink(device, !directOnly && VitureSdk.available, openSdk = { attempt ->
                Log.i(TAG, "opening VITURE SDK pid=0x%04X spatial=%s".format(device.productId, spatial))
                VitureSdkLink.open(usb, device, File(app.noBackupFilesDir, "viture"), sdkListener(attempt),
                    (model as? VitureProtocol.Model)?.family, spatial)
            }, openV2 = { VitureV2Link.open(usb, device, v2Listener(it)) },
                openLegacy = { VitureLink.open(usb, device, linkListener(it)) })
        } else if (model is XrealModel) {
            XrealLink.open(app, model as XrealModel, xrealListener(generation))
        } else if (model is RokidModel) {
            RokidLink.open(usb, device, rokidListener(generation))
        } else {
            val baseKey = calibrationKey!!
            val gtUsb = RayNeoProtocol.isGt(device.vendorId, device.productId)
            RayNeoLink.open(usb, device, rayNeoListener(generation)) { board ->
                calibrationStore.load(RayNeoCalibrationStore.profileKey(baseKey, gtUsb, board))
            }
        }
        val opened = l ?: run {
            linkGeneration++
            Log.w(TAG, "could not open ${device.deviceName}")
            publish { it.copy(controlError = app.getString(R.string.glasses_connection_failed)) }
            return
        }
        link = opened
        lostVrRestoreKey = null
        if (failedSdkDevice != device || failedSdkDevice?.productId != device.productId) failedSdkDevice = null
        if (opened is VitureSdkLink && opened.isCarina) SpatialTracking.connect(opened.sdkToken, linkGeneration,
            opened.spatialIdentity ?: runCatching { device.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }
                ?.let { "${device.vendorId}:${device.productId}:$it" },
            spatial, _settings.value.eyeHeightCm / 100f, _settings.value.handControllers,
            _settings.value.joyConTracking, _settings.value.steadyHandAim)
        else SpatialTracking.useLegacyTracking()
        _calibration.value = GlassesCalibrationState(supported = opened is RayNeoLink,
            saved = opened is RayNeoLink && calibrationKey?.let(calibrationStore::load) != null)
        linkDevice = device
        resumeDisplayChoice(returningDisplayOwners())
        glassesMode = 0
        autoModeSent = false
        Log.i(TAG, "opened ${model?.name} pid=0x%04X imu=%s".format(device.productId, opened.hasImu))
        publishOpenedLink(opened)
        if (opened is VitureSdkLink) readVitureDevice(opened, width = width)
        listOf(VitureProtocol.MSG_GET_BRIGHTNESS, VitureProtocol.MSG_GET_VOLUME, VitureProtocol.MSG_GET_DISPLAY).forEachIndexed { i, msg ->
            handler.postDelayed({ if (link === opened) opened.send(msg) }, VitureLink.COMMAND_GAP_MS * (i + 1))
        }
        handler.postDelayed({
            if (link !== opened) return@postDelayed
            _settings.value.sunblock?.let { sendFilm(it) }
            finishLinkInitialization(opened, 3)
        }, 300)
    }

    private fun publishOpenedLink(opened: GlassesLink) {
        val recovering = failedSdkDevice != null
        val waiting = recovering && (opened.hasImu || opened is VitureV2Link)
        publish { it.copy(connected = opened.ready, controlError = null,
            poseReadFailed = recovering, poseRetryPending = waiting) }
        if (!waiting) return
        val generation = linkGeneration
        // A healthy USB open can still yield only zero timestamps from the SDK.
        handler.postDelayed({
            if (generation == linkGeneration && link === opened && _state.value.poseRetryPending) {
                publish { it.copy(poseRetryPending = false, controlError = app.getString(R.string.tracking_recovery_read_error)) }
            }
        }, 10_000L)
    }

    private fun confirmRecoveredPose(generation: Long, poll: Any? = null) {
        if (!_state.value.poseReadFailed || simulating.get() != null) return
        post(generation = generation) {
            val current = link ?: return@post
            if (!_state.value.poseReadFailed || !current.ready || !current.hasImu) return@post
            if (current is VitureDeviceLink && (poll == null || poll !== recoveryPoll || !current.trackingEnabled)) return@post
            failedSdkDevice = null
            recoveryPoll = null
            publish { it.copy(poseReadFailed = false, poseRetryPending = false, controlError = null) }
        }
    }

    private fun finishLinkInitialization(opened: GlassesLink, attempts: Int) {
        if (link !== opened) return
        if (opened is VitureDeviceLink) {
            readVitureDevice(opened)
            val device = _state.value.viture
            if (attempts > 1 && device != null && (!device.nativeTrackingKnown ||
                    (device.supportsNative && device.selectedDisplayMode == null))) {
                handler.postDelayed({ finishLinkInitialization(opened, attempts - 1) }, 300)
            }
        }
        updateImu()
        applyMode(force = false)
    }

    private fun xrealListener(generation: Long) = object : XrealLink.Listener {
        override fun onReady() = post {
            if (generation != linkGeneration) return@post
            publish { it.copy(connected = true, controlError = null) }
            autoModeSent = false
            updateImu()
            applyMode(force = false)
        }
        override fun onValue(message: Int, value: Int) = post {
            if (generation != linkGeneration) return@post
            when (message) {
                VitureProtocol.MSG_GET_DISPLAY -> glassesMode = value
                VitureProtocol.MSG_BRIGHTNESS -> publish { it.copy(brightness = value) }
                VitureProtocol.MSG_FILM -> publish { it.copy(sunblock = value != 0) }
            }
        }
        override fun onPose(raw: ByteArray, pose: FloatArray, timeNs: Long) {
            if (generation != linkGeneration) return
            imuPackets++
            probe?.invoke(raw, pose)
            if (simulating.get() == null) deliver(pose, timeNs)
        }
        override fun onUnavailable(networkMissing: Boolean) = post {
            if (generation != linkGeneration) return@post
            publish { it.copy(connected = false, tracking = false,
                controlError = app.getString(if (networkMissing) R.string.glasses_xreal_network_missing else R.string.glasses_xreal_connection_failed)) }
        }
    }

    private fun rokidListener(generation: Long) = object : RokidLink.Listener {
        override fun onReady() = post {
            if (generation != linkGeneration) return@post
            publish { it.copy(connected = true, controlError = null) }
            updateImu()
            applyMode(force = false)
        }
        override fun onValue(message: Int, value: Int) = post {
            if (generation != linkGeneration) return@post
            when (message) {
                VitureProtocol.MSG_GET_DISPLAY -> glassesMode = value
                VitureProtocol.MSG_BRIGHTNESS -> publish { it.copy(brightness = value) }
            }
        }
        override fun onPose(raw: ByteArray, pose: FloatArray, timeNs: Long) {
            if (generation != linkGeneration) return
            imuPackets++
            probe?.invoke(raw, pose)
            if (simulating.get() == null) deliver(pose, timeNs)
        }
        override fun onLost() = post {
            if (generation != linkGeneration) return@post
            closeLink()
            refresh()
        }
    }

    private fun sdkListener(generation: Long) = object : VitureSdkLink.Listener {
        override fun onDeviceState(id: Int, value: Int) = post {
            if (generation != linkGeneration) return@post
            val current = _state.value.viture ?: return@post
            val sdk = link as? VitureDeviceLink ?: return@post
            val next = when (id) {
                2 -> {
                    val mode = sdk.deviceValue(VitureSdk.VALUE_NATIVE_MODE).takeIf { it == 0f || it == 1f }?.toInt()
                        ?: return@post
                    val enteringNative = mode == 1 && current.nativeMode != 1
                    val dof = when {
                        mode == 0 -> null
                        enteringNative -> sdk.deviceValue(VitureSdk.VALUE_NATIVE_DOF)
                            .takeIf { it == 0f || it == 1f || it == 2f }?.toInt()
                        else -> current.nativeDof
                    }
                    val display = if (mode == 1) sdk.deviceValue(VitureSdk.VALUE_NATIVE_DISPLAY).toInt() else sdk.deviceDisplayMode()
                    val next = settleNativeDisplay(current.copy(nativeMode = mode, nativeModePending = false,
                        nativeDof = dof, displayMode = display.takeIf { it >= 0 }))
                    if (display < 0 && mode == current.nativeMode) next.copy(displayMode = current.displayMode) else next
                }
                3 -> current.copy(film = value.toFloat() / (current.filmMax ?: 1).coerceAtLeast(1))
                4 -> {
                    val mode = sdk.deviceValue(VitureSdk.VALUE_NATIVE_MODE).toInt()
                    if (mode !in 0..1) return@post
                    val dof = if (mode == 1) sdk.deviceValue(VitureSdk.VALUE_NATIVE_DOF).toInt() else 0
                    if (dof !in 0..2) return@post
                    current.copy(nativeMode = mode, nativeModePending = false, nativeDof = dof)
                }
                5 -> current.copy(worn = value != 0)
                6 -> current.copy(distance = value)
                7 -> current.copy(size = value)
                else -> return@post
            }
            val reported = if (id == 2 || id == 4) next.withTrackingRecovery() else next
            publish { it.copy(viture = reported) }
            if (id == 4 || (id == 2 && (current.nativeModePending || current.nativeMode != next.nativeMode))) {
                if (current.nativeModePending || current.nativeMode != next.nativeMode || current.nativeDof != next.nativeDof)
                    trackingChoice++
                if (next.nativeTrackingKnown) syncVitureTracking(next)
                else {
                    if (sdk.trackingEnabled) {
                        sdk.send(VitureProtocol.MSG_IMU, byteArrayOf(0))
                        publish { it.copy(tracking = sdk.trackingEnabled && !sdkLossPending) }
                    }
                    retryHostTrackingReadback(sdk, 2, allowHandoff = true)
                }
            }
            if (id == 2) refresh()
        }
        override fun onSpatial(pose: FloatArray, timeNs: Long, valid: Boolean) {
            if (generation == linkGeneration) SpatialTracking.accept(pose, timeNs, generation, valid)
        }
        override fun onValue(msgId: Int, value: Int) = post {
            if (generation != linkGeneration) return@post
            when (msgId) {
                VitureProtocol.MSG_GET_DISPLAY -> glassesMode = value
                VitureProtocol.MSG_GET_BRIGHTNESS -> publish { it.copy(brightness = value) }
                VitureProtocol.MSG_GET_VOLUME -> publish { it.copy(volume = value) }
                VitureProtocol.MSG_FILM -> publish { it.copy(sunblock = value != 0) }
            }
        }
        override fun onPose(q: FloatArray, timeNs: Long, poll: Any?) {
            if (generation != linkGeneration) return
            confirmRecoveredPose(generation, poll)
            if (poll != null && hostTrial?.poll === poll) {
                post(generation = generation) {
                    val trial = currentHostTrial() ?: return@post
                    if (trial.poll !== poll || (link as? VitureDeviceLink)?.trackingEnabled != true) return@post
                    if (trial.restore.temporary) hostTrial = null
                    else if (!clearNativeRestore(key = trial.restore.key)) failHostTrial(trial)
                }
            }
            imuPackets++
            probe?.invoke(null, q)
            if (simulating.get() == null) deliver(q, timeNs)
        }
        override fun onLost() = post {
            if (generation != linkGeneration || sdkLossPending) return@post
            sdkLossPending = true
            recoveryPoll = null
            publish { it.copy(tracking = false, supportsScreen3dof = false) }
            val failed = linkDevice
            fun finishLoss() {
                lostVrRestoreKey = vrNativeDof?.takeIf { it.temporary && it.generation == generation }?.key
                failedSdkDevice = failed
                closeLink()
                publish { it.copy(poseReadFailed = true, controlError = app.getString(R.string.tracking_recovery_read_error)) }
                retryLostVrRestore()
                if (failed != null && failed == retriedSdkDevice && VitureProtocol.model(failed.productId, null)?.needsSdk == false)
                    refresh(directRecovery = failed)
            }
            val trial = currentHostTrial()
            if (trial != null) failHostTrial(trial, retries = if (trial.restore.key == null) 2 else 0)
            val pending = vrNativeDof
            // A timeout may already be retrying rollback on the only identifiable link.
            if (pending?.linkRetryPending == true && pending.generation == generation) {
                pending.finishLoss = ::finishLoss
                return@post
            }
            val key = pending?.key ?: return@post finishLoss()
            if (trial != null || !pending.temporary || pending.generation != generation ||
                key != nativeRestoreKey() || savedNativeRestore(key) != pending.dof) return@post finishLoss()
            nativeFallback = true
            restoreNativeTracking(pending, retries = 0)
            if (vrNativeDof !== pending) return@post finishLoss()
            val choice = trackingChoice
            handler.postDelayed({
                if (generation != linkGeneration) return@postDelayed
                if (choice == trackingChoice && vrNativeDof === pending && nativeFallback &&
                    key == nativeRestoreKey() && savedNativeRestore(key) == pending.dof) {
                    restoreNativeTracking(pending, retries = 0)
                }
                finishLoss()
            }, 300)
        }
    }

    private fun v2Listener(generation: Long) = object : VitureV2Link.Listener {
        override fun onReady() = post {
            if (generation != linkGeneration) return@post
            val current = link as? VitureV2Link ?: return@post
            publish { it.copy(connected = current.ready, supportsScreen3dof = current.hasImu,
                tracking = current.trackingActive, controlError = null) }
            updateImu()
        }
        override fun onValue(msgId: Int, value: Int) = post {
            if (generation != linkGeneration) return@post
            when (msgId) {
                VitureProtocol.MSG_GET_DISPLAY -> glassesMode = value
                VitureProtocol.MSG_GET_BRIGHTNESS -> publish { it.copy(brightness = value) }
                VitureProtocol.MSG_GET_VOLUME -> publish { it.copy(volume = value) }
            }
        }
        override fun onPose(raw: ByteArray, q: FloatArray, timeNs: Long) {
            if (generation != linkGeneration) return
            confirmRecoveredPose(generation)
            imuPackets++
            probe?.invoke(raw, q)
            if (simulating.get() == null) deliver(q, timeNs)
        }
        override fun onTracking(active: Boolean) = post {
            if (generation != linkGeneration) return@post
            val current = link as? VitureV2Link ?: return@post
            publish { it.copy(tracking = active && current.trackingActive) }
        }
        override fun onLost() = post {
            if (generation != linkGeneration) return@post
            closeLink()
            publish { it.copy(controlError = app.getString(R.string.glasses_connection_failed)) }
        }
    }

    private fun rayNeoListener(generation: Long) = object : RayNeoLink.Listener {
        override fun onDeviceInfo(boardId: Int, calibrationSaved: Boolean) = post {
            if (generation != linkGeneration) return@post
            val device = linkDevice ?: return@post
            val base = calibrationStore.key(device.vendorId, device.productId,
                runCatching { device.serialNumber }.getOrNull(), model?.name.orEmpty())
            calibrationKey = RayNeoCalibrationStore.profileKey(base,
                RayNeoProtocol.isGt(device.vendorId, device.productId), boardId)
            _calibration.value = _calibration.value.copy(saved = calibrationSaved)
            (link as? RayNeoLink)?.diagonalFovDeg?.let { fov -> publish { it.copy(diagonalFovDeg = fov) } }
        }
        override fun onCalibration(revision: Long, phase: CalibrationPhase, progress: Int) = post {
            if (generation != linkGeneration || revision != calibrationRevision) return@post
            if (phase != CalibrationPhase.IDLE && !_calibration.value.running) return@post
            _calibration.value = _calibration.value.copy(phase = phase, progress = progress)
            if (!_calibration.value.running) updateImu()
        }
        override fun onCalibrationSaved(revision: Long, value: RayNeoCalibration?) = post {
            if (generation != linkGeneration || revision != calibrationRevision) return@post
            if (value != null && !_calibration.value.running) return@post
            calibrationKey?.let { calibrationStore.save(it, value) }
            _calibration.value = _calibration.value.copy(saved = value != null)
        }
        override fun onReady() = post {
            if (generation == linkGeneration) {
                publish { it.copy(connected = true) }
                updateImu()
                applyMode(force = false)
            }
        }
        override fun onPose(raw: ByteArray, xyzw: FloatArray, timeNs: Long) {
            if (generation != linkGeneration) return
            imuPackets++
            probe?.invoke(raw, xyzw)
            if (simulating.get() == null) deliver(xyzw, timeNs)
        }
        override fun onLost() = post {
            if (generation != linkGeneration) return@post
            closeLink()
            refresh()
        }
    }

    private fun displayOwnerKey(): String? = nativeRestoreKey() ?: sdkDisplayOwner()

    private fun sdkDisplayOwner(): String? {
        val product = linkDevice?.productId ?: return null
        return (link as? VitureDeviceLink)?.displayIdentity?.let { "sdk.$product.$it" }
    }

    private data class DisplayOwners(val vr: String?, val manual: String?)

    private fun lookupDisplayOwner(expected: String) =
        if (expected.startsWith("sdk.")) sdkDisplayOwner() else nativeRestoreKey()

    private fun returningDisplayOwners(): DisplayOwners? {
        // The USB serial can become readable between the VR and manual writes.
        val vr = modeState.vrOwnerKey
        val manual = pendingDisplay?.takeIf { it.inherited }?.ownerKey
        val vrKey = vr?.let { lookupDisplayOwner(it) }
        verifiedVrGeneration = linkGeneration.takeIf {
            vr != null && vrKey == vr && (modeState.identityDeadline?.let { SystemClock.uptimeMillis() < it } != false)
        }
        if (vr != null && vrKey == null) return null
        val manualKey = if (manual == vr) vrKey else manual?.let { lookupDisplayOwner(it) ?: return null }
        return DisplayOwners(vrKey, manualKey)
    }

    private fun resumeDisplayChoice(owners: DisplayOwners?) {
        val verifying = modeState.identityDeadline != null
        if (expireDisplayChoice()) {
            retryDisplayEvidence()
            return
        }
        val inherited = pendingDisplay?.takeIf { it.inherited }
        if (modeState.missingVrOwner && inherited?.ownerKey == null) {
            val generation = linkGeneration
            post {
                if (generation == linkGeneration && _state.value.viture?.selectedDisplayMode?.stereo == true)
                    publish { it.copy(viture = it.viture?.copy(error = app.getString(R.string.viture_display_identity_unknown))) }
            }
        }
        modeState.linkOpened(owners?.vr ?: owners?.manual, SystemClock.uptimeMillis(), inherited?.ownerKey)
        if (modeState.identityDeadline != null) {
            retryDisplayIdentity(linkGeneration)
        } else if (inherited != null && (owners?.manual == null || owners.manual != inherited.ownerKey)) {
            pendingDisplay = null
            modeState.manualDisplayAccepted()
        } else if (verifying && pendingDisplay == null) resumePendingRestore()
        else retryDisplayEvidence()
    }

    private fun resumePendingRestore() {
        if (!modeState.restorePending) return
        // Any SDK read can establish identity. Finish publishing that read before restoring.
        val generation = linkGeneration
        post { if (generation == linkGeneration && modeState.restorePending) applyMode(force = false) }
    }

    private fun expireDisplayChoice(): Boolean {
        val deadline = modeState.identityDeadline ?: return false
        if (SystemClock.uptimeMillis() < deadline) return false
        val manual = pendingDisplay?.takeIf { it.inherited }
        val owner = modeState.vrOwnerKey
        val current = owner?.let(::lookupDisplayOwner)
        if (owner != null && current == null && (manual?.awaitingEvidence == true || modeState.verifyingVrDisplay)) {
            if (manual != null && !manual.awaitingEvidence) pendingDisplay = manual.copy(awaitingEvidence = true)
            publish { it.copy(viture = it.viture?.copy(error = app.getString(R.string.viture_display_identity_unknown))) }
            return true
        }
        if (manual == null && pendingDisplay == null && modeState.verifyingVrDisplay && owner != null && current == owner) {
            modeState.linkOpened(owner, SystemClock.uptimeMillis())
            resumePendingRestore()
            return true
        }
        if (manual != null) pendingDisplay = null
        val manualOwner = manual?.ownerKey?.let(::lookupDisplayOwner)
        if (manual != null && owner != null && current == owner &&
            (verifiedVrGeneration == linkGeneration || manual.awaitingEvidence) &&
            (manualOwner == null || manualOwner == manual.ownerKey)) {
            verifiedVrGeneration = linkGeneration
            // A missing manual identity cannot cancel a verified restore unless its display change applied.
            val sdk = link as? VitureDeviceLink
            val native = sdk?.deviceValue(VitureSdk.VALUE_NATIVE_MODE)
            val actual = if (native == 1f) sdk?.deviceValue(VitureSdk.VALUE_NATIVE_DISPLAY) else null
            val mode = VitureDeviceState.NATIVE_MODES.find { it.code.toFloat() == actual }
            if (native != 0f && mode == null) {
                modeState.linkOpened(owner, SystemClock.uptimeMillis())
                pendingDisplay = manual.copy(awaitingEvidence = true)
                return true
            }
            if (mode?.stereo == true && mode.code != manual.code) {
                modeState.linkOpened(owner, SystemClock.uptimeMillis())
                resumePendingRestore()
                return true
            }
        }
        modeState.manualDisplayAccepted()
        return true
    }

    private var evidenceRetry: PendingDisplay? = null

    private fun retryDisplayEvidence() {
        val pending = pendingDisplay?.takeIf { it.awaitingEvidence } ?: return
        val sdk = link as? VitureDeviceLink ?: return
        val generation = linkGeneration
        if (evidenceRetry === pending) return
        evidenceRetry = pending
        publish { it }
        fun retry(remaining: Int) {
            handler.postDelayed({
                if (evidenceRetry !== pending) return@postDelayed
                if (pendingDisplay === pending && link === sdk && generation == linkGeneration) {
                    readVitureDevice(sdk)
                    if (remaining > 1 && pendingDisplay === pending) {
                        retry(remaining - 1)
                        return@postDelayed
                    }
                }
                if (evidenceRetry === pending) evidenceRetry = null
            }, 1000)
        }
        retry(5)
    }

    private fun retryDisplayIdentity(generation: Long) {
        val deadline = modeState.identityDeadline ?: return
        handler.postAtTime({
            if (generation != linkGeneration || modeState.identityDeadline != deadline) return@postAtTime
            if (expireDisplayChoice()) {
                retryDisplayEvidence()
                if (pendingDisplay == null && modeState.vrOwnerKey == null) publish { it.copy(switching3d = false, viture = it.viture?.copy(
                    error = app.getString(R.string.viture_display_identity_unknown))) }
            } else {
                val owners = returningDisplayOwners()
                if (owners == null) retryDisplayIdentity(generation)
                else {
                    resumeDisplayChoice(owners)
                    (link as? VitureDeviceLink)?.let { readVitureDevice(it) }
                }
            }
        }, minOf(deadline, SystemClock.uptimeMillis() + 300))
    }

    private fun closeLink() {
        sdkLossPending = false
        val l = link ?: return
        recoveryPoll = null
        vrDisplayRequest?.takeIf { it.generation == linkGeneration && it.owner == null }?.owner = displayOwnerKey()
        settleNativeChoice()
        nativeChoiceWithoutSerial = false
        linkGeneration++
        // Retain the manual choice for same-unit readback, never the old link's scheduled work.
        if (modeState.missingVrOwner) modeState.captureVrOwner(displayOwnerKey())
        pendingDisplay = pendingDisplay?.takeIf { it.manual }?.let {
            it.copy(inherited = true, ownerKey = if (it.inherited) it.ownerKey else it.ownerKey ?: displayOwnerKey())
        }
        SpatialTracking.disconnect()
        link = null
        linkDevice = null
        calibrationKey = null
        _calibration.value = GlassesCalibrationState(phase = if (_calibration.value.running) CalibrationPhase.FAILED else CalibrationPhase.IDLE)
        glassesMode = 0
        l.close()
        nativeHostTracking?.let { saved -> update { it.copy(headTracking = saved) } }
        nativeHostTracking = null
        deferredHost = null
        vrNativeDof = null
        hostTrial = null
        nativeFallback = false
        publish { it.copy(connected = false, tracking = false, poseRetryPending = false,
            supportsScreen3dof = false, supportsSpatial = false, viture = null, vitureUsbName = null) }
        Log.i(TAG, "link closed")
    }

    private fun confirmStereo(productId: Int?) {
        modeState.observe(true, SystemClock.uptimeMillis())
        markSbsFailed(productId, false)
        rememberSbs(GlassesState.SBS_WORKS)
    }

    private fun rememberSbs(support: Int) {
        if (_state.value.sbsSupport == support) return
        publish { it.copy(sbsSupport = support) }
    }

    private fun sbsFailed(productId: Int): Boolean =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_SBS_FAILED, null)?.contains(productId.toString(16)) == true

    private fun markSbsFailed(productId: Int?, failed: Boolean) {
        if (productId == null || sbsFailed(productId) == failed) return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_SBS_FAILED, null).orEmpty()
        val id = productId.toString(16)
        prefs.edit().putStringSet(KEY_SBS_FAILED, if (failed) ids + id else ids - id).apply()
    }

    private fun permissionKey(device: UsbDevice): String = "${device.vendorId.toString(16)}:${device.productId.toString(16)}"

    private fun permissionDenied(device: UsbDevice): Boolean =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_PERMISSION_DENIED, null)?.contains(permissionKey(device)) == true

    private fun markPermissionDenied(device: UsbDevice?, denied: Boolean) {
        if (device == null || permissionDenied(device) == denied) return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(KEY_PERMISSION_DENIED, null).orEmpty()
        val id = permissionKey(device)
        prefs.edit().putStringSet(KEY_PERMISSION_DENIED, if (denied) ids + id else ids - id).apply()
    }

    private fun isDeviceAttached(device: UsbDevice): Boolean =
        usb.deviceList.values.any { it.deviceName == device.deviceName }

    private fun applyMode(force: Boolean) {
        val s = _state.value
        val m = model ?: return
        if (!s.canControl || !s.supportsDisplayModeControl) return
        if (modeState.restorePending) {
            if (s.vrActive || pendingDisplay?.manual == true) return
            sendMode(false)
            return
        }
        if (s.viture?.supportsNative == true || s.viture?.displaySelected == true) return
        if (!s.usable || s.sbs || modeState.pendingStereo) return
        val hz = _settings.value.refreshHz
        if (hz == 30 && GlassesRendering.native30HzAvailable(_settings.value, s)) return
        if (glassesMode == m.mode(hz, false, outputResolution())) return
        if (!force) {
            if (autoModeSent || SystemClock.uptimeMillis() - lastModeSentAt < 8_000) return
            val resolution = outputResolution()
            if (glassesMode == 0 && abs(s.hz - hz) < 1.5f &&
                (resolution == null || (s.width == resolution.width && s.height == resolution.height))) return
            autoModeSent = true
        }
        sendMode(false)
    }

    private fun sendMode(sbs: Boolean, preserveDisplayShape: Boolean = false, forVr: Boolean = false, manual: Boolean = false,
        vrOwner: String? = null, preference: GlassesSettings? = null) {
        if (!manual && modeState.identityDeadline != null) return
        val m = model ?: return
        if (!m.supportsDisplayModeControl) return
        if (preference == null && sbs && !_settings.value.gameOnGlasses) update { it.copy(gameOnGlasses = true) }
        val g = preference ?: _settings.value
        val resolution = GlassesDisplayModes.selected(g, _state.value, sbs)
        val mode = m.mode(if (sbs) g.sbsHz else g.refreshHz, sbs, resolution)
        val device = _state.value.viture
        val sdk = link as? VitureDeviceLink
        if (preference != null && sdk == null) return vitureError(-10)
        fun allowed() = manual || sbs || !modeState.restorePending ||
            (!steamVrSpatialGate.waiting && queuedVrStarts.get() == 0)
        val accepted = if (device?.supportsNative == true && sdk != null) {
            val current = if (preserveDisplayShape) device.selectedDisplayMode ?: return else null
            val candidates = device.displayModes.filter { it.stereo == sbs && it.ultrawide == (current?.ultrawide == true) }
            val sized = if (current != null) candidates.filter { it.width == current.width && it.height == current.height }
                else candidates.filter { it.height == (resolution?.height ?: _state.value.height) }.ifEmpty { candidates }
            val requestedHz = if (sbs) g.sbsHz else g.refreshHz
            val selected = sized.filter { it.hz <= requestedHz }.maxByOrNull { it.hz } ?: sized.minByOrNull { it.hz }
            if (selected == null) return vitureError(-10)
            // Unconfirmed writes can leave the saved resolution ahead of hardware readback.
            if (!preserveDisplayShape && preference == _settings.value && selected == device.selectedDisplayMode) return
            val result = sdk.writeDisplay(selected.code, device.nativeMode == 1, ::allowed) ?: return
            if (result != 0 && result != VitureSdk.NATIVE_DISPLAY_UNCONFIRMED) return vitureError(result)
            if (preference != null) update { if (sbs) g.copy(gameOnGlasses = true) else g }
            if (result == VitureSdk.NATIVE_DISPLAY_UNCONFIRMED) {
                // A stereo write can take effect before readback or a USB reconnect.
                val owner = vrOwner ?: displayOwnerKey()
                if (forVr) modeState.startVitureVr(owner)
                val superseded = vrDisplayRequest
                return reconcileNativeDisplay(sdk, PendingDisplay(selected.code, forVr, manual, owner) {
                    recordModeSent(mode, sbs, manual, superseded)
                })
            }
            val updated = device.copy(displayMode = selected.code, displaySelected = true,
                error = device.error?.takeUnless { preference != null ||
                    (manual && it == app.getString(R.string.viture_display_identity_unknown)) })
            publish { it.copy(viture = updated, sbs = isStereoDisplay(it.width, updated)) }
            true
        } else if (sdk != null) {
            sdk.writeDisplay(mode, false, ::allowed) == 0
        } else {
            allowed() && link?.send(VitureProtocol.MSG_DISPLAY, byteArrayOf(mode.toByte())) == true
        }
        if (accepted) {
            pendingDisplay = null
            if (forVr) {
                if (sdk != null || vrOwner != null) modeState.startVitureVr(vrOwner)
                else modeState.startVr()
            }
            recordModeSent(mode, sbs, manual)
            if (sdk != null && device?.supportsNative == true && device.nativeMode == 0) readVitureDevice(sdk)
        }
    }

    private fun recordModeSent(mode: Int, sbs: Boolean, manual: Boolean, superseded: VrDisplayRequest? = vrDisplayRequest) {
        if (manual) acceptManualDisplay(superseded)
        if (link is RayNeoLink) glassesMode = mode
        lastModeSentAt = SystemClock.uptimeMillis()
        modeState.sent(sbs, lastModeSentAt)
        publish { it.copy(switching3d = modeState.pendingStereo) }
        scheduleModeCheck()
    }

    private fun scheduleModeCheck() {
        handler.removeCallbacks(confirmMode)
        modeState.nextCheckAt?.let { at ->
            handler.postDelayed(confirmMode, (at - SystemClock.uptimeMillis()).coerceAtLeast(0))
        }
    }

    private fun sendFilm(on: Boolean) {
        if (!_state.value.canControl || !_state.value.hardwareControls || !_state.value.hasSunblock) return
        if (link?.send(VitureProtocol.MSG_FILM, byteArrayOf(if (on) 1 else 0)) == true && link !is XrealLink)
            publish { it.copy(sunblock = on) }
    }

    private fun awaitHostPose(pending: NativeRestore) {
        if (pending.temporary) hostTrial = HostTrial(pending, _settings.value, null)
        handler.postDelayed({
            currentHostTrial()?.takeIf { it.restore === pending }?.let { failHostTrial(it) }
        }, 10_000L)
    }

    private fun currentHostTrial() =
        hostTrial?.takeIf { it.restore === vrNativeDof && it.restore.generation == linkGeneration }

    private fun failHostTrial(trial: HostTrial, retries: Int = 2) {
        hostTrial = null
        if (_state.value.vrActive) nativeFallback = true
        if (!trial.restore.temporary) {
            val previous = trial.previous
            if (nativeHostTracking != null) nativeHostTracking = previous.headTracking
            update {
                if (trial.screen == screenChoice) it.copy(headTracking = previous.headTracking,
                    gameOnGlasses = previous.gameOnGlasses, picture3d = previous.picture3d)
                else it.copy(headTracking = previous.headTracking)
            }
        }
        restoreNativeTracking(trial.restore, retries)
        vitureError(-10)
    }

    private fun hasPoseConsumer() =
        sink != null || poseObservers.isNotEmpty() || probe != null || _calibration.value.running || SpatialTracking.enabled

    private fun updateImu() {
        val l = link ?: return
        if (!l.ready || sdkLossPending) return
        if (_state.value.viture?.nativeTrackingKnown == false) return
        val needed = hasPoseConsumer() && l.hasImu
        val pending = deferredHost
        if (needed && pending != null && l is VitureDeviceLink && _state.value.viture?.nativeTracking == true) {
            deferredHost = null
            if (pending.generation != linkGeneration) return
            val screen = pending.screen == screenChoice
            nativeHostTracking = pending.previous.headTracking
            update {
                if (screen) it.copy(headTracking = false, gameOnGlasses = pending.previous.gameOnGlasses,
                    picture3d = pending.previous.picture3d)
                else it.copy(headTracking = false)
            }
            if (pending.key != null && pending.key != nativeRestoreKey()) return vitureError(-10)
            return enableHostTracking(screen, grant = pending.grant)
        }
        val want = needed && _state.value.viture?.nativeTracking != true
        val trial = currentHostTrial()
        val needsPoll = want && trial != null && trial.poll == null
        if (l !is VitureV2Link && want == _state.value.tracking && !needsPoll) return
        if (want && nativeFallback && vrNativeDof != null) return
        // Readback can request polling before the host preference commit has finished.
        if (want && vrNativeDof?.temporary == false && trial == null) return
        val recovering = l is VitureDeviceLink && _state.value.poseReadFailed
        val poll = if (want && (trial != null || recovering)) Any() else null
        recoveryPoll = if (recovering) poll else null
        if (trial != null) hostTrial = trial.copy(poll = poll)
        val accepted = if (l is VitureDeviceLink) l.setImu(want, poll)
            else l.send(VitureProtocol.MSG_IMU, byteArrayOf(if (want) 1 else 0))
        if (poll != null && trial != null && l is VitureDeviceLink && (!accepted || !l.trackingEnabled)) {
            return failHostTrial(trial)
        }
        if (want && !accepted) {
            val pending = vrNativeDof
            if (_state.value.vrActive && l is VitureDeviceLink && !l.trackingEnabled &&
                pending?.temporary == true && pending.generation == linkGeneration) {
                // Restoring triggers readback and device events. Neither may start another handoff.
                nativeFallback = true
                restoreNativeTracking(pending)
                vitureError(-10)
            }
            return
        }
        if (want) l.send(VitureProtocol.MSG_IMU_RATE, byteArrayOf(VitureProtocol.IMU_RATE_240.toByte()))
        publish { it.copy(tracking = if (l is VitureV2Link) l.trackingActive else want) }
    }

    private fun linkListener(generation: Long) = object : VitureLink.Listener {
        override fun onFrame(frame: VitureProtocol.Frame) = post {
            if (generation != linkGeneration) return@post
            val line = "%s 0x%04X %s".format(
                when (frame.magic) { VitureProtocol.MAGIC_REPORT -> "FD"; VitureProtocol.MAGIC_COMMAND -> "FE"; else -> "FC" },
                frame.msgId, frame.payload.joinToString("") { "%02X".format(it) },
            )
            synchronized(frames) {
                frames.addLast(line)
                while (frames.size > 64) frames.removeFirst()
            }
            Log.i(TAG, "frame $line")
            onReport(frame)
        }

        override fun onImu(payload: ByteArray, timeNs: Long) {
            if (generation != linkGeneration) return
            imuPackets++
            probe?.invoke(payload, null)
            if (simulating.get() != null) return
            VitureProtocol.imuQuaternion(payload)?.let {
                confirmRecoveredPose(generation)
                deliver(it, timeNs)
            }
        }

        override fun onLost() = post {
            if (generation != linkGeneration) return@post
            closeLink()
            refresh()
        }
    }

    private fun deliver(q: FloatArray, timeNs: Long) {
        latest = q
        sink?.onPose(q[0], q[1], q[2], q[3], timeNs)
        poseObservers.forEach { it.onPose(q[0], q[1], q[2], q[3], timeNs) }
    }

    private fun onReport(frame: VitureProtocol.Frame) {
        val p = frame.payload
        val event = p.firstOrNull()?.toInt()?.and(0xFF) ?: return
        val answer = if (p.size >= 2 && event == 0) p[1].toInt() and 0xFF else null
        when (frame.msgId) {
            VitureProtocol.EVENT_DISPLAY -> {
                Log.i(TAG, "glasses switched to mode 0x%02X".format(event))
                glassesMode = event
            }
            VitureProtocol.EVENT_DISPLAY_STEP -> model?.modeForStep(event)?.let { mode ->
                Log.i(TAG, "glasses report mode 0x%02X".format(mode))
                glassesMode = mode
            }
            VitureProtocol.EVENT_BRIGHTNESS -> publish { it.copy(brightness = event) }
            VitureProtocol.EVENT_VOLUME -> publish { it.copy(volume = event) }
            VitureProtocol.MSG_GET_BRIGHTNESS, VitureProtocol.MSG_BRIGHTNESS -> answer?.let { v -> publish { it.copy(brightness = v) } }
            VitureProtocol.MSG_GET_VOLUME, VitureProtocol.MSG_VOLUME -> answer?.let { v -> publish { it.copy(volume = v) } }
            VitureProtocol.MSG_DISPLAY -> if (event != 0) {
                Log.w(TAG, "glasses refused display mode 0x%02X".format(p.getOrNull(1)?.toInt()?.and(0xFF) ?: 0))
                modeState.cancelPending()
                publish { it.copy(switching3d = false) }
                scheduleModeCheck()
            } else answer?.let { glassesMode = it }
            VitureProtocol.MSG_GET_DISPLAY -> answer?.let { v ->
                glassesMode = v
            }
        }
    }

    fun sampleImu(ms: Long): JSONObject {
        val raw = java.util.Collections.synchronizedList(mutableListOf<Pair<ByteArray?, FloatArray?>>())
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val began = SystemClock.elapsedRealtime()
        probe = { payload, pose -> val n = counter.incrementAndGet(); if (raw.size < 4 || n % 60 == 0) raw.add(payload?.copyOf() to pose?.copyOf()) }
        post { updateImu() }
        SystemClock.sleep(ms)
        probe = null
        post { updateImu() }
        val seconds = (SystemClock.elapsedRealtime() - began) / 1000.0
        val count = counter.get()
        val samples = JSONArray()
        synchronized(raw) {
            raw.forEach { (b, pose) ->
                val rayneo = b != null && RayNeoProtocol.classifyPacket(b) is RayNeoPacket.Sensor
                val q = pose ?: if (b == null || rayneo) null else VitureProtocol.imuQuaternion(b)
                samples.put(JSONObject()
                    .put("hex", b?.joinToString("") { "%02X".format(it) } ?: JSONObject.NULL)
                    .put("euler", if (b == null || b.size < 12 || rayneo || pose != null) JSONObject.NULL else JSONArray().put(VitureProtocol.beFloat(b, 0).toDouble()).put(VitureProtocol.beFloat(b, 4).toDouble()).put(VitureProtocol.beFloat(b, 8).toDouble()))
                    .put("quat", q?.let { JSONArray().put(it[0].toDouble()).put(it[1].toDouble()).put(it[2].toDouble()).put(it[3].toDouble()) } ?: JSONObject.NULL))
            }
        }
        return JSONObject().put("packets", count).put("rateHz", count / seconds).put("samples", samples)
    }

    private fun Intent.device(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") getParcelableExtra(UsbManager.EXTRA_DEVICE)

    private fun load(): GlassesSettings {
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return GlassesSettings(
            positionalTracking = p.getBoolean("positionalTracking", false),
            handControllers = p.getBoolean("handControllers", false),
            joyConTracking = p.getBoolean("joyConTracking", false),
            steadyHandAim = p.getBoolean("steadyHandAim", false),
            eyeHeightCm = p.getInt("eyeHeightCm", 160).coerceIn(50, 250),
            refreshHz = p.getInt("refreshHz", 120),
            sbsHz = p.getInt("sbsHz", 60),
            resolution2d = p.getString("resolution2d", "").orEmpty(),
            resolution3d = p.getString("resolution3d", "").orEmpty(),
            resolutionVr = p.getString("resolutionVr", "").orEmpty(),
            sunblock = if (p.contains("sunblock")) p.getBoolean("sunblock", false) else null,
            gameOnGlasses = p.getBoolean("gameOnGlasses", true),
            headTracking = p.getBoolean("headTracking", true),
            auto3d = p.getBoolean("auto3d", GlassesSettings().auto3d),
            picture3d = p.getInt("picture3d", GlassesSettings.PICTURE_AUTO),
            screenWidthDm = p.getInt("screenWidthDm", 20),
            screenDistanceDm = p.getInt("screenDistanceDm", 30),
            vrFovDeg = p.getInt("vrFovDeg", GlassesSettings.VR_FOV_DEFAULT).coerceIn(GlassesSettings.VR_FOV_MIN, GlassesSettings.VR_FOV_MAX),
        )
    }

    private fun settingsEditor(s: GlassesSettings) =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean("positionalTracking", s.positionalTracking)
            putBoolean("handControllers", s.handControllers)
            putBoolean("joyConTracking", s.joyConTracking)
            putBoolean("steadyHandAim", s.steadyHandAim)
            putInt("eyeHeightCm", s.eyeHeightCm)
            putInt("refreshHz", s.refreshHz)
            putInt("sbsHz", s.sbsHz)
            putString("resolution2d", s.resolution2d)
            putString("resolution3d", s.resolution3d)
            putString("resolutionVr", s.resolutionVr)
            s.sunblock?.let { putBoolean("sunblock", it) } ?: remove("sunblock")
            putBoolean("gameOnGlasses", s.gameOnGlasses)
            putBoolean("headTracking", s.headTracking)
            putBoolean("auto3d", s.auto3d)
            putInt("picture3d", s.picture3d)
            putInt("screenWidthDm", s.screenWidthDm)
            putInt("screenDistanceDm", s.screenDistanceDm)
            putInt("vrFovDeg", s.vrFovDeg)
        }
}
