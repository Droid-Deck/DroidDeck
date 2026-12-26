package com.droiddeck.launcher.session

import java.io.File
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

object SessionState {
    @Volatile
    var phase = SessionPhase.IDLE

    @Volatile
    var pageOpenedAt = 0L
        private set

    @Synchronized
    private fun markPage(at: Long, replacing: Long? = null) {
        if (replacing == null || replacing == pageOpenedAt) pageOpenedAt = at
    }

    fun pageClosed() = markPage(0L)

    fun openPage(now: Long, open: () -> Unit) {
        markPage(now)
        try {
            open()
        } catch (e: Exception) {
            markPage(0L, replacing = now)
            throw e
        }
    }

    @Volatile
    var sessionId: String? = null
        set(value) {
            field = value
            sessionIdListener?.invoke()
        }

    @Volatile
    var sessionIdListener: (() -> Unit)? = null

    @Volatile
    var lastTransitionAt = 0L

    @Volatile
    var failureCode: String? = null

    @Volatile
    var failureMessage: String? = null

    @Volatile
    var failureStatus: Int? = null

    @Volatile
    var logDirectory: File? = null

    @Volatile
    var eventsFile: File? = null

    @Volatile
    var guestPid = -1

    @Volatile
    var installing: String? = null

    @Volatile
    var installCancellation: com.droiddeck.launcher.core.Downloader.Cancellation? = null

    @Volatile
    var stopRequested = false

    @Volatile
    var gameLaunchPending = false

    /** Whether Android's child-process limit ended the last session. */
    @Volatile
    var endedByChildLimit = false

    /** A Steam start asked for again under that limit: the launcher takes it through its fix page. */
    @Volatile
    var limitedRetry: android.content.Intent? = null

    val closing: Boolean
        get() = running && stopRequested

    val startLock = Any()
    val launchLock = Any()

    private data class ThawState(
        val running: Boolean = false,
        val endListener: ((Int) -> Unit)? = null,
        val slot: String? = null,
    ) {
        val launcherSlot get() = slot?.takeUnless { running || endListener != null }
    }

    private val thawState = MutableStateFlow(ThawState())
    internal val launcherThawSlot = thawState.map { it.launcherSlot }

    var running: Boolean
        get() = thawState.value.running
        set(value) { thawState.update { it.copy(running = value) } }

    var endListener: ((Int) -> Unit)?
        get() = thawState.value.endListener
        set(value) { thawState.update { it.copy(endListener = value) } }

    var autoThawSlot: String?
        get() = thawState.value.slot
        set(value) { thawState.update { it.copy(slot = value) } }

    fun consumeAutoThawSlot(): String? = thawState.getAndUpdate { it.copy(slot = null) }.slot

    internal fun consumeLauncherThawSlot(): String? = thawState.getAndUpdate {
        if (it.launcherSlot == null) it else it.copy(slot = null)
    }.launcherSlot

    /** Zoom level retained across activity recreation for the active session. */
    @Volatile
    var gameZoom = 1.0f
    @Volatile
    var activityDisplayId = 0
    @Volatile
    var runtimeDriver: String? = null
    var micAvailable by mutableStateOf(false)
    var micEnabled by mutableStateOf(false)
    var suspended by mutableStateOf(false)
    var resumeRequested by mutableStateOf(false)
    var resuming by mutableStateOf(false)
    /** A freeze has begun and has not finished; it already chose which processes it stops. */
    @Volatile var suspending = false
    var resumeFailures by mutableIntStateOf(0)
    var resumeFailed by mutableStateOf(false)
    var manualPause by mutableStateOf(false)
    /** The session is being saved to storage (SessionSnapshots). */
    var savingSnapshot by mutableStateOf(false)
    var automaticSnapshot by mutableStateOf(false)

    /** How far the save has got, 0..1, and whether it finished (until the session it ended is gone). */
    var snapshotProgress by mutableStateOf(0f)
    var snapshotSealed by mutableStateOf(false)
    /** The session's screen, while it is up: asked to save, it takes the session's picture and then saves. */
    @Volatile var freezeScreen: (() -> Unit)? = null
    /** Saves to storage that have finished, and why the last one failed (null when it worked). */
    var snapshotSaves by mutableIntStateOf(0)
    @Volatile var snapshotFailure: String? = null
    /** The running session can be saved to storage: it started with snapshots on, or from a snapshot. */
    var snapshotsOn by mutableStateOf(false)
    @Volatile var pipActive = false
    @Volatile
    var program: String? = null
    @Volatile
    var programArgs: List<String> = emptyList()
    @Volatile
    var gameId: String? = null
    @Volatile
    var steamUi: String? = null
    @Volatile
    var steamUrl: String? = null
    @Volatile
    var steamClientArch: String? = null
    var steamVr by mutableStateOf(false)
    @Volatile
    var relaunch: android.content.Intent? = null
    @Volatile
    private var relaunchSessionId: String? = null
    @Volatile
    private var relaunchStopRequested = false

    fun queueRelaunch(intent: android.content.Intent) {
        synchronized(this) {
            relaunch = intent
            relaunchSessionId = sessionId
            relaunchStopRequested = false
        }
    }

    fun confirmRelaunchStop() {
        synchronized(this) {
            relaunchStopRequested = relaunch != null && relaunchSessionId == sessionId
        }
    }

    fun takeRelaunch(): android.content.Intent? = synchronized(this) {
        val next = relaunch
        val valid = relaunchStopRequested && relaunchSessionId == sessionId
        relaunch = null
        relaunchSessionId = null
        relaunchStopRequested = false
        next.takeIf { valid }
    }

    fun clearRelaunch() {
        synchronized(this) {
            relaunch = null
            relaunchSessionId = null
            relaunchStopRequested = false
        }
    }

    @JvmStatic var hdr = false

    @JvmStatic var hdrCapable = false

    @JvmStatic var hdrDisplay = false

    @Volatile private var deckPadValue = false
    @JvmStatic var deckPad: Boolean
        get() = deckPadValue
        set(value) {
            if (deckPadValue == value) return
            deckPadValue = value
            deckPadListener?.invoke()
        }

    @Volatile var deckPadListener: (() -> Unit)? = null

    @Volatile var padBridge: com.droiddeck.launcher.input.PadBridge? = null

    @Volatile var secondScreenMode = com.droiddeck.launcher.input.SecondScreenMode.NONE
    @Volatile var bottomMenu = false
    @Volatile var secondScreenDisplay = -1
    /** The game whose own controls apply now, keyed like its other per-game session settings. */
    @Volatile var inputGame: String? = null
    /** Whether control edits made in a game go to the shared profile; every session starts with edits for the game alone. */
    @Volatile var inputForAllGames = false
    @Volatile var secondScreenAutoOpened = false
    @Volatile var secondScreenProvisional = false
    @Volatile var secondScreenAutomatic = false
    @Volatile var gameOnBottom = false

    @Volatile var steamLibraryMounts: Map<String, java.io.File> = emptyMap()

    @Volatile
    var mode = "steam"

    @Volatile
    var output = SessionDisplay.Output(Pair(1920, 1080))

    var outputSize: Pair<Int, Int>
        get() = output.size
        set(value) { output = SessionDisplay.Output(value) }

    @Volatile
    var followScales: Pair<Float?, Float?> = null to null

    @Volatile
    var followScreen = false
    var followScale = 1f

    @Volatile
    var refreshHz: Float = 60f

    @Volatile
    var upscaleRatio: Float = 0f

    @Volatile
    var fpsLimit: Int = 0

    val noSteam: Boolean
        get() = (mode == SessionService.MODE_RUN &&
            program in setOf(NoSteamLaunch.PROTON_RUN, NoSteamLaunch.EPIC, NoSteamLaunch.BATTLENET)) ||
            mode == SessionService.MODE_DESKTOP

    @Volatile
    var firstFrameSeen = false

    @Volatile
    var logFile: File? = null

    @Volatile
    var fakeInputDir: File? = null

    var closeEndedScreen: (() -> Unit)? = null

    fun notifyEnded(status: Int) {
        endListener?.invoke(status)
    }
}

enum class SessionPhase {
    IDLE,
    PREPARING,
    INSTALLING_RUNTIME,
    STARTING_COMPOSITOR,
    STARTING_GUEST,
    STARTING_STEAM,
    READY,
    SUSPENDED,
    STOPPING,
    FAILED,
}
