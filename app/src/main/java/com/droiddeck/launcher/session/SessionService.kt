package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.frontend.SteamInputOverride
import com.droiddeck.launcher.gpu.LinuxVulkanDriver
import com.droiddeck.launcher.gpu.LinuxVulkanDriverManager
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.hud.HudMetrics

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.hardware.display.DisplayManager
import android.view.Display
import android.util.Log
import android.widget.Toast
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.audio.DirectAudioRelayComponent
import com.droiddeck.launcher.audio.PulseAudioComponent
import com.droiddeck.launcher.core.CpuCores
import com.droiddeck.launcher.core.DeviceReport
import com.droiddeck.launcher.core.HostEnvironment
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.SessionLogCapture
import com.droiddeck.launcher.core.NetworkReport
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.frontend.GameLaunchLink
import com.droiddeck.launcher.input.FakeInputWriter
import com.droiddeck.launcher.input.SteamControllerBle
import com.droiddeck.launcher.npu.NpuGuestBridge
import com.droiddeck.launcher.runtime.BwrapSpawner
import com.droiddeck.launcher.runtime.LinuxNetworkLinkComponent
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.runtime.ProotFastPath
import com.droiddeck.launcher.runtime.UserApps
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class SessionService : Service() {
    override fun attachBaseContext(newBase: android.content.Context) =
        super.attachBaseContext(com.droiddeck.launcher.core.AppLanguage.wrap(newBase))

    private val components = java.util.concurrent.CopyOnWriteArrayList<SessionPart>()
    private var deckBinds: List<String> = emptyList()
    private var inputSysfs: InputSysfsComponent? = null
    private val stopLock = Any()
    private var npuBridge: NpuGuestBridge? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var sessionPid = -1
    private val auxiliaryProcesses = HashMap<Int, Long>()
    private val auxiliaryProcessesLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var suspendController: SessionSuspendController? = null
    private val steamDownloadMonitor = SteamDownloadMonitor()
    private val downloadMonitorExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "steam-download-monitor").apply { isDaemon = true } }
    private var downloadMonitorTask: Runnable? = null
    private var downloadActive = false
    // Leaving Never mid-download starts the watch with no answer yet; suspending before it would cut the download.
    private var downloadFirstPollPending = false
    private var clientInstallActive = false
    private var steamLibraryMounts: Map<String, File>
        get() = SessionState.steamLibraryMounts
        set(value) { SessionState.steamLibraryMounts = value }
    private var suspendDownloadNow = false
    private var suspendPolicy = SessionPrefs.SUSPEND_MANUAL
    private var steamDownloadsInBackground = false
    private var activityVisible = true
    private var activityDisplayId = Display.DEFAULT_DISPLAY
    private var xrActivityVisible = false
    private var signInHold = false
    private var signInNeedsSession = false
    private val browserHandoff = BrowserHandoff(BROWSER_HANDOFF_TIMEOUT_MS)
    private val browserHandoffExpired = Runnable {
        suspendAttemptFailed = false
        updateSuspendPolicy()
    }
    private val hasVisibleSurface get() = browserHandoff.active(SystemClock.elapsedRealtime()) || !SessionVisibilityPolicy.isHidden(
        activityStarted = activityVisible || signInHold,
        defaultDisplayOn = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: screenOn,
        activityOnDefaultDisplay = activityDisplayId == Display.DEFAULT_DISPLAY,
        activityDisplayOn = activityDisplayOn(),
        xrActivityVisible = xrActivityVisible,
    )
    private var screenOn = true
    private var sessionDisplayId = Display.DEFAULT_DISPLAY
    private var manualPauseRequested = false
    private var manualHold = false
    private var steamSleepToken: String? = null
    private var nativeSleepToken: String? = null
    private var nativeSleepReady = false
    private var nativeSleepFallback = false
    private var nativeSleepIdle = false
    private var nativeSleepTimeout: Runnable? = null
    private var suspendOperationPending = false
    private var pipTask = false
    private var suspendAttemptFailed = false
    private var refreezeAudioOnly = false
    private val resumeRecovery = SuspendRecovery()
    private val retryResume = Runnable { updateSuspendPolicy() }
    private var freezePending = false
    private var freezeCancelled = false
    private var pendingSteamGameId: String? = null
    private var pendingSteamTrainers: String? = null
    private var pendingSteamTrainerGame: String? = null
    private var pendingSteamPreviousGameId: String? = null
    private var pendingSteamPreviousGamePending = false
    private var launchTrainers: String? = null
    private var launchTrainerGame: String? = null
    private var pendingSteamGameGeneration = -1
    private var pendingSteamGameExitWatchToken = -1
    @Volatile private var gameExitWatchToken = 0
    private val flushSteamGame = object : Runnable {
        override fun run() = flushQueuedSteamGame()
    }
    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> screenOn = readScreenOn(false)
                Intent.ACTION_SCREEN_ON -> screenOn = readScreenOn(true)
                else -> return
            }
            if (screenOn) resumeSteamSleepOnReturn()
            suspendAttemptFailed = false
            updateSuspendPolicy()
        }
    }
    private var displayListenerRegistered = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            updateBridgeNoFramePauseState()
        }
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == sessionDisplayId) {
                sessionDisplayId = Display.DEFAULT_DISPLAY
                refreshScreenOn()
            }
            if (displayId == activityDisplayId) {
                suspendAttemptFailed = false
                updateSuspendPolicy()
            }
            updateBridgeNoFramePauseState()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == sessionDisplayId && displayId != Display.DEFAULT_DISPLAY) refreshScreenOn()
            if (displayId == activityDisplayId) {
                resumeSteamSleepOnReturn()
                suspendAttemptFailed = false
                updateSuspendPolicy()
            }
        }
    }

    private fun isXclipseRadvSelection(linuxDriverId: String?): Boolean {
        if (com.droiddeck.launcher.gpu.DriverPairs.isXclipseRadv(linuxDriverId)) return true
        val bundleId = linuxDriverId?.let { com.droiddeck.launcher.gpu.DriverBundle.containing(this, it, true)?.id }
        return com.droiddeck.launcher.gpu.DriverPairs.isXclipseRadv(bundleId)
    }

    private fun readScreenOn(interactive: Boolean? = null): Boolean {
        val id = sessionDisplayId
        val state = if (id == Display.DEFAULT_DISPLAY) null
            else (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(id)?.state
        return sessionScreenOn(id == Display.DEFAULT_DISPLAY,
            interactive ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true, state)
    }

    private fun activityDisplayOn(): Boolean {
        if (activityDisplayId == Display.DEFAULT_DISPLAY) {
            return (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: screenOn
        }
        val displays = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return false
        return displays.getDisplay(activityDisplayId)?.state == Display.STATE_ON
    }

    private fun refreshScreenOn() {
        val on = readScreenOn()
        if (on == screenOn) return
        screenOn = on
        if (on) resumeSteamSleepOnReturn()
        suspendAttemptFailed = false
        updateSuspendPolicy()
    }
    @Volatile private var openedGen = -1
    @Volatile private var sessionGen = 0
    // What this session's agent observer is told when a game comes to the front (null in a thawed session)
    private var gameFocusListener: ((Long) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        screenOn = readScreenOn()
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        })
        screenReceiverRegistered = true
        (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.let {
            it.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            displayListenerRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_LAUNCH_GAME -> {
                queueSteamGame(
                    intent.getStringExtra(EXTRA_GAME_ID),
                    intent.getStringExtra(EXTRA_TRAINERS),
                    intent.getStringExtra(EXTRA_TRAINER_GAME),
                )
                return START_NOT_STICKY
            }
            ACTION_TRACK_AUXILIARY -> {
                val pid = intent.getIntExtra(EXTRA_AUXILIARY_PID, -1)
                val started = if (pid > 1) readStat(pid)?.second else null
                if (started != null) {
                    val tracked = synchronized(auxiliaryProcessesLock) {
                        if (SessionState.running) {
                            auxiliaryProcesses[pid] = started
                            true
                        } else false
                    }
                    if (!tracked) Thread({ teardown(pid, started) }, "auxiliary-stop-$pid").start()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_AUXILIARY -> {
                val pid = intent.getIntExtra(EXTRA_AUXILIARY_PID, -1)
                if (pid > 1) {
                    val started = synchronized(auxiliaryProcessesLock) { auxiliaryProcesses.remove(pid) } ?: readStat(pid)?.second
                    if (started != null) Thread({ teardown(pid, started) }, "auxiliary-stop-$pid").start()
                }
                return START_NOT_STICKY
            }
            ACTION_AUXILIARY_EXITED -> {
                synchronized(auxiliaryProcessesLock) {
                    auxiliaryProcesses.remove(intent.getIntExtra(EXTRA_AUXILIARY_PID, -1))
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                Log.i(TAG, "stop requested from the notification")
                stopSession(0)
                return START_NOT_STICKY
            }
            ACTION_CANCEL_THAW -> {
                // The screen offers Cancel until it hears of the first frame, a moment after it came: stopped
                // now, the thawed session would count as having run, and its slot would be purged.
                if (restoreFrom != null && SessionState.firstFrameSeen) {
                    Log.i(TAG, "thaw cancelled after it came up: it keeps running")
                    return START_NOT_STICKY
                }
                if (restoreFrom != null) {
                    Log.i(TAG, "thaw cancelled; the frozen session stays")
                    // a first frame reported from here on must not make the stop purge the slot
                    thawCancelled = true
                    SessionSnapshots.thawCancelled(this)
                    // killed, not asked to end: programs that clean up after themselves would take files the slot needs
                    com.droiddeck.launcher.runtime.GuestWorkers.killGuests(guestWorkerSession)
                    runCatching {
                        val rootfs = File(filesDir, "linuxfs").canonicalPath + "/"
                        GuestLeftovers.find(rootfs, null, OrphanReaper.spared() + android.os.Process.myPid()).forEach { android.os.Process.killProcess(it) }
                    }
                }
                stopSession(0)
                return START_NOT_STICKY
            }
            ACTION_PIP_BEGIN -> {
                pipTask = true
                return START_NOT_STICKY
            }
            ACTION_ACTIVITY_VISIBLE -> {
                if (!SessionState.pipActive) pipTask = false
                activityVisible = true
                automaticSave?.onReturn()
                browserHandoff.sessionShown()
                activityDisplayId = intent.getIntExtra(EXTRA_ACTIVITY_DISPLAY_ID, activityDisplayId)
                sessionDisplayId = intent.getIntExtra(EXTRA_DISPLAY_ID, sessionDisplayId)
                screenOn = readScreenOn()
                updateBridgeNoFramePauseState()
                suspendDownloadNow = false
                resumeSteamSleepOnReturn()
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_ACTIVITY_DISPLAY -> {
                sessionDisplayId = intent.getIntExtra(EXTRA_DISPLAY_ID, sessionDisplayId)
                refreshScreenOn()
                updateBridgeNoFramePauseState()
                return START_NOT_STICKY
            }
            ACTION_ACTIVITY_DISPLAY_CHANGED -> {
                activityDisplayId = intent.getIntExtra(EXTRA_ACTIVITY_DISPLAY_ID, activityDisplayId)
                resumeSteamSleepOnReturn()
                updateBridgeNoFramePauseState()
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_ACTIVITY_HIDDEN -> {
                activityVisible = false
                browserHandoff.sessionHidden()
                activityDisplayId = intent.getIntExtra(EXTRA_ACTIVITY_DISPLAY_ID, activityDisplayId)
                updateBridgeNoFramePauseState()
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_XR_ACTIVITY_VISIBLE -> {
                xrActivityVisible = true
                updateBridgeNoFramePauseState()
                resumeSession(panelVisible = false, restartRecovery = false)
                return START_NOT_STICKY
            }
            ACTION_XR_ACTIVITY_HIDDEN -> {
                xrActivityVisible = false
                updateBridgeNoFramePauseState()
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_SIGN_IN_HOLD -> {
                val hold = intent?.getBooleanExtra(EXTRA_HOLD, false) == true
                val resumes = hold && intent?.getBooleanExtra(EXTRA_HOLD_RESUMES, true) != false
                if (hold == signInHold && !resumes) return START_NOT_STICKY
                signInHold = hold
                signInNeedsSession = hold && (resumes || signInNeedsSession)
                if (resumes) {
                    manualPauseRequested = false
                    manualHold = false
                    SessionState.manualPause = false
                }
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_BROWSER_HANDOFF -> {
                if (!SessionState.running) return START_NOT_STICKY
                browserHandoff.begin(SystemClock.elapsedRealtime())
                if (!activityVisible) browserHandoff.sessionHidden()
                mainHandler.removeCallbacks(browserHandoffExpired)
                mainHandler.postDelayed(browserHandoffExpired, BROWSER_HANDOFF_TIMEOUT_MS)
                if (!manualHold) manualPauseRequested = false
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_MIC_CHANGED -> {
                if (SessionState.running && SessionState.micAvailable && !SessionState.suspended) {
                    val enabled = intent.getBooleanExtra("enabled", false)
                    val relay = components.firstNotNullOfOrNull { it as? DirectAudioRelayComponent }
                    if (relay?.setMicEnabled(enabled) != true) {
                        android.widget.Toast.makeText(this, R.string.drawer_mic_failed, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_SUSPEND_POLICY_CHANGED -> {
                if (!SessionState.running) return START_NOT_STICKY
                cancelAdaptiveSuspend()
                val active = readSuspendSettings()
                SessionEvents.record("session.suspend_policy", mapOf(
                    "policy" to active.policy, "keepDownloads" to active.keepDownloads))
                updateDownloadMonitoring()
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_SUSPEND_NOW -> {
                if (!SessionState.running) return START_NOT_STICKY
                suspendDownloadNow = true
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_NOW -> {
                if (!SessionState.running || SessionState.suspended || signInNeedsSession) return START_NOT_STICKY
                manualHold = true
                SessionState.manualPause = true
                suspendAttemptFailed = false
                updateSuspendPolicy()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                resumeSession()
                return START_NOT_STICKY
            }
            ACTION_SAVE_SNAPSHOT -> {
                saveSnapshot()
                return START_NOT_STICKY
            }
        }
        if (com.droiddeck.launcher.runtime.LinuxRuntimeInstaller.isMaintaining()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        if (SessionState.running) return START_NOT_STICKY
        if (SessionState.stopRequested) {
            SessionState.running = true
            stopSession(0)
            return START_NOT_STICKY
        }
        SessionState.mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_STEAM
        savedSlot = null
        automaticSave = null
        autoSaveBlockedThisSession = false
        hibernatedSlot = null
        HibernationNotification.cancelAll(this)
        SessionState.autoThawSlot = null
        SessionSnapshots.clearFrames()
        thawCancelled = false
        val thaw = intent?.getBooleanExtra(EXTRA_RESTORE_SNAPSHOT, false) == true && SessionState.mode == MODE_STEAM
        val thawSlot = if (thaw) intent?.getStringExtra(EXTRA_SNAPSHOT_SLOT) else null
        // chosen and held in one step, so a Discard cannot take it in between
        restoreFrom = if (thaw) SessionSnapshots.reserve(this, thawSlot) else null
        restoreMissing = thaw && restoreFrom == null
        if (restoreFrom != null) File(LinuxRuntime.sessionRoot(this), "steam-stop").delete()
        if (restoreFrom == null) SessionSnapshots.held = null
        // A game started afresh rewrites caches in its Wine prefix that the frozen sessions of that game have
        // mapped, so those cannot be thawed any more: in a fresh session a game coming to the front takes them.
        // A thawed session takes none: what it reports in front is mostly what it was restored with, and which
        // launches there are fresh cannot be told. The slot a deletion may still touch is checked against this
        // session's own hold, under the lock that ending the session takes.
        val appContext = applicationContext
        val holdGeneration = SessionSnapshots.thawGeneration()
        gameFocusListener = if (restoreFrom != null) null else { appId ->
            if (appId != STEAM_UI_APP) Thread({
                SessionSnapshots.discardForGame(appContext, appId.toString(), holdGeneration)
            }, "snapshot-restarted-game").start()
        }
        // The frozen sessions stay as they are; only the GPU memory staged for the last one running goes,
        // or is put where the one being thawed looks for it.
        restoreStageFailed = restoreFrom?.let { !SessionSnapshots.linkStage(this, it.id) } ?: run { SessionSnapshots.clearStage(this); false }
        SessionState.fpsLimit = 0
        readSuspendSettings()
        activityVisible = true
        xrActivityVisible = false
        signInHold = false
        signInNeedsSession = false
        browserHandoff.clear()
        mainHandler.removeCallbacks(browserHandoffExpired)
        sessionDisplayId = intent?.getIntExtra(EXTRA_DISPLAY_ID, Display.DEFAULT_DISPLAY) ?: Display.DEFAULT_DISPLAY
        activityDisplayId = intent?.getIntExtra(EXTRA_ACTIVITY_DISPLAY_ID, sessionDisplayId) ?: sessionDisplayId
        screenOn = readScreenOn()
        manualPauseRequested = false
        suspendDownloadNow = false
        runOnDownloadMonitor { steamDownloadMonitor.reset() }
        downloadActive = false
        clientInstallActive = false
        steamSleepToken = null
        completeNativeSleep()
        suspendOperationPending = false
        freezePending = false
        suspendAttemptFailed = false
        refreezeAudioOnly = false
        resumeRecovery.reset()
        mainHandler.removeCallbacks(retryResume)
        suspendController = null
        SessionState.micAvailable = false
        SessionState.micEnabled = false
        SessionState.suspended = false
        SessionState.resumeRequested = false
        SessionState.resuming = false
        SessionState.resumeFailed = false
        manualHold = false
        SessionState.manualPause = false
        SessionState.pipActive = false
        pipTask = false
        SessionState.program = intent?.getStringExtra(EXTRA_PROGRAM)
        SessionState.programArgs = intent?.getStringArrayExtra(EXTRA_PROGRAM_ARGS)?.toList().orEmpty()
        launchTrainers = intent?.getStringExtra(EXTRA_TRAINERS)
        launchTrainerGame = intent?.getStringExtra(EXTRA_TRAINER_GAME)
        SessionState.steamUi = intent?.getStringExtra(EXTRA_STEAM_UI)
        val launchSteamUrl = intent?.getStringExtra(EXTRA_STEAM_URL)
        val frontendSteamGame = intent?.getBooleanExtra(EXTRA_FRONTEND_STEAM_GAME, false) == true
        SessionState.steamUrl = launchSteamUrl
        val steamUrlGameId = launchSteamUrl
            ?.let { url ->
                when {
                    url.startsWith(GAME_URL_PREFIX) ->
                        url.removePrefix(GAME_URL_PREFIX)
                    url.startsWith("steam://run/") ->
                        url.removePrefix("steam://run/")
                    else -> null
                }
            }
            ?.takeIf(GameLaunchLink::validId)
        val resolvedGameId = intent?.getStringExtra(EXTRA_GAME_ID)
            ?.trim()
            ?.takeIf(GameLaunchLink::validId)
            ?: steamUrlGameId
        SessionState.gameId = resolvedGameId
        SessionState.fpsLimit = SessionPrefs.savedFpsLimit(this, SessionPrefs.fpsLimitKey(SessionState.mode, resolvedGameId))
        SessionPrefs.setActiveScreenEffectsProfile(
            this,
            SessionPrefs.screenEffectsProfileId(SessionState.mode, resolvedGameId, SessionState.program),
        )
        com.droiddeck.launcher.stores.battlenet.BattleNetClient.clearRequests(LinuxRuntime.sessionRoot(this))
        File(LinuxRuntime.sessionRoot(this), MACHLATOR_SYNC).delete()
        QuestSteamVrLaunch.clearRequest(this)
        val gen = synchronized(SessionState.startLock) {
            synchronized(stopLock) {
                SessionState.steamClientArch = null
                SessionState.gameZoom = 1.0f
                SessionState.running = true
                // where the generation is taken: an older generation's startup thread can no longer clear a newer session's record
                com.droiddeck.launcher.gpu.VkBridgeComponent.newSession()
                synchronized(saveStateLock) {
                    savedSlot = null
                    ++sessionGen
                }
            }
        }
        val trimGen = gen
        PageCacheTrim.start(
            localRoot = File(filesDir, "linuxfs"),
            libraryRoot = { GameStorage.effective(applicationContext)?.let { File(it.path) } },
            gameCores = {
                val single = GameEnvironmentStore.read(applicationContext).run { games.values + shared }
                CpuCores.gameCores(SessionPrefs.gameCpus(applicationContext), single.mapNotNull { it["DROIDDECK_GAME_CORES"] })
            },
            alive = { SessionState.running && sessionGen == trimGen },
        )
        if (SessionState.stopRequested) {
            stopSession(0)
            return START_NOT_STICKY
        }
        if (SessionState.mode == MODE_STEAM || SessionState.mode == MODE_DESKTOP) RivalClients.stopBeforeSession(this)
        SessionState.firstFrameSeen = false
        SessionState.guestPid = -1
        SessionEvents.transition(SessionPhase.STARTING_GUEST, "service.started", mapOf("mode" to SessionState.mode))
        com.droiddeck.launcher.wayland.CompositorHost.newSession()
        SessionPrefs.backgroundAppLimit(this).takeIf { it != com.droiddeck.launcher.core.BackgroundAppLimit.OFF }
            ?.let { com.droiddeck.launcher.core.BackgroundAppLimit.applyAsync(this, it) }
        com.droiddeck.launcher.core.RedmagicPerformance.onActiveGame(
            this, resolvedGameId?.takeIf { SessionState.mode == MODE_RUN && it.toLongOrNull() != null },
        )
        if (SessionPrefs.clearCachedApps(this)) clearCachedApps()
        cancelQueuedSteamGame(clearMailbox = false)
        clearSteamGameMailbox()
        if (SessionState.mode == MODE_STEAM) {
            resolvedGameId?.let { watchGameExit(it, gen, ++gameExitWatchToken) }
        }
        acquireLocks()
        val starter = Thread({
            OrphanReaper.reap("session starting")
            ProtonExtras.awaitReplacement(120_000)
            runCatching { ProtonExtras.dropDeclinedRequests(this) }.onFailure { Log.w(TAG, "declined Proton requests", it) }
            if (SessionState.mode == MODE_STEAM) {
                val appId = resolvedGameId?.removePrefix("steam://rungameid/")?.substringBefore('/')?.toIntOrNull()
                if (appId != null) SteamInputOverride.clearEmptyGamepadOverrides(this, appId)
            }
            runSession(gen, launchSteamUrl, frontendSteamGame)
        }, "session-start")
        starter.start()
        StartStallWatch.watch(starter, { gen != sessionGen || openedGen == gen })
        return START_NOT_STICKY
    }

    private fun collectSessionArtifacts(dir: File, steamArch: String?) {
        var collected = false
        SessionLogCapture.stopFor(dir)
        try {
            GraphicsReport.recordBridgeFallback(this, dir)
            val cancelled = SessionArtifacts.cancellationCheck(dir)
            if (!cancelled()) GraphicsReport.finish(dir, cancelled)
            collected = true
            SessionArtifacts.collect(this, dir, "session stopped", steamArch, alreadyStarted = true)
            SessionArtifacts.prune(this)
        } finally {
            if (!collected) SessionArtifacts.collectionDone(dir)
            SessionPaths.release(this, dir)
        }
    }

    private fun extraEnv(): List<String> {
        if (File(Environment.getExternalStorageDirectory(), LEGACY_ENV_SWITCH).isFile) {
            Log.w(TAG, "ignoring $LEGACY_ENV_SWITCH: any app with storage access can write there; " +
                "the file now lives at ${envSwitchFile(this)?.path ?: "(not available before Android 11)"}")
        }
        val file = envSwitchFile(this)?.takeIf { it.isFile } ?: return emptyList()
        val lines = FileUtils.readString(file)?.lines().orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') && !it.startsWith("=") }
        if (lines.isNotEmpty()) Log.i(TAG, "extra environment keys from ${file.path}: ${lines.map { it.substringBefore('=') }}")
        return lines
    }

    /** Whether a kernel release ("6.1.157-android14-11") is older than [major].[minor]; false if unreadable. */
    internal fun kernelBefore(release: String, major: Int, minor: Int): Boolean {
        val m = Regex("""^(\d+)\.(\d+)""").find(release) ?: return false
        val (a, b) = m.destructured
        return a.toInt() < major || (a.toInt() == major && b.toInt() < minor)
    }

    /** Whether the newest finished session's log shows Xwayland itself crashing. */
    private fun lastXwaylandCrashed(): Boolean = runCatching {
        val last = SessionPaths.sessionFolders(this).filter { it != SessionPaths.current() }.lastOrNull() ?: return false
        val log = File(last, "session.log").takeIf { it.isFile } ?: return false
        log.useLines { lines -> lines.any { it.contains("(EE) Segmentation fault") } } &&
            log.useLines { lines -> lines.any { it.contains("X11 I/O error") || it.contains("Xwayland", ignoreCase = true) } }
    }.getOrDefault(false)

    private fun tuDebugOverride(): String? = File(Environment.getExternalStorageDirectory(), TU_DEBUG_SWITCH)
        .takeIf { it.isFile }?.let { FileUtils.readString(it)?.trim() }?.takeIf { it.isNotEmpty() }

    private fun sysmemDriver(linuxDriverId: String): Boolean {
        if (linuxDriverId.isEmpty()) return false
        val name = LinuxVulkanDriverManager(this).getDriverName(linuxDriverId).lowercase()
        return name.contains("710-720") || name.contains("710_720")
    }


    private fun runSession(gen: Int, launchSteamUrl: String?, frontendSteamGame: Boolean) {
        if (restoreMissing) {
            Log.w(TAG, "the frozen session to thaw is not there")
            failSession(gen, "SNAPSHOT_MISSING", "The frozen session is no longer available", -1)
            stopSession(-1, gen)
            return
        }
        if (restoreStageFailed) {
            Log.w(TAG, "the frozen session's GPU memory could not be put where it is read; it stays frozen")
            failSession(gen, "SNAPSHOT_STAGE_FAILED", "The frozen session's GPU memory could not be prepared", -1)
            stopSession(-1, gen)
            return
        }
        if (SessionState.mode == MODE_STEAM && InetSocketProbe.isBlocked()) {
            val message = getString(R.string.session_end_inet_blocked)
            Log.e(TAG, "AF_INET socket creation blocked (EPERM/EACCES); per-app network access prevents Steam loopback IPC")
            failSession(gen, InetSocketProbe.FAILURE_CODE, message, -1)
            stopSession(-1, gen)
            return
        }
        SessionPrefs.ensurePowerVrAutoDriversAfterGpuQuery(this)
        if (!com.droiddeck.launcher.core.DeviceSupport.adreno()) {
            com.droiddeck.launcher.gpu.VulkanInfo.query()["api"]?.let { SessionPrefs.setHostVulkanApi(this, it) }
            if (SessionPrefs.venus(this)) VenusComponent.hostVulkanTooOld(this)?.let {
                Log.w(TAG, "venus: off for this session - the phone's driver reports Vulkan $it and gamescope needs 1.2 or newer; the session uses the PanVK pair or the bridge")
            }
        }
        SessionTerminal.clear()
        com.droiddeck.launcher.gpu.TpUbwcHint.forThisDevice(this)
        try {
            LinuxRuntime.writeAccounts(this)
        } catch (e: Exception) {
            Log.e(TAG, "could not write the guest's passwd/group", e)
            stopSession(-1, gen)
            return
        }

        val root = LinuxRuntime.rootDir(this)
        val sessionRoot = LinuxRuntime.sessionRoot(this).apply { mkdirs() }
        val runtimeDir = File(filesDir, ".wayland-rt").apply { mkdirs() }
        killStragglers()
        val stillStarting = { gen == sessionGen && SessionState.running }
        val prootPack = LinuxRuntime.patchedProot(this) || AddonPack.PROOT.awaitNow(this, stillStarting)
        val directAudioPack = AddonPack.DIRECTAUDIO.awaitNow(this, stillStarting)
        val systemVulkan = SystemVulkanDriver.usesDefault(SessionPrefs.linuxDriver(this))
        val powerVrPack = !systemVulkan || (stillStarting() && AddonPack.POWERVR.awaitNow(this, stillStarting))
        if (!stillStarting()) {
            Log.i(TAG, "session stopped while add-on packs were downloading")
            return
        }
        if (!powerVrPack) {
            val message = getString(R.string.session_powervr_missing)
            Log.e(TAG, "powervr pack unavailable; the system graphics runtime cannot be prepared")
            failSession(gen, "POWERVR_MISSING", message, -1)
            stopSession(-1, gen)
            return
        }
        if (!directAudioPack) {
            Log.w(TAG, "directaudio pack unavailable; game audio drivers will not be staged")
            mainHandler.post {
                Toast.makeText(this, R.string.session_directaudio_missing, Toast.LENGTH_LONG).show()
            }
        }
        if (runCatching { ProtonOnCard.missing(this) }.getOrDefault(false)) {
            Log.w(TAG, "DroidDeck-Proton has files on an SD card that is not mounted")
            mainHandler.post { Toast.makeText(this, R.string.storage_proton_card_missing, Toast.LENGTH_LONG).show() }
        }
        if (!LinuxRuntime.patchedProot(this)) {
            if (LinuxRuntime.stockProotAllowed(this)) {
                Log.w(TAG, "proot: patched proot missing; droiddeck-stock-proot allows the rootfs copy")
            } else {
                val message = getString(R.string.session_proot_missing)
                Log.e(TAG, "$message (pack ready=$prootPack)")
                failSession(gen, "PROOT_MISSING", message, -1)
                stopSession(-1, gen)
                return
            }
        }
        val nextAgentEnvironment = runCatching { com.droiddeck.launcher.agent.AgentEnv.beginSession(this) }
            .onFailure { Log.w(TAG, "agent environment skipped", it) }
        val agentEnvironment = nextAgentEnvironment.getOrDefault(emptyList())
        val customEnvironment = extraEnv()
        val lseEmu = (customEnvironment + agentEnvironment).lastOrNull { it.startsWith("LSE_EMU=") }?.substringAfter('=')
        try {
            if (systemVulkan) {
                SystemVulkanDriver.prepare(this)
                if (!stillStarting()) {
                    Log.i(TAG, "session stopped while the system graphics runtime was unpacking")
                    return
                }
                pruneSystemVulkanRuntime()
            }
            SessionFiles.stage(this, root, startsSession = true, lseEmu = lseEmu)
        } catch (error: Exception) {
            Log.e(TAG, "Could not prepare the session graphics runtime", error)
            failSession(gen, "GRAPHICS_RUNTIME_FAILED", getString(R.string.session_graphics_runtime_failed), -1)
            stopSession(-1, gen)
            return
        }
        if (!stillStarting()) {
            Log.i(TAG, "session stopped while its files were staging")
            return
        }
        SessionArtifacts.hurried { SessionArtifacts.awaitCollections() }
        if (!stillStarting()) {
            Log.i(TAG, "session stopped while earlier session logs were being collected")
            return
        }
        SessionArtifacts.hurried { SessionArtifacts.finishAbandoned(this, beforeGuestStart = true) }
        VacDiagnostics.arm(this)
        com.droiddeck.launcher.agent.AgentGuest.reset(this, gameFocusListener)
        com.droiddeck.launcher.stores.gog.GogComet.begin()
        com.droiddeck.launcher.stores.StoreLaunchRequests.start(this)
        com.droiddeck.launcher.discord.DiscordPresence.start(this)

        com.droiddeck.launcher.runtime.HostWatchdog.acquire(this, gen)
        val sessionDir = openSessionFolder()
        openedGen = gen
        try {
            SessionEvents.step("game-environment") {
                com.droiddeck.launcher.runtime.BattleNet.ensureDefaults(this, SessionState.program)
                GameEnvironmentStore.publish(this)
            }
        } catch (e: Exception) {
            Log.e(TAG, "could not publish the game environment", e)
            failSession(gen, "GAME_ENVIRONMENT_FAILED", getString(R.string.session_game_environment_failed), -1)
            stopSession(-1, gen)
            abandonStart(gen, sessionDir)
            return
        }
        val sessionLog = File(sessionDir, "session.log")
        val prootLine = "== proot: ${LinuxRuntime.prootBinary(this).path} (${LinuxRuntime.prootSource(this)})"
        Log.i(TAG, prootLine)
        runCatching { sessionLog.appendText(prootLine + "\n") }
            .onFailure { Log.w(TAG, "could not write the proot line to ${sessionLog.path}", it) }

        Log.i(TAG, SessionEvents.step("gpu-clock-pin") { GpuClockPin.start(this) })
        Log.i(TAG, SessionEvents.step("thread-hints") { GameThreadHints.start(this) })
        runCatching { com.droiddeck.launcher.power.PowerManager.onSessionStart(this) }.onFailure { Log.w(TAG, "power", it) }

        val output = SessionState.output
        val size = output.size
        val guest = ArrayList<String>()
        val steamHere = SessionState.mode == MODE_STEAM || SessionState.mode == MODE_DESKTOP
        runCatching { SessionEvents.step("components-xbox") { XboxBackCompatComponents.ensure(this) } }
            .onSuccess { if (it != null) Log.i(TAG, it) }
            .onFailure { Log.w(TAG, "original Xbox components", it) }
        runCatching { SessionEvents.step("components-republish") { ComponentsManager.republish(this, beforeGuest = true) } }
            .onSuccess { if (it) Log.i(TAG, "component selections published for the installed Proton builds") }
            .onFailure { Log.w(TAG, "component selections", it) }
        if (windowsGames()) {
            runCatching { SessionEvents.step("components-forced") { ComponentsManager.ensureForcedPackages(this) } }
                .onSuccess { if (it != null) Log.i(TAG, it) }
                .onFailure { Log.w(TAG, "forced components", it) }
        }
        try {
            SessionEvents.step("client-environment") { addClientEnvironment(guest, gen, steamHere, agentEnvironment, customEnvironment, runtimeDir) }
            if (SessionState.mode == MODE_DESKTOP && DeviceSupport.mali()) {
                SessionFiles.guardMaliRedraw(this, root, guest)
            }
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Could not resolve the selected Linux Vulkan driver", e)
            failSession(gen, "VULKAN_DRIVER_UNAVAILABLE", e.message ?: "Selected Linux Vulkan driver is unavailable", -1)
            stopSession(-1, gen)
            abandonStart(gen, sessionDir)
            return
        }
        if (steamHere) guest.add("DD_EPIC_APP_ID=" + com.droiddeck.launcher.stores.epic.EpicClient.shortcutAppId)
        val fastPathAt = guest.size

        val pulse = SessionEvents.step("audio") { startAudio(guest, sessionDir, directAudioPack) }
        SessionEvents.step("vk-bridge") { startVkBridge(guest, sessionDir) }
        val tegraSteam = SessionState.mode == MODE_STEAM && SessionPrefs.steamClientArch(this) == "arm64"
        val tegraVirglEnabled = android.provider.Settings.Global.getInt(contentResolver, "droiddeck_tegra_virgl", 0) == 1
        if ((tegraSteam || SessionState.mode == MODE_RUN) && com.droiddeck.launcher.core.DeviceSupport.switchTegra() &&
            SessionPrefs.androidDriver(this).isEmpty() && SessionPrefs.linuxDriver(this).isEmpty()) {
            guest.add("DD_TEGRA_XWAYLAND=1")
            if (tegraVirglEnabled) {
                guest.add("DD_TEGRA_VIRGL=1")
                val socket = File(runtimeDir, "tegra-vtest-${android.os.Process.myPid()}-$gen.sock")
                val virgl = TegraVirglComponent(socket, File(sessionDir, "tegra-virgl.log"))
                virgl.attach(this)
                components.add(virgl)
                guest.add("DD_TEGRA_VIRGL_SOCKET=${LinuxRuntime.GUEST_RUNTIME_DIR}/${socket.name}")
            }
        }
        if (VenusComponent.wanted(this)) {
            components.add(VenusComponent(File(sessionDir, "venus.log")).also { it.attach(this) })
        }
        if (steamHere) {
            val encoder = VideoEncodeBridge(File(filesDir, "venc/venc.sock"))
            encoder.attach(this)
            components.add(encoder)
            guest.add("DD_VENC_SOCKET=" + encoder.socket.absolutePath)
        }
        com.droiddeck.launcher.gpu.ClockLogComponent(File(sessionDir, "clocks.log")).let {
            it.attach(this)
            components.add(it)
        }
        UpscaleLogComponent(File(sessionDir, "upscaler.log")).let {
            it.attach(this)
            components.add(it)
        }

        guest.add("DD_WIDTH=" + size.first)
        guest.add("DD_HEIGHT=" + size.second)
        if (noSteamGame()) runCatching {
            val scope = NoSteamLaunch.scopeOf(SessionState.program, SessionState.programArgs) { NoSteamLaunch.battleNetTitleScope(this, it) }
            NoSteamLaunch.resolution(GameEnvironmentStore.read(this), scope, output.unscaled)
        }.onFailure { Log.w(TAG, "game resolution", it) }.getOrNull()?.let { (w, h) ->
            guest.add("DD_GAME_WIDTH=$w")
            guest.add("DD_GAME_HEIGHT=$h")
            Log.i(TAG, "game resolution: ${w}x$h on a ${size.first}x${size.second} output")
        }
        if (SessionState.followScreen || size.first < size.second ||
            SessionPrefs.orientation(this, SessionState.mode) == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER)
            guest.add("DD_FOLLOW_OUTPUT=1")
        if (SessionState.hdr) {
            guest.add("DD_HDR=1")
            guest.add("DXVK_HDR=1")
            Log.i(TAG, "hdr: gamescope --hdr-enabled, DXVK_HDR=1")
        }
        guest.add("DROIDDECK_WSI_BYPASS_CHECK_MS=100")
        guest.add("WINE_OFFSCREEN_CHECK_MS=100")
        guest.add("DD_REFRESH=" + Math.round(SessionState.refreshHz))
        guest.add("DD_DEVICE_NAME=" + android.os.Build.MODEL)
        com.droiddeck.launcher.gpu.SocNames.plainName().takeIf { it.isNotEmpty() }?.let { guest.add("DD_SOC_NAME=$it") }
        guest.add("DD_LOG=" + sessionLog.path)
        guest.add("DD_DEBUG_DIR=" + sessionDir.path)
        if (EnhancedDiagnostics.isActive(this, sessionDir)) guest.add("DROIDDECK_ENHANCED_DIAGNOSTICS=1")

        val fakeInputDir = File(sessionRoot, "dev/input").apply { mkdirs() }
        val controllersOn = !File(Environment.getExternalStorageDirectory(), NO_PAD_SWITCH).exists()
        SessionState.deckPad = false
        deckBinds = emptyList()
        inputSysfs = null
        if (controllersOn) {
            if (!SessionEvents.step("controller-environment") { addControllerEnvironment(guest, fakeInputDir, sessionDir) }) {
                // the slot stays: a thaw that never came up keeps what it was thawed from
                failSession(gen, "SNAPSHOT_INPUT_FAILED", "The frozen session's controllers could not be put back", -1)
                stopSession(-1, gen)
                abandonStart(gen, sessionDir)
                return
            }
            SessionEvents.step("controller-sync") { SessionState.padBridge?.syncConnectedControllers() }
        }
        val noSteamGame = noSteamGame()
        if (noSteamGame) guest.add("DD_PIN_CORES=0")
        if ((steamHere || SessionState.program == NoSteamLaunch.EPIC) && com.droiddeck.launcher.stores.epic.EpicClient.read(this).installed) {
            runCatching { SessionEvents.step("epic-library") { com.droiddeck.launcher.stores.epic.EpicClientLibrary.sync(this) } }
                .onFailure { Log.w(TAG, "Epic library sync failed", it) }
            runCatching { SessionEvents.step("epic-install-dir") { com.droiddeck.launcher.stores.epic.EpicClient.prepareInstallDir(this) } }
                .onFailure { Log.w(TAG, "Epic install directory setup failed", it) }
        }
        if (steamHere || noSteamGame) {
            val listing = if (steamHere) SessionEvents.step("added-games-listing") { com.droiddeck.launcher.frontend.AddedGamesPublisher.sessionListing(this) } else {
                val added = SessionEvents.step("added-games-scan") { com.droiddeck.launcher.frontend.AddedGames.scan(this) }
                com.droiddeck.launcher.frontend.AddedGamesPublisher.log(added)
                SessionEvents.step("added-games-listing") { com.droiddeck.launcher.frontend.AddedGames.writeListing(this, added) }
            }
            guest.add("DD_ADDED_GAMES=" + listing.path)
            if (steamHere) runCatching {
                guest.addAll(com.droiddeck.launcher.frontend.AndroidSteamApps.sessionEnvironment(this, sessionDir))
            }.onFailure { Log.w(TAG, "Android Steam shortcuts", it) }
            if (OfflineMode.active(this)) guest.add("DD_STEAM_OFFLINE=1")
            if (com.droiddeck.launcher.gpu.Lossless.owned(this)) guest.add("DD_LOSSLESS_OWNED=1")
        }
        guest.add("DD_LAUNCH_DIR=" + sessionRoot.path)
        // this session's worker number: the shared field may be a newer session's by the time it is used
        var ownWorkers = 0
        if (com.droiddeck.launcher.runtime.GuestWorkers.enabled(this)) {
            val fenceWorker = com.droiddeck.launcher.runtime.FrameAcquireWorkerProbe
            val preparedFence = if (steamHere && !systemVulkan && !VenusComponent.wanted(this) &&
                SessionPrefs.zeroCopy(this, MODE_STEAM) && SessionPrefs.producerAcquireFences(this) &&
                nextAgentEnvironment.isSuccess && fenceWorker.validEnvironment(agentEnvironment, customEnvironment)
            ) fenceWorker.prepare(this, launchSteamUrl, frontendSteamGame) else null
            var fenceArmed = false
            // Under the lock a stop takes its number with: a stop either comes first (and this session
            // starts no workers) or owns them
            ownWorkers = synchronized(stopLock) {
                if (gen != sessionGen || !SessionState.running) 0
                else com.droiddeck.launcher.runtime.GuestWorkers.serve(this).also {
                    guestWorkerSession = it
                    if (preparedFence != null) fenceArmed = fenceWorker.arm(it, preparedFence)
                }
            }
            if (ownWorkers > 0) {
                guest.add("DD_SPAWN=" + com.droiddeck.launcher.runtime.GuestWorkers.socketName(this))
                guest.add("DD_SPAWN_SESSION=$ownWorkers")
                if (fenceArmed) {
                    guest.add(fenceWorker.GAMESCOPE_ENABLE)
                    guest.add(fenceWorker.GAME_ENABLE)
                }
            }
        }
        // Proton builds up to 11.12 report X11 text fields under this name.
        guest.add("BL_LAUNCH_DIR=" + sessionRoot.path)
        // Trainers come with the launch intent in every mode: a Steam session starts the added game through
        // the client, so it needs the same list the no-steam path can look up again by app id.
        val added = if (SessionState.mode == MODE_RUN && SessionState.program == NoSteamLaunch.PROTON_RUN) {
            runCatching { NoSteamLaunch.addedGame(this, SessionState.programArgs) }.getOrNull()
        } else null
        val trainers = launchTrainers?.takeIf { it.isNotEmpty() } ?: added?.let { game ->
            runCatching { com.droiddeck.launcher.frontend.Trainers.entriesJson(this, game) }
                .onFailure { Log.w(TAG, "could not read the game's trainers", it) }
                .getOrDefault("")
        }.orEmpty()
        val exe = launchTrainerGame?.takeIf { it.isNotEmpty() } ?: added?.let { com.droiddeck.launcher.frontend.Trainers.gameExe(this, it) }.orEmpty()
        sessionRoot.listFiles { file -> file.name.startsWith(TRAINERS_LIST) }?.forEach { it.delete() }
        val trainerList = File(sessionRoot, "trainers.json")
        if (trainers.isNotEmpty() && exe.isNotEmpty() && runCatching { trainerList.writeText(trainers) }.isSuccess) {
            guest.add("DD_TRAINERS=" + trainerList.path)
            guest.add("DD_TRAINER_GAME=" + exe)
            Log.i(TAG, "trainers: ${trainers.length} bytes after $exe")
        } else {
            trainerList.delete()
            File(sessionRoot, "trainers.log").delete()
        }
        GameStorage.effective(this)?.let { guest.add("DD_LIBRARY_LABEL=" + it.label.replace('"', ' ')) }
        if (SessionState.mode == MODE_STEAM && SessionState.steamUi == "desktop") guest.add("DD_STEAM_UI=desktop")
        if (SessionPrefs.desktopAsUser(this)) guest.add("DD_DESKTOP_USER=1")
        // Detailed graphics logs: per-game logs and the guest's Vulkan summary (a GPU that is not
        // an Adreno, or Setup's switch), and graphics-report.txt for every session.
        if (GraphicsReport.detailed(this)) guest.add("DD_GAME_LOGS=1")
        SessionEvents.step("graphics-report") { GraphicsReport.begin(this, sessionDir, guest) }
        val npu = NpuGuestBridge.forSession(this, guest)?.takeIf { bridge ->
            synchronized(stopLock) {
                stillStarting().also { if (it) npuBridge = bridge }
            }
        }
        val activeNpu = npu?.takeIf { it.awaitReady() }
        if (activeNpu == null) npu?.close() else activeNpu.configureEnvironment(guest)
        val shellGuest = ArrayList(guest).apply {
            add("SHELL=/bin/bash")
            add("TERM=xterm-256color")
            add("/bin/bash")
            add("-c")
            add("cd \"\$HOME\" && exec /bin/bash -i")
        }
        val desktopGuest = ArrayList(guest)
        val restoring = restoreFrom
        val snapshots = SessionState.mode == MODE_STEAM && (restoring != null || SessionPrefs.sessionSnapshots(this)) &&
            com.droiddeck.launcher.runtime.NativeGuest.enabled(this) && SessionSnapshots.toolsStaged(this)
        mainHandler.post { SessionState.snapshotsOn = snapshots }
        if (snapshots) guest.add("DD_SNAPSHOTS=1")
        if (restoring != null) {
            // The saved session's own processes come back, the session script among them: ddsnap stands in
            // for it as the process the app watches, and ends when the restored session's does.
            if (ownWorkers > 0) com.droiddeck.launcher.runtime.GuestWorkers.alias(restoring.spawnSession, ownWorkers)
            guest.add("DDSNAP_LOG=" + File(sessionDir, "ddsnap.log").absolutePath)
            guest.add("DDSNAP_VERBOSE=1")
            guest.add("/usr/local/bin/ddsnap")
            guest.add("restore")
            guest.add(SessionSnapshots.guestPath(restoring.id))
            Log.i(TAG, "restoring the session saved ${java.util.Date(restoring.savedAt)} (slot ${restoring.id})")
        } else {
            guest.add(LinuxRuntime.SESSION_SCRIPT)
            guest.add(SessionState.mode)
        }
        if (restoring == null && SessionState.mode == MODE_STEAM) launchSteamUrl?.takeIf { it.startsWith("steam://") }?.let {
            guest.add(it)
            Log.i(TAG, "steam: handing the client $it")
        }
        if (SessionState.mode == MODE_STEAM) com.droiddeck.launcher.frontend.SessionInstalls.watch(this)
        if (SessionState.mode == MODE_RUN) {
            val program = SessionState.program
            if (program.isNullOrEmpty()) {
                Log.e(TAG, "run mode without a program")
                stopSession(65, gen)
                abandonStart(gen, sessionDir)
                return
            }
            guest.add(program)
            guest.addAll(SessionState.programArgs)
            Log.i(TAG, "run: $program (${SessionState.programArgs.size} arguments) under gamescope")
        }

        // a restored session maps its shared memory files again by name
        if (restoring == null) SessionEvents.step("shm-clear") { FileUtils.clear(File(LinuxRuntime.liveDir(this), "shm")) }
        // A restored session's pid table: every guest process maps it as it starts, and a new session's
        // processes must see their own pids (tools/linuxfs/preload/pidmap.c).
        if (restoring == null) File(LinuxRuntime.rootDir(this), "tmp/.dd-pidmap").delete()
        // and the clock shift of a session restored after a restart: a new session reads the kernel's clocks
        if (restoring == null) File(LinuxRuntime.rootDir(this), "tmp/.dd-clock-shift").delete()

        val sharedStorage = LinuxRuntime.sharedStorage(this)
        if (sharedStorage == null) guest.indexOf(LinuxRuntime.SESSION_SCRIPT).takeIf { it >= 0 }?.let { guest.add(it, "DD_SHARED_STORAGE=0") }
        val nativeUserland = NativeGuest.enabled(this)
        val fastPath = ProotFastPath.enabled(this, nativeUserland)
        val binds = sessionBinds(controllersOn, fakeInputDir, sessionDir, guest, sessionRoot, runtimeDir, sharedStorage, fastPath,
            if (activeNpu != null) 1 else 0)
        activeNpu?.let { binds.add(it.layerBind) }
        synchronized(stopLock) {
            if (gen == sessionGen && SessionState.running) com.droiddeck.launcher.runtime.NativeGuest.sessionMode = nativeUserland
        }
        val fastPathKey = if (fastPath) {
            val prootBinds = LinuxRuntime.binds(
                this, sessionRoot, runtimeDir, sharedStorage, binds,
            )
            val root = LinuxRuntime.rootDir(this)
            ProotFastPath.key(root, prootBinds)?.also { key ->
                val env = ProotFastPath.guestEnv(root, prootBinds, key)
                guest.addAll(fastPathAt, env)
                shellGuest.addAll(fastPathAt, env)
                Log.i(TAG, "proot: fast path on (${prootBinds.size} binds)")
            } ?: run {
                Log.w(TAG, "proot: fast path off - ${prootBinds.size} binds (it holds ${ProotFastPath.MAX_BINDS}) or a path it cannot be told")
                null
            }
        } else null

        val sessionBindSpecs = LinuxRuntime.binds(this, sessionRoot, runtimeDir, sharedStorage, binds)
        val command = if (nativeUserland) {
            LinuxRuntime.rememberSessionBinds(sessionBindSpecs)
            com.droiddeck.launcher.runtime.NativeGuest.command(root, guest.first(), guest.drop(1))
        } else {
            val reason = if (NativeGuest.loader(root) == null) "missing glibc loader" else "missing native hook"
            Log.i(TAG, "guest runtime: using PRoot ($reason)")
            LinuxRuntime.command(this, sessionRoot, runtimeDir, sharedStorage, binds, guest)
        }

        val prootEnv = HostEnvironment()
        prootEnv["PROOT_LOADER"] = LinuxRuntime.prootLoader(this).path
        prootEnv["PROOT_TMP_DIR"] = LinuxRuntime.prootTempDir(this).path
        fastPathKey?.let { ProotFastPath.hostEnv(it).let { (k, v) -> prootEnv[k] = v } }
        for (key in listOf("PROOT_PROFILE", "PROOT_PROFILE_SLOW_US")) {
            guest.lastOrNull { it.startsWith("$key=") }?.substringAfter('=')?.let { prootEnv[key] = it }
        }
        val prootLibs = LinuxRuntime.prootLibraryPath(this)
        if (prootLibs.isNotEmpty()) prootEnv["LD_LIBRARY_PATH"] = prootLibs

        val drives = com.droiddeck.launcher.runtime.NativeGuest.relinkPrefixDrives(root, sessionBindSpecs)
        if (drives > 0) Log.i(TAG, "$drives Wine drive links given their guest paths back")
        val hostEnv = if (nativeUserland) HostEnvironment().also { env ->
            Log.i(TAG, "native userland: no proot (${sessionBindSpecs.size} mounts)")
            com.droiddeck.launcher.runtime.NativeGuest.sessionEnvironment(root, sessionBindSpecs, guest.first(), SessionPrefs.guestHostname(this), lseEmu)
                .forEach { (k, v) -> env[k] = v }
            // A session that may be saved keeps reaching the exec helper after the app is reinstalled,
            // which moves its native libraries: through a link this app keeps current.
            if (snapshots) com.droiddeck.launcher.runtime.NativeGuest.stableExecLoader(this)?.let { env["DDNATV_EXEC"] = it }
        } else prootEnv

        // The terminal and the bottom desktop run the way the session does: without proot when it does
        val terminalCommand = if (nativeUserland) {
            com.droiddeck.launcher.runtime.NativeGuest.command(root, shellGuest.first(), shellGuest.drop(1))
        } else {
            LinuxRuntime.command(this, sessionRoot, runtimeDir, sharedStorage, binds, shellGuest)
        }
        val terminalHostEnvironment = LinkedHashMap(System.getenv())
        hostEnv.asArray().forEach { entry ->
            val separator = entry.indexOf('=')
            if (separator > 0) terminalHostEnvironment[entry.substring(0, separator)] = entry.substring(separator + 1)
        }
        if (gen == sessionGen && SessionState.running) {
            SessionTerminal.prepare(terminalCommand, terminalHostEnvironment.map { (key, value) -> "$key=$value" }.toTypedArray(), root, gen)
            val (fastPathName, _) = ProotFastPath.hostEnv("")
            BottomDesktop.prepare(desktopGuest, binds, sessionRoot,
                prootEnv.asArray().filterNot { it.startsWith("$fastPathName=") }.toTypedArray(), root, sessionDir, gen, nativeUserland, sharedStorage,
            ) { gen == sessionGen && SessionState.running }
        }

        if (SessionState.mode == MODE_STEAM || SessionState.mode == MODE_DESKTOP) OfflineMode.apply(this, root)
        if (SessionState.mode == MODE_DESKTOP) {
            runCatching { com.droiddeck.launcher.runtime.DesktopLanguage.ensure(this, com.droiddeck.launcher.core.AppLanguage.effective(this)) }
                .onFailure { Log.w(TAG, "desktop language pack: $it") }
        }

        if (SessionState.mode == MODE_STEAM || SessionState.mode == MODE_DESKTOP) {
            val steamOffline = SteamOfflineFollow()
            steamOffline.attach(this)
            components.add(steamOffline)
        }
        val networkLink = LinuxNetworkLinkComponent(this, root)
        networkLink.attach(this)
        networkLink.publish()
        components.add(networkLink)
        val deviceControls = com.droiddeck.launcher.runtime.DeviceControlsComponent(this, root) { activityVisible && screenOn }
        deviceControls.attach(this)
        deviceControls.publish()
        components.add(deviceControls)
        if (gen != sessionGen || !SessionState.running) {
            Log.i(TAG, "session stopped while it was starting; not launching it")
            abandonStart(gen, sessionDir)
            return
        }
        if (!com.droiddeck.launcher.runtime.HostWatchdog.awaitReady()) {
            com.droiddeck.launcher.runtime.HostWatchdog.retryStart(this)
            if (!com.droiddeck.launcher.runtime.HostWatchdog.awaitReady()) {
                Log.w(TAG, "host watchdog did not become ready before component startup")
            }
        }
        val started = ArrayList<SessionPart>()
        try {
            for (part in components.toList()) {
                if (!stillStarting()) {
                    Log.i(TAG, "session stopped while its components were starting; stopping the ${started.size} already started")
                    abandonStart(gen, sessionDir, started)
                    return
                }
                started.add(part)
                part.start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start the session components", e)
            failSession(gen, "COMPONENT_START_FAILED", e.message ?: "Session component could not be started", -1)
            stopSession(-1, gen)
            abandonStart(gen, sessionDir, started)
            return
        }
        // the guest's audio, and a thawed game's ring handed over by ddsnap, connect to the relay as they start
        components.firstNotNullOfOrNull { it as? DirectAudioRelayComponent }?.let { relay ->
            if (!SessionEvents.step("audio-relay") { relay.awaitListening(RELAY_LISTEN_TIMEOUT_MS) }) {
                Log.w(TAG, "audio: the DirectAudio relay did not accept connections within $RELAY_LISTEN_TIMEOUT_MS ms")
            }
        }
        if (!stillStarting()) {
            Log.i(TAG, "session stopped while its audio relay was starting; not launching it")
            abandonStart(gen, sessionDir, started)
            return
        }

        val line = command.joinToString(" ") {
            it.replace("\\", "\\\\").replace(" ", "\\ ")
        }
        watchLaunchRequests(sessionRoot)
        watchSyncWanted(root)
        EsyncPacks.fetchInBackground(this, root)
        val pid = SessionEvents.step("guest-launch") { HostProcess.startUncounted(line, hostEnv.asArray(), root, { status ->
            if (gen != sessionGen) {
                Log.i(TAG, "an earlier session's process ended ($status); the current one carries on")
                return@startUncounted
            }
            val program = programStatus(sessionRoot)
            Log.i(TAG, "session ended: $status" + if (program != null) " (program $program)" else "")
            // A committed dump ends the processes before reporting success.
            val code = program ?: status ?: -1
            // read together: a save that ends clears both under this lock, so no half of that is seen here
            val deferred: Boolean
            val saved: Boolean
            synchronized(saveStateLock) {
                deferred = snapshotSaving && savingGen == gen
                saved = snapshotSaved
            }
            if (program == null && !deferred && !saved) synchronized(stopLock) {
                if (gen == sessionGen && SessionState.running && !SessionState.stopRequested)
                    SessionState.endedByChildLimit = com.droiddeck.launcher.core.PhantomProcessLimit.noteSessionEnd(this, code)
            }
            if (deferred) {
                mainHandler.post {
                    if (snapshotSaving && savingGen == gen) exitDuringSave = code
                    else stopSession(if (snapshotSaved) 0 else code, gen)
                }
            } else stopSession(if (saved) 0 else code, gen)
        }, null, sessionLog) }
        Log.i(TAG, "session pid $pid, log ${sessionLog.path}")
        if (gen != sessionGen || !SessionState.running) {
            Log.i(TAG, "session stopped while its guest was starting; taking it down")
            if (gen == sessionGen) {
                launchWatcher?.stopWatching()
                launchWatcher = null
                syncWatcher?.stopWatching()
                syncWatcher = null
            }
            // The bridge server goes after the guest's programs (the session root's and its workers'): stopped first, it ends
            // every Vulkan client with a device loss, and the logs of a session stopped by hand read like a crash.
            val stopLast = abandonStart(gen, sessionDir, started, bridgeLater = true)
            val workers = ownWorkers
            if (pid > 1) {
                Thread({
                    try {
                        teardown(pid, workerSession = workers)
                        stopLast.forEach { runCatching { it.stop() } }
                    } finally {
                        com.droiddeck.launcher.runtime.HostWatchdog.release(gen)
                    }
                }, "session-teardown").start()
            } else {
                try {
                    com.droiddeck.launcher.runtime.GuestWorkers.stopGuests(workers)
                    stopLast.forEach { runCatching { it.stop() } }
                } finally {
                    com.droiddeck.launcher.runtime.HostWatchdog.release(gen)
                }
            }
            return
        }
        sessionPid = pid
        // Under the lock Stop clears it with, and only while this session still runs: a Stop since the
        // check above has cleared it already, and this would set it again for no running session.
        val uncounted = com.droiddeck.launcher.runtime.GuestWorkers.runsInWorker(pid)
        synchronized(stopLock) {
            if (gen == sessionGen && SessionState.running)
                com.droiddeck.launcher.runtime.GuestWorkers.sessionRootUncounted = uncounted
        }
        if (pid > 1) {
            raiseTracer(pid, gen)
            SessionEvents.guestStarted(pid)
        } else {
            SessionEvents.record("guest.start_failed", mapOf("pid" to pid))
            failSession(gen, "GUEST_START_FAILED", "The guest process could not be started", pid)
            stopSession(-1, gen)
            abandonStart(gen, sessionDir, started)
            return
        }
        if (gen == sessionGen && SessionState.running) {
            val workers = ownWorkers
            suspendController = SessionSuspendController(
                sessionRoot = { sessionPid },
                // Programs handed off to worker processes are not descendants of the session root, and
                // the clock shift applied at resume would move their monotonic time backwards.
                helperRoots = {
                    components.mapNotNull { it.suspendPid().takeIf { pid -> pid > 1 } } +
                        listOfNotNull(BottomDesktop.suspendPid.takeIf { it > 1 }) +
                        (if (workers > 0) com.droiddeck.launcher.runtime.GuestWorkers.guestPids(workers) else emptyList())
                },
                suspendAudio = {
                    val relay = components.firstNotNullOfOrNull { it as? DirectAudioRelayComponent }
                    val relayOutputStopping = relay?.setOutputEnabled(false)
                    if (relayOutputStopping == false) Log.w(TAG, "could not stop DirectAudio output")
                    if (!pulse.setSinkSuspended(true)) Log.w(TAG, "could not suspend audio sink")
                    if (!pulse.setMicSuspended(true)) Log.w(TAG, "could not suspend microphone source")
                    if (relay != null && !relay.awaitMicReleased(MIC_RELEASE_TIMEOUT_MS)) {
                        Log.w(TAG, "microphone still open after ${MIC_RELEASE_TIMEOUT_MS} ms; suspending anyway")
                    }
                    if (relay != null && relayOutputStopping == true && !relay.awaitOutputStopped(OUTPUT_RELEASE_TIMEOUT_MS)) {
                        Log.w(TAG, "DirectAudio output still started after ${OUTPUT_RELEASE_TIMEOUT_MS} ms; suspending anyway")
                    }
                },
                resumeAudio = {
                    if (!pulse.setSinkSuspended(false)) Log.w(TAG, "could not resume audio sink")
                    if (!pulse.setMicSuspended(false)) Log.w(TAG, "could not resume microphone source")
                    val relay = components.firstNotNullOfOrNull { it as? DirectAudioRelayComponent }
                    if (relay?.setOutputEnabled(true) == false) Log.w(TAG, "could not resume DirectAudio output")
                },
                zramControl = File(filesDir, "${LinuxRuntime.DIR}/tmp/.dd-zram"),
                clockControl = File(filesDir, "${LinuxRuntime.DIR}/tmp/.dd-clock"),
                mapClockControl = { WaylandCompositor.nativeSetClockControl(it.path) },
                pagedOut = { processes, unacknowledged, residentKb, swapKb, swapBeforeKb, millis ->
                    Log.i(TAG, "paged out $processes processes ($unacknowledged unacknowledged) in $millis ms: " +
                        "resident ${residentKb / 1024} MB, zram ${swapBeforeKb / 1024} -> ${swapKb / 1024} MB")
                    mainHandler.post {
                        SessionEvents.record("session.paged_out", mapOf(
                            "processes" to processes, "unacknowledged" to unacknowledged, "residentMb" to residentKb / 1024,
                            "swapMb" to swapKb / 1024, "swapBeforeMb" to swapBeforeKb / 1024, "ms" to millis,
                        ))
                    }
                },
                pagedIn = { processes, swapKb, swapBeforeKb, availableKb, millis ->
                    if (processes == 0) {
                        Log.i(TAG, "left ${swapBeforeKb / 1024} MB in zram after resume (${availableKb / 1024} MB available is too little)")
                    } else {
                        Log.i(TAG, "read back $processes processes in $millis ms: zram ${swapBeforeKb / 1024} -> ${swapKb / 1024} MB")
                    }
                    mainHandler.post {
                        SessionEvents.record("session.paged_in", mapOf(
                            "processes" to processes, "swapMb" to swapKb / 1024, "swapBeforeMb" to swapBeforeKb / 1024,
                            "availableMb" to availableKb / 1024, "ms" to millis,
                        ))
                    }
                },
                spilled = { processes, spilledKb, residentKb, millis ->
                    Log.i(TAG, "wrote $processes processes to storage in $millis ms: ${spilledKb / 1024} MB, " +
                        "resident ${residentKb / 1024} MB")
                    mainHandler.post {
                        SessionEvents.record("session.spilled", mapOf(
                            "processes" to processes, "spilledMb" to spilledKb / 1024, "residentMb" to residentKb / 1024,
                            "ms" to millis,
                        ))
                    }
                },
                restored = { processes, unacknowledged, residentKb, millis ->
                    Log.i(TAG, "restored $processes processes ($unacknowledged unacknowledged) from storage in $millis ms: " +
                        "resident ${residentKb / 1024} MB")
                    mainHandler.post {
                        SessionEvents.record("session.restored", mapOf(
                            "processes" to processes, "unacknowledged" to unacknowledged,
                            "residentMb" to residentKb / 1024, "ms" to millis,
                        ))
                    }
                },
            )
            updateDownloadMonitoring()
            mainHandler.post { updateSuspendPolicy() }
        }
    }

    /** [bridgeLater]: the bridge server is not stopped here but returned, for the caller to stop after the guest's
     *  programs (VkBridgeComponent.stopOrder); otherwise nothing is returned. */
    private fun abandonStart(
        gen: Int, sessionDir: File, started: List<SessionPart> = emptyList(), bridgeLater: Boolean = false,
    ): List<SessionPart> {
        val (ended, endedArch) = synchronized(stopLock) {
            if (gen != sessionGen || SessionState.running) null
            else {
                components.clear()
                GpuClockPin.stop(this)
                GameThreadHints.stop()
                runCatching { com.droiddeck.launcher.power.PowerManager.onSessionStop(this) }
                com.droiddeck.launcher.stores.StoreLaunchRequests.stop()
                MemoryLog.stop()
                val ended = synchronized(SessionPaths) {
                    if (SessionPaths.current() == sessionDir) SessionPaths.take() else null
                }
                if (ended != null) SessionArtifacts.collectionStarted(ended)
                ended to SessionState.steamClientArch
            }
        } ?: run {
            if (!bridgeLater) com.droiddeck.launcher.runtime.HostWatchdog.release(gen)
            return emptyList()
        }
        val (stopFirst, bridge) = com.droiddeck.launcher.gpu.VkBridgeComponent.stopOrder(started)
        val stopNow = if (bridgeLater) stopFirst else stopFirst + bridge
        stopNow.forEach {
            try {
                it.stop()
            } catch (e: Exception) {
                Log.w(TAG, "stopping ${it.javaClass.simpleName}", e)
            }
        }
        if (!bridgeLater) com.droiddeck.launcher.runtime.HostWatchdog.release(gen)
        if (ended != null) Thread({ collectSessionArtifacts(ended, endedArch) }, "session-collect").start()
        return if (bridgeLater) bridge else emptyList()
    }

    /** The session-start thread reads this pair for the report while the main thread may replace it. */
    private fun readSuspendSettings(): DeviceReport.ActiveSuspend {
        val policy = SessionPrefs.suspendPolicy(this, SessionState.mode)
        val keep = SessionPrefs.steamDownloadsInBackground(this)
        synchronized(stopLock) {
            suspendPolicy = policy
            steamDownloadsInBackground = keep
        }
        return DeviceReport.ActiveSuspend(policy, keep)
    }

    private fun openSessionFolder(): File {
        val sessionDir = SessionPaths.beginOrCurrent(this)
        val sessionLog = File(sessionDir, "session.log")
        SessionState.logFile = sessionLog
        SessionState.logDirectory = sessionDir
        SessionState.sessionId = sessionDir.name
        SessionState.eventsFile = File(sessionDir, "events.jsonl")
        SessionEvents.record("session.logs_ready", mapOf("logDir" to sessionDir.path))
        if (EnhancedDiagnostics.isActive(this, sessionDir)) SessionEvents.record("diagnostics.enhanced", mapOf("schema" to 1))
        val active = synchronized(stopLock) { DeviceReport.ActiveSuspend(suspendPolicy, steamDownloadsInBackground) }
        DeviceReport.write(this, File(sessionDir, "device.txt"), SessionState.mode, active)
        NetworkReport.write(this, File(sessionDir, "network.txt"))
        SessionLogCapture.start(File(sessionDir, "app.log"), SessionPaths.startedAt(sessionDir))
        MemoryLog.start()
        return sessionDir
    }

    private fun relativeMouseForSession(): Int {
        val game = if (SessionState.mode == MODE_RUN) SessionState.program?.let { "program:$it" }
            else SessionState.gameId?.toLongOrNull()?.toString()
        return com.droiddeck.launcher.input.GesturePrefs.read(this, game).relativeMouseMode
    }

    private fun addClientEnvironment(guest: MutableList<String>, gen: Int, steamHere: Boolean,
                                     agentEnvironment: List<String>, customEnvironment: List<String>, runtimeDir: File) {
        guest.add("/usr/bin/env")
        guest.add("-i")
        guest.add("DROIDDECK_BWRAP_SOCKET=" + com.droiddeck.launcher.runtime.BwrapSpawner.socket(this))
        guest.add("HOME=/root")
        guest.add("USER=root")
        guest.add("PATH=" + LinuxRuntime.GUEST_PATH)
        guest.add("TERM=xterm-256color")
        if (SessionState.mode == MODE_DESKTOP) {
            SessionPrefs.xwaylandRedraw(this).addToGuestEnvironment(guest, DeviceSupport.mali(), Build.DEVICE)
            val appLocale = com.droiddeck.launcher.core.AppLanguage.effective(this)
            guest.add("LANG=" + DesktopLocale.lang(appLocale))
            DesktopLocale.language(appLocale)?.let { guest.add("LANGUAGE=$it") }
        } else {
            guest.add("LANG=C.UTF-8")
        }
        guest.add("DD_STEAM_LANGUAGE=" + SteamLanguage.forLocale(
            com.droiddeck.launcher.core.AppLanguage.effective(this),
            com.droiddeck.launcher.core.AppLanguage.system(this).country,
        ))
        val timeZone = java.util.TimeZone.getDefault().id
        guest.add("TZ=$timeZone")
        guest.add("WINE_HOST_TZ=$timeZone")
        if (SessionState.mode == MODE_STEAM) SessionPrefs.pendingShaderPrecache(this)?.let { guest.add("DD_SHADER_PRECACHE=" + if (it) "1" else "0") }
        guest.add("DD_VALVE_PROTON=" + if (SessionPrefs.ownProtonFirst(this)) "0" else "1")
        guest.add("XDG_RUNTIME_DIR=" + LinuxRuntime.GUEST_RUNTIME_DIR)
        guest.add("XDG_SESSION_TYPE=wayland")
        guest.add("WAYLAND_DISPLAY=wayland-0")
        val restoring = restoreFrom
        val builtLayout = if (restoring != null) null
            else com.droiddeck.launcher.input.GuestLayout.forSession(this, customEnvironment + agentEnvironment,
                com.droiddeck.launcher.input.GuestLayout.guestSettings(LinuxRuntime.rootDir(this)).takeIf { SessionState.mode == MODE_DESKTOP })
        val keyboardLayout = synchronized(stopLock) {
            when {
                gen != sessionGen || !SessionState.running -> null
                restoring != null -> com.droiddeck.launcher.input.GuestLayout.restore(restoring.keyboardLayout, runtimeDir)
                else -> com.droiddeck.launcher.input.GuestLayout.publish(builtLayout, runtimeDir)
            }
        }
        keyboardLayout?.let {
            guest.add("XKB_CONFIG_EXTRA_PATH=${LinuxRuntime.GUEST_RUNTIME_DIR}/xkb")
            guest.add("XKB_DEFAULT_LAYOUT=" + com.droiddeck.launcher.input.GuestLayout.NAME)
        }
        guest.add("DD_ANDROID_CLIPBOARD=" + File(filesDir, "session/android-clipboard").path)
        if (SessionState.mode == MODE_DESKTOP) {
            synchronized(stopLock) {
                SessionState.sessionId?.takeIf { gen == sessionGen }?.also {
                    com.droiddeck.launcher.input.SessionClipboard.clearGuestQueue(this, it)
                }
            }?.let { sessionId ->
                guest.add("DD_GUEST_CLIPBOARD=" + com.droiddeck.launcher.input.SessionClipboard.guestFile(this, sessionId).path)
            }
        }
        guest.add("GAMESCOPE_FORCE_GENERAL_QUEUE=1")
        guest.add("MESA_LOADER_DRIVER_OVERRIDE=zink")
        guest.add("GALLIUM_DRIVER=zink")
        guest.add("LIBGL_KOPPER_DRI2=true")
        val venus = VenusComponent.wanted(this)
        if (venus) {
            VenusComponent.guestEnv(this).forEach { guest.add(it) }
        } else {
            LinuxRuntime.vulkanIcd(this)?.let { guest.add("VK_ICD_FILENAMES=" + it.path) }
        }
        val linuxDriverId = SessionPrefs.linuxDriver(this)
        SessionState.runtimeDriver = linuxDriverId
        com.droiddeck.launcher.gpu.AutoDriverTrial.sessionStarting(
            this,
            com.droiddeck.launcher.wayland.CompositorHost.displayChoice.takeIf { com.droiddeck.launcher.wayland.CompositorHost.isStarted }
                ?: SessionPrefs.androidDriver(this),
            linuxDriverId,
        )
        val bridge = com.droiddeck.launcher.core.DeviceSupport.vkBridge(this)
        val systemDriverSteamPath = SessionPrefs.systemDriverSteamPath(bridge, venus, linuxDriverId)
        if (systemDriverSteamPath) {
            SystemVulkanDriver.addEnvironment(this, guest)
            if (SessionPrefs.steamGpuCompositingChosen(this, SessionState.mode)) guest.add("DD_STEAM_GPU_COMPOSITING=1")
        }
        if (usesFirefoxSoftwareRender(bridge, venus, systemDriverSteamPath, isXclipseRadvSelection(linuxDriverId))) {
            guest.add("DD_FIREFOX_SOFTWARE_RENDER=1")
        }
        com.droiddeck.launcher.wayland.WaylandCompositor.nativeSetDisplayBufferDriver(
            !bridge && !venus && LinuxVulkanDriverManager(this).rendersToDisplayBuffers(linuxDriverId),
        )
        (if (bridge || venus) null else LinuxVulkanDriver.resolveIcdPath(this, linuxDriverId))
            ?.let { guest.add(LinuxVulkanDriver.ENV + "=" + it) }
        // DroidDeck-Bionic games load an Android driver build; this is the one the display uses, for a runtime driver
        // that has none.
        guest.add("DROIDDECK_DISPLAY_DRIVER=" + com.droiddeck.launcher.gpu.TurnipDriver(this).effectiveId())
        if (!com.droiddeck.launcher.core.DeviceSupport.adreno() && lastXwaylandCrashed()) {
            guest.add("XWAYLAND_NO_GLAMOR=1")
            Log.w(TAG, "xwayland: the last session's Xwayland crashed; glamor off for this one (XWAYLAND_NO_GLAMOR=1)")
        }
        if (!com.droiddeck.launcher.core.DeviceSupport.adreno()) guest.add("DD_RAISE_NOFILE=1")
        if (!com.droiddeck.launcher.core.DeviceSupport.adreno()) {
            val kernel = System.getProperty("os.version").orEmpty()
            val old = kernelBefore(kernel, 6, 6)
            val maliNode = LinuxRuntime.gpuStandIn(this) == LinuxRuntime.MALI_DEVICE
            if (old || maliNode) {
                guest.add("GAMESCOPE_DISABLE_EXPLICIT_SYNC=1")
                Log.i(TAG, "gamescope: explicit sync off (" + (if (old) "kernel $kernel has no SYNCOBJ_EVENTFD" else "Mali stand-in node has no syncobjs") + ")")
            }
        }
        if (!bridge && com.droiddeck.launcher.core.DeviceSupport.openDriverActive(this)) {
            if (SessionPrefs.steamGpuCompositing(this)) {
                Log.i(TAG, "steam: GPU web compositing (Setup's \"Steam interface: GPU drawing\")")
            } else {
                guest.add("DD_STEAM_SOFT_COMPOSITING=1")
                Log.i(TAG, "steam: software web compositing for the open driver pair (GPU raster kept)")
            }
            guest.add("DD_OPEN_DRIVER=1")
        }
        if (!bridge) LinuxRuntime.gpuStandIn(this)?.takeIf { it == LinuxRuntime.MALI_DEVICE }?.let { guest.add("DD_DRM_STANDIN=$it") }
        val tuOverride = tuDebugOverride()
        val tuDriver = sysmemDriver(linuxDriverId)
        if (!venus && com.droiddeck.launcher.core.DeviceSupport.adreno()) (tuOverride ?: "sysmem".takeIf { tuDriver || SessionPrefs.tuSysmem(this) })?.let { guest.add("TU_DEBUG=$it") }
        if (SessionPrefs.zinkLazy(this)) {
            guest.add("ZINK_DESCRIPTORS=lazy")
            guest.add("ZINK_DEBUG=compact")
        }
        if (SessionPrefs.glThread(this)) guest.add("mesa_glthread=true")
        if (SessionPrefs.noGlError(this)) guest.add("MESA_NO_ERROR=1")
        guest.add("MESA_DISK_CACHE_DATABASE=1")
        guest.addAll(GpuStatsComponent.guestEnv(LinuxRuntime.rootDir(this)))
        SessionPrefs.graphicsMemoryLimitMb(this).let { mb ->
            guest.addAll(VramCap.guestEnv(mb))
            if (mb > VramCap.OFF) Log.i(TAG, "graphics memory limit: Vulkan reports at most $mb MB of device-local memory")
        }
        guest.addAll(UpscaleComponent.guestEnv(this))
        UpscaleComponent.prepare(this)
        guest.add("GLIBC_TUNABLES=glibc.pthread.rseq=0:glibc.malloc.top_pad=16777216")
        if (SessionState.mode == MODE_STEAM) guest.add("DD_MANGOAPP=" + (if (SessionPrefs.mangoapp(this)) "1" else "0"))
        if (SessionState.mode == MODE_STEAM) guest.addAll(SessionPrefs.steamUiEnvironment(this))
        SessionPaths.current()?.let { SessionArtifacts.markRpcs3Log(it, LinuxRuntime.rootDir(this)) }
        SessionState.steamClientArch = if (steamHere) SessionPrefs.steamClientArch(this) else null
        SessionState.steamClientArch?.let { arch ->
            guest.add("DD_STEAM_CLIENT_ARCH=$arch")
            SessionPaths.current()?.let {
                SessionArtifacts.recordClient(it, arch)
                SessionArtifacts.markSteamLogs(it, File(SessionPrefs.steamRoot(this, arch), "logs"))
            }
        }
        ComponentUpdater.fexLinux(this)?.let { guest.addAll(FexCatalog.environment(it)) }
        if (DownloadSource.mode(this) == DownloadSource.MODE_DIRECT) guest.add("DD_DIRECT_DOWNLOADS=1")
        if (SessionState.mode == MODE_STEAM) {
            guest.add("DD_GAMESCOPE_STRETCH_16X9=" + (if (SessionPrefs.stretch16x9(this)) "1" else "0"))
        }
        if (SessionPrefs.noXalia(this)) guest.add("PROTON_USE_XALIA=0")
        guest.add("DD_SYNC=" + (if (SessionPrefs.fastSync(this)) "1" else "0"))
        guest.add("DD_SYNC_FALLBACK=" + (if (SessionPrefs.syncFallback(this)) "1" else "0"))
        guest.add("DD_FSYNC_FIRST=" + (if (SessionPrefs.fsyncFirst(this)) "1" else "0"))
        guest.add("DD_PACE_CORES=" + (if (SessionPrefs.paceCores(this)) "1" else "0"))
        if (SessionState.mode == MODE_STEAM && SessionPrefs.steamSleep(this)) {
            guest.add(if (SessionPrefs.steamSleepChosen(this)) "DD_STEAM_SLEEP=1" else "DD_STEAM_SLEEP=auto")
        }
        com.droiddeck.launcher.core.SteamSleep.control = File(filesDir, "${LinuxRuntime.DIR}/tmp/.dd-zram")
        File(filesDir, "${LinuxRuntime.DIR}/tmp/.dd-zram.awake").delete()
        guest.add("DD_GAMESCOPE_REALTIME=" + (if (SessionPrefs.gamescopeRealtime(this)) "1" else "0"))
        if (SessionPrefs.cursorComposite(this)) guest.add("DD_CURSOR_COMPOSITE=1")
        relativeMouseForSession().takeIf { it != 0 }?.let { guest.add("gamescope_relative_mouse=$it") }
        if (com.droiddeck.launcher.core.ZramSupport.supported()) {
            guest.add("DD_ZRAM=1")
        }
        guest.add("AUDIO_DIRECT_DECAY=0")
        val extra = customEnvironment + agentEnvironment
        guest.addAll(TurnipEnvironment.gameEnvironment(tuOverride, tuDriver, SessionPrefs.tuSysmem(this), extra))
        if (extra.none { it.startsWith("MESA_NO_ERROR=") }) guest.add("${GAME_PREFIX}MESA_NO_ERROR=")
        extra.forEach { guest.add(it) }
        com.droiddeck.launcher.gpu.TpUbwcHint.forThisDevice(this)?.let { guest.add("${com.droiddeck.launcher.gpu.TpUbwcHint.ENV}=$it") }
        val clientPinned = steamHere && SessionPrefs.clientCpusOverride(this)
        if (clientPinned) {
            guest.add("DD_CLIENT_CPUS=" + CpuCores.listOrAll(SessionPrefs.clientCpus(this)))
        }
        CpuCores.gameLaunchList(SessionPrefs.gameCpus(this), clientPinned)
            .takeIf { it.isNotEmpty() }?.let { guest.add("DD_GAME_CPUS=$it") }
    }

    private val bridgeNoFrameLock = Any()
    private var bridgeStartedAt = 0L
    private var bridgePauseStartedAt = 0L
    private var bridgePausedMs = 0L
    private fun hasPresentationOutput(): Boolean {
        if (xrActivityVisible) return true
        val displays = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (activityVisible && (activityDisplayId == Display.DEFAULT_DISPLAY ||
                displays?.getDisplay(activityDisplayId) != null)) return true
        return sessionDisplayId != Display.DEFAULT_DISPLAY &&
            displays?.getDisplay(sessionDisplayId) != null
    }
    private fun bridgeNoFrameShouldPause(): Boolean =
        SessionState.suspended || !hasPresentationOutput()

    private fun updateBridgeNoFramePauseState() {
        synchronized(bridgeNoFrameLock) {
            if (bridgeStartedAt <= 0L || SessionState.firstFrameSeen) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (bridgeNoFrameShouldPause()) {
                if (bridgePauseStartedAt == 0L) bridgePauseStartedAt = now
            } else if (bridgePauseStartedAt > 0L) {
                bridgePausedMs += now - bridgePauseStartedAt
                bridgePauseStartedAt = 0L
            }
        }
    }

    private fun resetBridgeNoFrameTimer() {
        synchronized(bridgeNoFrameLock) {
            bridgeStartedAt = android.os.SystemClock.elapsedRealtime()
            bridgePausedMs = 0L
            bridgePauseStartedAt = if (bridgeNoFrameShouldPause()) bridgeStartedAt else 0L
        }
    }
    private fun bridgeNoFrameElapsedMs(): Long = synchronized(bridgeNoFrameLock) {
        val now = android.os.SystemClock.elapsedRealtime()
        now - bridgeStartedAt - bridgePausedMs -
            (if (bridgePauseStartedAt > 0L) now - bridgePauseStartedAt else 0L)
    }

    private var clientInstallPendingNow = false
    private var clientInstallWasPending = false

    private fun startVkBridge(guest: MutableList<String>, sessionDir: File) {
        if (!com.droiddeck.launcher.core.DeviceSupport.vkBridge(this)) return
        clientInstallPendingNow = false
        clientInstallWasPending = false
        resetBridgeNoFrameTimer()
        val socket = File(filesDir, "vkbridge/server.sock")
        val bridge = com.droiddeck.launcher.gpu.VkBridgeComponent(socket, File(sessionDir, "vkbridge-server.log"))
        bridge.attach(this)
        components.add(bridge)
        guest.add("DD_VKBRIDGE=1")
        // The Mali compat layer (an implicit layer for the Venus route, on in every Wine process) stays out of bridge sessions:
        // it would sit over the bridge's own ICD. The loader does not load it at all.
        MaliCompatLayer.env(true).forEach { guest.add(it) }
        Log.i(TAG, MaliCompatLayer.BRIDGE_LINE)
        if (SessionPrefs.steamGpuCompositing(this)) guest.add("DD_STEAM_GPU_COMPOSITING=1")
        SessionPrefs.linuxDriver(this).takeIf { it.isNotEmpty() }
            ?.let { runCatching { LinuxVulkanDriver.resolveIcdPath(this, it) }.getOrNull() }
            ?.let { guest.add("DD_VKBRIDGE_FALLBACK_ICD=$it") }
        guest.add("VKBRIDGE_SOCKET=" + socket.path)
        guest.add("VKBRIDGE_CLIENT_LOG=" + File(sessionDir, "vkbridge-client.log").path)
        guest.add("VKBRIDGE_MODE=" + SessionPrefs.vkBridgeMode(this))
        LinuxRuntime.gpuStandIn(this)?.let { node ->
            guest.add("DD_DRM_STANDIN=$node")
            LinuxRuntime.deviceNumbers(node)?.let { guest.add("VKBRIDGE_DRM_RENDER=$it") }
        }
        Log.i(TAG, "vkbridge: on (${com.droiddeck.launcher.core.DeviceSupport.gpuName(this)}, ${SessionPrefs.vkBridgeMode(this)} mode), socket $socket")
    }
    private fun noSteamGame(): Boolean = NoSteamLaunch.running(SessionState.mode, SessionState.program)

    private fun windowsGames(): Boolean = NoSteamLaunch.windowsGames(SessionState.mode, SessionState.program)

    private fun startAudio(guest: MutableList<String>, sessionDir: File, directAudioPack: Boolean): PulseAudioComponent {
        val wantsDirectAudio = directAudioPack &&
            windowsGames() &&
            SessionPrefs.directAudio(this)
        val wantsMic = SessionPrefs.micEnabled(this) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        guest.add("DD_MIC_ENABLED=" + if (wantsMic) "1" else "0")
        guest.add("AUDIO_DIRECT_MIC=" + if (wantsMic) "1" else "0")
        val audioDir = File(filesDir, "directaudio").apply { mkdirs() }
        val relaySocket = File(audioDir, "relay.sock")
        val micFifo = if (wantsMic) File(audioDir, "mic.fifo") else null

        val audioLog = File(sessionDir, "audio.log")
        val pulse = PulseAudioComponent(this, micFifo?.absolutePath)
        pulse.setLogFile(audioLog)
        pulse.attach(this)
        guest.add("PULSE_SERVER=unix:" + pulse.socket().absolutePath)
        components.add(pulse)
        if (wantsDirectAudio || wantsMic) {
            val relay = DirectAudioRelayComponent(relaySocket, micFifo)
            val gen = sessionGen
            relay.onMicEnabled = java.util.function.Consumer { enabled ->
                mainHandler.post {
                    if (gen == sessionGen && SessionState.running && wantsMic) {
                        SessionState.micAvailable = true
                        SessionState.micEnabled = enabled
                    }
                }
            }
            relay.setLogFile(audioLog)
            relay.attach(this)
            components.add(relay)
        }
        if (wantsDirectAudio) {
            guest.add("DD_DIRECTAUDIO=/" + SessionFiles.DIRECTAUDIO_DIR)
            guest.add("AUDIO_DIRECT_RELAY=" + relaySocket.absolutePath)
            val lowLatency = com.droiddeck.launcher.audio.DirectAudioTiming.lowLatencyOutput()
            val timing = com.droiddeck.launcher.audio.DirectAudioTiming.environment(lowLatency)
            guest.addAll(timing)
            Log.i(TAG, "audio: Android output " + (if (lowLatency) "is low-latency; DirectAudio keeps its defaults" else "is not low-latency; DirectAudio uses " + timing.joinToString(" ")))
        }
        Log.i(TAG, "audio: client DirectAudio (in-process sink)" + (if (wantsDirectAudio) " + DirectAudio for games" else "")
            + (if (wantsMic) " + microphone" else "") +
            (if (SessionPrefs.micEnabled(this) && !wantsMic) " (microphone wanted but RECORD_AUDIO not granted)" else ""))
        return pulse
    }

    /** False when a thawed session's virtual pads could not be put back: its programs need them. */
    private fun addControllerEnvironment(guest: MutableList<String>, fakeInputDir: File, sessionDir: File): Boolean {
        DirectControllerSwitch.clear(this)
        FakeInputWriter.prepareRingSlots(fakeInputDir, 5)
        val builtinPad = SessionPrefs.builtinPad(this)
        val hiddenPad = SessionState.mode == MODE_STEAM && !builtinPad &&
            !com.droiddeck.launcher.input.PadBridge.anyControllerConnected()
        com.droiddeck.launcher.input.PadBridge.setFirstSlot(if (hiddenPad) 1 else 0)
        fakeInputDir.listFiles()?.forEach { file ->
            val node = Regex("event(\\d+)").matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
            if (file.name.startsWith(".uinput-") || (node != null && node >= FIRST_VIRTUAL_PAD) ||
                (hiddenPad && node == 0)) file.delete()
        }
        val padsBack = restoreFrom?.let { SessionSnapshots.putBackInput(this, it.id, fakeInputDir) } ?: true
        guest.add("FAKE_EVDEV_DIR=" + fakeInputDir.path)
        val rings = FakeInputWriter.getRingEnv(fakeInputDir)
        val presented = if (hiddenPad) rings?.split(';')?.filterNot { it.startsWith("0=") }?.joinToString(";") else rings
        if (!presented.isNullOrEmpty()) guest.add("FAKE_EVDEV_MEMFD_PATHS=$presented")
        guest.add("FAKE_EVDEV_IDENTITY=xbox360")
        guest.add("FAKE_EVDEV_VIBRATION=1")
        val uinput = !File(Environment.getExternalStorageDirectory(), NO_UINPUT_SWITCH).exists()
        val nativePads = uinput && SessionState.mode == MODE_STEAM &&
            SessionState.steamUi != "desktop" &&
            !File(Environment.getExternalStorageDirectory(), NO_DECK_PAD_SWITCH).exists()
        val wantsDeck = nativePads && builtinPad
        val wantsTouch = wantsDeck && !File(Environment.getExternalStorageDirectory(), NO_STEAM_TOUCH_SWITCH).exists()
        // Slot zero's auxiliary block carries the Bluetooth Steam Controller independently of evdev player slots.
        val tritonRing = SteamDeckPad.pairedControllerRing(rings, nativePads,
            nativePads && SteamControllerBle.hasPairedController(this))
        val wantsTriton = tritonRing != null
        deckBinds = if (wantsDeck || wantsTriton) SteamDeckPad.prepare(this, fakeInputDir.parentFile!!.parentFile!!,
            wantsTouch, wantsTriton, SessionPrefs.padType(SessionPrefs.steamController(this)), builtin = wantsDeck) else emptyList()
        SessionState.deckPad = wantsDeck && deckBinds.isNotEmpty()
        val tritonAvailable = wantsTriton && deckBinds.isNotEmpty()
        if (wantsDeck && !SessionState.deckPad) Log.w(TAG, "deck pad: not available this session; the pad stays an Xbox 360 controller")
        logControllersAtStart()
        com.droiddeck.launcher.input.FakeInputWriter.setLowLatency(SessionPrefs.lowLatency(this))
        if (uinput) {
            guest.add("FAKE_EVDEV_UINPUT=1")
            if (SessionState.deckPad) {
                guest.add("FAKE_EVDEV_DECK=1")
                val padType = SessionPrefs.steamController(this)
                guest.add("FAKE_EVDEV_PAD_TYPE=$padType")
                com.droiddeck.launcher.input.FakeInputWriter.setPadType(SessionPrefs.padType(padType))
                InputSysfsComponent.padTypeChanged(SessionPrefs.padType(padType))
                if (wantsTouch) com.droiddeck.launcher.input.SteamTouchDevice.prepare(fakeInputDir)?.let {
                    guest.add("FAKE_TOUCHCTL_RING=" + it.path)
                }
            }
            if (tritonAvailable) {
                guest.add("FAKE_EVDEV_TRITON=1")
                guest.add("FAKE_EVDEV_TRITON_RING=$tritonRing")
            }
            if (SessionState.deckPad || tritonAvailable)
                guest.add("FAKE_DECK_SYSFS_LISTING=" + SteamDeckPad.listingDir(fakeInputDir.parentFile!!.parentFile!!).path)
        } else if (SessionState.mode == MODE_STEAM) {
            guest.add("FAKE_EVDEV_STEAM_VIRTUAL=1")
        }
        guest.add("SDL_JOYSTICK_DISABLE_UDEV=1")
        guest.add("SDL_HIDAPI_JOYSTICK_DISABLE_UDEV=1")
        if (!SessionState.deckPad && !tritonAvailable) guest.add("SDL_JOYSTICK_HIDAPI=0")
        guest.add("FAKE_EVDEV_LOG=1")
        guest.add("FAKE_EVDEV_LOG_FILE=" + File(sessionDir, "pad.log").path)
        inputSysfs = InputSysfsComponent(fakeInputDir, File(fakeInputDir.parentFile!!.parentFile!!, "sys/input"),
            File(LinuxRuntime.rootDir(this), "run/udev/data"), SessionState.deckPad, !uinput && SessionState.mode == MODE_STEAM)
            .takeIf { it.prepare() }
        SessionState.fakeInputDir = fakeInputDir
        return padsBack
    }

    private fun sessionBinds(
        controllersOn: Boolean,
        fakeInputDir: File,
        sessionDir: File,
        guest: MutableList<String>,
        sessionRoot: File,
        runtimeDir: File,
        sharedStorage: File?,
        fastPath: Boolean,
        reservedBinds: Int,
    ): ArrayList<String> {
        val binds = ArrayList<String>()
        fun bindRoom() = if (fastPath) {
            ProotFastPath.MAX_BINDS - LinuxRuntime.binds(this, sessionRoot, runtimeDir, sharedStorage, binds).size
        } else Int.MAX_VALUE
        if (controllersOn) binds.add(fakeInputDir.path + ":/dev/input")
        if (controllersOn) binds.addAll(deckBinds)
        if (controllersOn) inputSysfs?.let {
            it.attach(this)
            components.add(it)
            binds.addAll(it.binds())
        }
        val battery = BatteryComponent(
            File(filesDir, "session/sys/power_supply"),
            File(LinuxRuntime.rootDir(this), "run/vpower"),
        )
        battery.attach(this)
        components.add(battery)
        binds.add(battery.dir.path + ":/sys/class/power_supply")
        val hwmon = HwmonComponent(File(filesDir, "session/sys/hwmon"), LinuxRuntime.rootDir(this))
        if (hwmon.prepare()) {
            hwmon.attach(this)
            components.add(hwmon)
            binds.add(hwmon.dir.path + ":/sys/class/hwmon")
        }
        binds.addAll(CpuCacheSysfs.binds(File(filesDir, "session/sys/cpu-cache")))
        val cpuStat = CpuStatComponent(File(filesDir, "session/proc-stat"))
        if (cpuStat.prepare()) {
            cpuStat.attach(this)
            components.add(cpuStat)
            binds.add(cpuStat.file.path + ":/proc/stat")
        }
        val gpuMem = GpuMemComponent(File(LinuxRuntime.rootDir(this), "run/droiddeck-hud/gpu-mem"), LinuxRuntime.rootDir(this))
        if (gpuMem.prepare()) {
            gpuMem.attach(this)
            components.add(gpuMem)
        }
        val gpuStats = GpuStatsComponent(File(filesDir, "session/sys/kgsl-3d0"), LinuxRuntime.rootDir(this), HudMetrics(this))
        if (gpuStats.prepare()) {
            gpuStats.attach(this)
            components.add(gpuStats)
            binds.addAll(gpuStats.binds())
        }
        if (controllersOn) components.add(RumbleComponent().also { it.attach(this) })
        if (SessionState.mode == MODE_DESKTOP) components.add(UinputDesktopComponent().also { it.attach(this) })
        val home = File(LinuxRuntime.rootDir(this), "root")
        File(home, "Storage").mkdirs()
        val addedExeFolders = com.droiddeck.launcher.frontend.AddedExes.list(this).map { File(it.folder) }.distinctBy { it.path }
        val addedGameRoots = com.droiddeck.launcher.frontend.AddedGames.roots(this)
        val addedFolders = (addedExeFolders + addedGameRoots.map { it.host }).distinctBy { it.path }
        for (folder in addedFolders) {
            if (com.droiddeck.launcher.files.AllFilesAccess.mayHideFilesIn(folder.path))
                Log.w(TAG, "added games: Android may hide .exe files in $folder because All files access is missing")
        }
        if (sharedStorage != null) {
            binds.add(sharedStorage.path + ":/root/Storage")
        } else {
            val trainerFolders = com.droiddeck.launcher.frontend.Trainers.folders(this)
                .filter { folder -> addedExeFolders.none { folder.startsWith(it) } }
            for (folder in addedExeFolders + trainerFolders) {
                val guest = com.droiddeck.launcher.frontend.AddedGames.guestPath(this, folder) ?: continue
                if (!guest.startsWith("/root/Storage/") || !folder.isDirectory) continue
                File(LinuxRuntime.rootDir(this), guest.removePrefix("/")).mkdirs()
                binds.add(folder.path + ":" + guest)
                Log.i(TAG, "added game: $folder -> $guest (shared storage not mounted)")
            }
        }
        val library = GameStorage.effective(this)
        val staged = ArrayList<Pair<File, List<String>>>()
        steamLibraryMounts = emptyMap()
        var storageDiagnosticLibrary: File? = null
        if (library != null) {
            val problem = GameStorage.prepare(this, library.path)
            if (problem == null) {
                File(LinuxRuntime.rootDir(this), "mnt/droiddeck-sd").mkdirs()
                File(LinuxRuntime.rootDir(this), "mnt/bannerlator-sd").mkdirs()
                try {
                    val configured = File(library.path)
                    val content = SecondaryLibrary.contentPath(configured) { Log.i(TAG, "game storage: native card path not used: $it") }
                    binds.addAll(SecondaryLibrary.binds(filesDir, configured, content = content, problem = stagingProblem(configured)))
                    staged.add(configured to SecondaryLibrary.CARD_GUESTS)
                    storageDiagnosticLibrary = content
                    steamLibraryMounts = SecondaryLibrary.CARD_GUESTS.associateWith { content }
                    val route = if (content === configured) "configured" else "verified-native"
                    Log.i(TAG, "game storage: ${content.path} ($route) -> /mnt/droiddeck-sd (\"${library.label}\"); prefixes and native tools private")
                } catch (e: Exception) {
                    Log.w(TAG, "game storage: private directories could not be prepared; internal only this session", e)
                }
            } else {
                Log.w(TAG, "game storage: $problem; internal only this session")
            }
        } else {
            Log.i(TAG, "game storage: internal only")
        }
        if (SessionState.mode == MODE_STEAM && SessionPrefs.storageDiagnosticsEnabled(this)) {
            val target = storageDiagnosticLibrary ?: File(LinuxRuntime.rootDir(this), "root/.local/share/Steam")
            val device = StorageDiagnostics.writeSnapshot(
                sessionDir, target,
                selectedLibrary = if (storageDiagnosticLibrary != null) "secondary" else "internal",
                removable = storageDiagnosticLibrary != null && library?.let {
                    runCatching { Environment.isExternalStorageRemovable(File(it.path)) }.getOrDefault(false)
                } == true,
            )
            if (device != null) {
                val envAt = guest.indexOf(LinuxRuntime.SESSION_SCRIPT).takeIf { it >= 0 } ?: guest.size
                guest.add(envAt, "DD_STORAGE_DIAGNOSTICS=1")
                guest.add(envAt + 1, "DD_STORAGE_DEVICE=$device")
                guest.add(envAt + 2, "DD_STORAGE_LOG=${File(sessionDir, "storage.log").absolutePath}")
            } else {
                Log.w(TAG, "storage diagnostics: selected library could not be identified; metadata snapshot only")
            }
        }
        for (root in addedGameRoots) {
            if (root.host.isDirectory && root.host.canRead()) {
                File(LinuxRuntime.rootDir(this), root.guest.removePrefix("/")).mkdirs()
                binds.add(root.host.path + ":" + root.guest)
                Log.i(TAG, "added games: ${root.host} -> ${root.guest}")
            } else {
                Log.w(TAG, "added games: ${root.host} is not a readable folder this session")
            }
        }
        for ((host, guest) in com.droiddeck.launcher.stores.StoreInstallRoot.externalRootsForSession(this)) {
            if (host.isDirectory && host.canRead()) {
                File(LinuxRuntime.rootDir(this), guest.removePrefix("/")).mkdirs()
                binds.add(host.path + ":" + guest)
                Log.i(TAG, "store games: $host -> $guest")
            }
        }
        binds.addAll(com.droiddeck.launcher.runtime.UserApps.binds(this))
        val roms = SessionPrefs.romsDir(this).takeIf { it.isNotEmpty() }?.let { File(it) }
        if (roms != null && roms.isDirectory && roms.canRead()) {
            File(home, "ROMs").mkdirs()
            binds.add(roms.path + ":/root/ROMs")
            Log.i(TAG, "roms: $roms -> /root/ROMs")
        } else if (roms != null) {
            Log.w(TAG, "roms: $roms is not a readable folder; /root/ROMs not offered this session")
        }
        val libraries = ArrayList<Pair<String, String>>()
        if (storageDiagnosticLibrary != null && library != null) libraries.add(SecondaryLibrary.CARD_GUESTS[0] to library.label)
        val gamesLibraries = GameStorage.gamesFolderLibraries(this)
        if (gamesLibraries.isNotEmpty()) {
            var room = bindRoom()
            for (games in gamesLibraries) {
                if (games.host.path + ":" + games.guest !in binds) continue
                val problem = GameStorage.prepare(this, games.host.path)
                if (problem != null) {
                    Log.w(TAG, "steam library: $problem")
                    continue
                }
                try {
                    val extra = SecondaryLibrary.binds(filesDir, games.host, listOf(games.guest), problem = stagingProblem(games.host)).drop(1)
                    if (extra.size > room) {
                        Log.w(TAG, "steam library: ${games.host} needs ${extra.size} binds, $room left for the fast path; not a library this session")
                        continue
                    }
                    binds.addAll(extra)
                    room -= extra.size
                    staged.add(games.host to listOf(games.guest))
                    libraries.add(games.guest to games.label)
                    Log.i(TAG, "steam library: ${games.host} -> ${games.guest} (\"${games.label}\")")
                } catch (e: Exception) {
                    Log.w(TAG, "steam library: ${games.host} private directories could not be prepared", e)
                }
            }
        }
        val addedLibraries = ArrayList<SteamLibraries.Entry>()
        val cardPath = storageDiagnosticLibrary?.let { library?.path }?.let { runCatching { File(it).canonicalPath }.getOrDefault(it) }
        for (entry in SteamLibraries.list(this)) {
            if (cardPath != null && SteamLibraries.overlaps(cardPath, runCatching { entry.host.canonicalPath }.getOrDefault(entry.path))) {
                Log.w(TAG, "added steam library: ${entry.path} overlaps the card library; not a library this session")
                continue
            }
            if (!entry.host.isDirectory) {
                Log.w(TAG, "added steam library: ${entry.path} is not attached; not a library this session")
                continue
            }
            val problem = GameStorage.prepare(this, entry.path)
            if (problem != null) {
                Log.w(TAG, "added steam library: $problem")
                continue
            }
            try {
                val room = bindRoom()
                val content = SecondaryLibrary.contentPath(entry.host) { Log.i(TAG, "added steam library: native card path not used: $it") }
                val extra = SecondaryLibrary.binds(filesDir, entry.host, listOf(entry.guest), content, stagingProblem(entry.host))
                if (extra.size > room) {
                    Log.w(TAG, "added steam library: ${entry.path} needs ${extra.size} binds, $room left for the fast path; not a library this session")
                    continue
                }
                File(LinuxRuntime.rootDir(this), entry.guest.removePrefix("/")).mkdirs()
                binds.addAll(extra)
                staged.add(entry.host to listOf(entry.guest))
                libraries.add(entry.guest to entry.label)
                steamLibraryMounts = steamLibraryMounts + (entry.guest to content)
                addedLibraries.add(entry)
                Log.i(TAG, "added steam library: ${content.path} -> ${entry.guest} (\"${entry.label}\")")
            } catch (e: Exception) {
                Log.w(TAG, "added steam library: ${entry.path} private directories could not be prepared", e)
            }
        }
        val x64Libraries = org.json.JSONArray()
        val x64Here = SessionPrefs.steamClientArch(this) == "x86_64" ||
            (SessionState.mode == MODE_DESKTOP &&
                com.droiddeck.launcher.storage.SteamStorage.x64ClientPresent(SessionPrefs.steamRoot(this, "x86_64")))
        if (storageDiagnosticLibrary != null && library != null && x64Here) {
            val x64 = File(library.path, GameStorage.X64_CARD_DIR)
            val problem = GameStorage.prepare(this, x64.path)
            if (problem != null) {
                Log.w(TAG, "x86-64 steam library: $problem")
            } else try {
                val room = bindRoom()
                val extra = SecondaryLibrary.binds(filesDir, x64, listOf(GameStorage.X64_CARD_GUEST), problem = stagingProblem(x64)).drop(1)
                if (extra.size > room) {
                    Log.w(TAG, "x86-64 steam library: $x64 needs ${extra.size} binds, $room left for the fast path; not a library this session")
                } else {
                    binds.addAll(extra)
                    staged.add(x64 to listOf(GameStorage.X64_CARD_GUEST))
                    x64Libraries.put(org.json.JSONObject().put("path", GameStorage.X64_CARD_GUEST).put("label", library.label.replace('"', ' ').replace('\\', ' ')))
                    Log.i(TAG, "x86-64 steam library: $x64 -> ${GameStorage.X64_CARD_GUEST} (\"${library.label}\")")
                }
            } catch (e: Exception) {
                Log.w(TAG, "x86-64 steam library: $x64 private directories could not be prepared", e)
            }
        }
        if (x64Here) for (entry in addedLibraries) {
            val problem = GameStorage.prepare(this, entry.x64Host.path)
            if (problem != null) {
                Log.w(TAG, "x86-64 steam library: $problem")
                continue
            }
            try {
                val room = bindRoom()
                val extra = SecondaryLibrary.binds(filesDir, entry.x64Host, listOf(entry.x64Guest), problem = stagingProblem(entry.x64Host)).drop(1)
                if (extra.size > room) {
                    Log.w(TAG, "x86-64 steam library: ${entry.x64Host} needs ${extra.size} binds, $room left for the fast path; not a library this session")
                    continue
                }
                binds.addAll(extra)
                staged.add(entry.x64Host to listOf(entry.x64Guest))
                x64Libraries.put(org.json.JSONObject().put("path", entry.x64Guest).put("label", entry.label))
            } catch (e: Exception) {
                Log.w(TAG, "x86-64 steam library: ${entry.x64Host} private directories could not be prepared", e)
            }
        }
        try {
            val listing = File(filesDir, "session/steam-libraries-x64.json").apply { parentFile?.mkdirs() }
            listing.writeText(x64Libraries.toString())
            val envAt = guest.indexOf(LinuxRuntime.SESSION_SCRIPT).takeIf { it >= 0 } ?: guest.size
            guest.add(envAt, "DD_X64_STEAM_LIBRARIES=" + listing.path)
        } catch (e: Exception) {
            Log.w(TAG, "x86-64 steam library: the list could not be written; internal storage alone this session", e)
        }
        try {
            val listing = File(filesDir, "session/steam-libraries.json").apply { parentFile?.mkdirs() }
            val json = org.json.JSONArray()
            for ((path, label) in libraries) json.put(org.json.JSONObject().put("path", path).put("label", label.replace('"', ' ').replace('\\', ' ')))
            listing.writeText(json.toString())
            val envAt = guest.indexOf(LinuxRuntime.SESSION_SCRIPT).takeIf { it >= 0 } ?: guest.size
            guest.add(envAt, "DD_STEAM_LIBRARIES=" + listing.path)
        } catch (e: Exception) {
            Log.w(TAG, "steam library: the list could not be written; the card alone this session", e)
        }
        if (SessionState.mode == MODE_DESKTOP) {
            try {
                val listing = File(filesDir, "session/desktop-volumes.json").apply { parentFile?.mkdirs() }
                val volumes = org.json.JSONArray()
                var room = bindRoom()
                for (root in com.droiddeck.launcher.files.StorageRoots.list(this)) {
                    if (!root.removable || !root.readable) continue
                    val path = root.dir.absolutePath
                    if (':' in path || '|' in path || room <= 0) continue
                    binds.add(path)
                    room--
                    volumes.put(org.json.JSONObject().put("path", path).put("label", root.label))
                }
                listing.writeText(volumes.toString())
                val envAt = guest.indexOf(LinuxRuntime.SESSION_SCRIPT).takeIf { it >= 0 } ?: guest.size
                guest.add(envAt, "DD_DESKTOP_VOLUMES=" + listing.path)
            } catch (e: Exception) {
                Log.w(TAG, "desktop volumes: the list could not be written", e)
            }
        }
        for ((host, guests) in staged) {
            try {
                binds.addAll(SecondaryLibrary.runtimeBinds(filesDir, host, guests, bindRoom() - reservedBinds, binds.toSet(), stagingProblem(host)))
            } catch (e: Exception) {
                Log.w(TAG, "steam library: $host runtime directories could not be prepared", e)
            }
        }
        return binds
    }

    private fun stagingProblem(library: File): (String) -> Unit = { Log.w(TAG, "steam library: $library: $it") }

    // The workers' session number of the session running now (GuestWorkers.serve)
    @Volatile private var guestWorkerSession = 0
    // The saved session this one restores, null for a new session
    @Volatile private var restoreFrom: SessionSnapshots.Saved? = null
    // A thaw was asked for by slot and the slot is not there: the start fails instead of opening a new session
    @Volatile private var restoreMissing = false
    @Volatile private var restoreStageFailed = false
    // Set when a thaw's Cancel was accepted (main thread); cleared as the next session starts
    @Volatile private var thawCancelled = false
    // Set once the session's processes were saved and ended: their exit is the session's normal end
    @Volatile private var savedSlot: String? = null
    private var hibernatedSlot: String? = null
    private val snapshotSaved get() = savedSlot != null
    @Volatile private var snapshotSaving = false
    // How the session's process ended while a save was under way (main thread)
    private var exitDuringSave: Int? = null
    // The session generation the running save belongs to
    @Volatile private var savingGen = 0
    private val saveStateLock = Any()

    internal class AutomaticSave(val slot: String) {
        val control = SessionSnapshots.SaveControl()
        @Volatile private var returned = false

        fun onReturn() {
            returned = true
            control.cancelActiveSave()
        }

        fun blocksRetry(failure: SessionSnapshots.Failure?) = failure?.final == true && !control.cancelled

        enum class Outcome { STOP, THAW, RESUME, REFREEZE, WAKE_FAILED }

        fun outcome(
            failure: SessionSnapshots.Failure?, visible: Boolean,
            guestLost: Boolean = false, restoreOutstanding: Boolean = false,
        ): Outcome = when {
            guestLost || restoreOutstanding -> Outcome.WAKE_FAILED
            failure == null && returned && visible -> Outcome.THAW
            failure == null || !failure.untouched -> Outcome.STOP
            visible -> Outcome.RESUME
            else -> Outcome.REFREEZE
        }
    }

    @Volatile private var automaticSave: AutomaticSave? = null
    internal var autoSaveBlockedThisSession = false
        private set

    private fun saveSnapshot() = saveSnapshot(automatic = false)

    internal fun saveSnapshot(automatic: Boolean, slotOverride: String? = null) {
        if (!SessionState.running || !SessionState.snapshotsOn || snapshotSaving) return
        val controller = suspendController
        if (automatic && (autoSaveBlockedThisSession || hasVisibleSurface || !SessionState.suspended ||
            suspendOperationPending || controller == null || SessionState.resumeFailed || SessionState.closing)) return
        if (SessionState.closing) {
            SessionSnapshots.pendingFrame = null
            SessionState.snapshotFailure = "the session is closing"
            SessionState.snapshotSaves++
            return
        }
        cancelAdaptiveSuspend()
        val gen = sessionGen
        val root = SessionState.guestPid
        // A thawed session's programs still name the session they were first started in.
        val spawnSession = restoreFrom?.spawnSession?.takeIf { it > 0 } ?: guestWorkerSession
        val focusedApp = com.droiddeck.launcher.agent.AgentGuest.focus(this)?.optLong("focusedApp", 0L)?.takeIf { it > 0 }
        // 769 is the client's own interface: a session frozen there has no game in front.
        val gameId = if (focusedApp == null) restoreFrom?.gameId?.takeIf { it.isNotEmpty() }
            else focusedApp.takeIf { it != STEAM_UI_APP }?.toString()
        val noRelay = SessionPaths.file(SessionSnapshots.NO_RELAY)?.isFile == true
        val noShim = SessionPaths.file(SessionSnapshots.NO_VKSHIM)?.isFile == true
        val slot = slotOverride ?: restoreFrom?.takeIf { it.auto == automatic }?.id ?: SessionSnapshots.newSlot()
        val inputDir = SessionState.fakeInputDir
        val frame = SessionSnapshots.takeFrame()
        val keyboardLayout = com.droiddeck.launcher.input.GuestLayout.active?.save()
        val background = if (automatic) AutomaticSave(slot) else null
        val control = background?.control ?: SessionSnapshots.SaveControl()
        val saveLock = if (automatic) runCatching {
            getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidDeck:snapshot")
                ?.apply { acquire(12 * 60_000L) }
        }.onFailure { Log.w(TAG, "could not hold the CPU for the save", it) }.getOrNull() else null
        if (background == null) com.droiddeck.launcher.ui.FrozenHandoff.freezing(slot)
        automaticSave = background
        savingGen = gen
        snapshotSaving = true
        exitDuringSave = null
        SessionState.snapshotProgress = 0f
        SessionState.snapshotSealed = false
        SessionState.automaticSnapshot = automatic
        SessionState.savingSnapshot = true
        if (automatic) refreshNotification()
        val progress = { done: Float -> mainHandler.post { if (gen == sessionGen) SessionState.snapshotProgress = done }; Unit }

        fun save(again: Boolean) = SessionSnapshots.save(
            this, slot, root, spawnSession, gameId,
            if (automatic && gameId != null) com.droiddeck.launcher.frontend.LibraryCache.load(this)
                .firstOrNull { it.gameIdString == gameId || Integer.toUnsignedString(it.appId) == gameId }?.name else null,
            inputDir, progress, frame, keyboardLayout,
            again = again, auto = automatic, control = control,
        )

        fun attempt(awake: Boolean): SessionSnapshots.Failure? {
            if (noRelay) return SessionSnapshots.Failure("the session's display relay did not start", untouched = true, final = true)
            if (noShim) return SessionSnapshots.Failure("the session's Vulkan programs run without the snapshot shim", untouched = true, final = true)
            if (!awake) return SessionSnapshots.Failure("the session did not wake up", untouched = true)
            if (!automatic) {
                val asleep = { SessionState.suspended || SessionState.resuming || SessionState.suspending }
                if (asleep()) {
                    mainHandler.post { if (gen == sessionGen) resumeSession() }
                    val until = SystemClock.elapsedRealtime() + 30_000
                    while (asleep() && gen == sessionGen && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
                    if (asleep()) return SessionSnapshots.Failure("the session did not wake up", untouched = true)
                }
            }
            if (control.cancelled) return SessionSnapshots.Failure("save cancelled", untouched = true)
            com.droiddeck.launcher.core.SteamSleep.keepAwake(true, by = "save")
            if (!com.droiddeck.launcher.core.SteamSleep.awake(SAVE_STEAM_WAKE_MS))
                return SessionSnapshots.Failure("Steam's memory did not come back from storage", untouched = true)
            if (gen != sessionGen || !SessionState.running) return SessionSnapshots.Failure("the session ended", untouched = true)
            val first = save(again = false) ?: return null
            if (automatic || first.final || control.cancelled || control.committed || gen != sessionGen || !SessionState.running) return first
            return SessionSnapshots.retried(first, save(again = true))
        }

        var refreezing = false
        fun releaseSaveLock() {
            runCatching { saveLock?.takeIf { it.isHeld }?.release() }
        }

        fun finish(failure: SessionSnapshots.Failure?, awake: Boolean) {
            val lost = !awake && controller?.guestLost == true
            val outstanding = !awake && controller?.restoreOutstanding == true
            val outcome = background?.outcome(failure, hasVisibleSurface, lost, outstanding)
            synchronized(saveStateLock) {
                if (savingGen != gen) return
                if (gen == sessionGen && SessionState.running && failure == null) {
                    savedSlot = slot
                    if (outcome == AutomaticSave.Outcome.THAW) SessionState.autoThawSlot = slot
                    if (outcome == AutomaticSave.Outcome.STOP) hibernatedSlot = slot
                }
                snapshotSaving = false
                automaticSave = null
                SessionState.savingSnapshot = false
                SessionState.automaticSnapshot = false
            }
            if (gen != sessionGen || !SessionState.running) return
            SessionState.snapshotFailure = failure?.why
            SessionState.snapshotSaves++
            val exited = exitDuringSave
            exitDuringSave = null
            if (background != null) {
                if (background.blocksRetry(failure)) autoSaveBlockedThisSession = true
                if (failure != null && exited != null) return stopSession(exited, gen)
                when (checkNotNull(outcome)) {
                    AutomaticSave.Outcome.WAKE_FAILED -> {
                        SessionState.suspended = true
                        SessionState.resumeFailed = true
                        SessionState.resumeFailures++
                        if (lost) autoSaveBlockedThisSession = true
                        if (hasVisibleSurface) resumeSession(panelVisible = false)
                    }
                    AutomaticSave.Outcome.STOP, AutomaticSave.Outcome.THAW -> stopSession(0, gen)
                    AutomaticSave.Outcome.RESUME -> resumeSession(panelVisible = false)
                    AutomaticSave.Outcome.REFREEZE -> {
                        SessionState.suspended = false
                        suspendAttemptFailed = false
                        refreezing = updateSuspendPolicy(onRefrozen = ::releaseSaveLock)
                    }
                }
                if (SessionState.running) refreshNotification()
            } else if (failure != null) {
                Toast.makeText(this, getString(R.string.snapshot_save_failed, failure.why), Toast.LENGTH_LONG).show()
                if (!failure.untouched) stopSession(0, gen)
                else if (exited != null) stopSession(exited, gen)
            } else {
                SessionState.snapshotSealed = true
                mainHandler.postDelayed({
                    if (gen == sessionGen && SessionState.running) stopSession(0, gen)
                    SessionState.snapshotSealed = false
                }, SNAPSHOT_SEALED_MS)
            }
        }

        fun runSave(awake: Boolean) {
            Thread({
                val failure = try {
                    attempt(awake)
                } catch (e: Exception) {
                    Log.w(TAG, "saving the session failed", e)
                    SessionSnapshots.Failure(e.message ?: e.javaClass.simpleName, untouched = !control.committed)
                } finally {
                    com.droiddeck.launcher.core.SteamSleep.keepAwake(false, by = "save")
                }
                try {
                    if (!automatic) {
                        if (failure == null) com.droiddeck.launcher.ui.FrozenHandoff.frozen(slot)
                        else com.droiddeck.launcher.ui.FrozenHandoff.failed()
                    }
                    if (failure?.untouched == false && gen == sessionGen) SessionSnapshots.clearFailedStage(this)
                } finally {
                    mainHandler.post {
                        try {
                            finish(failure, awake)
                        } finally {
                            if (!refreezing) releaseSaveLock()
                        }
                    }
                }
            }, "snapshot-save").start()
        }

        if (automatic) {
            // The panel stays paused and the sleep tokens stay held until the save has an outcome.
            components.forEach { (it as? RumbleComponent)?.quiet(true) }
            checkNotNull(controller).resume(readBack = false, resumeAudioOnWake = false, completion = ::runSave)
        } else runSave(true)
    }

    private fun teardown(prootPid: Int, expectedStartTime: Long? = null, workerSession: Int = guestWorkerSession) {
        fun stillSameProcess(): Boolean = expectedStartTime == null || readStat(prootPid)?.second == expectedStartTime
        if (!stillSameProcess()) return
        // The session's programs that run in worker processes are not descendants of its root.
        val workers = if (expectedStartTime == null) com.droiddeck.launcher.runtime.GuestWorkers.guestPids(workerSession) else emptyList()
        val tree = descendants(prootPid) + workers.flatMap { pid -> listOfNotNull(readStat(pid)?.let { Pair(pid, it.second) }) + descendants(pid) }
        if (!stillSameProcess()) return
        saveWineRegistries(tree)
        android.os.Process.sendSignal(prootPid, 15)
        if (!waitForExit(prootPid, GRACE_MS)) {
            if (!stillSameProcess()) return
            Log.w(TAG, "proot $prootPid did not exit on SIGTERM; killing it")
            android.os.Process.killProcess(prootPid)
        }
        var killed = 0
        for ((pid, started) in tree) {
            val stat = readStat(pid) ?: continue
            if (stat.second != started) continue
            android.os.Process.killProcess(pid)
            killed++
        }
        if (killed > 0) Log.i(TAG, "swept $killed process(es) proot left behind")
        if (expectedStartTime == null) com.droiddeck.launcher.runtime.GuestWorkers.stopGuests(workerSession)
    }

    private fun clearCachedApps() {
        val app = applicationContext
        Thread({
            val before = MemoryReadout.availableMb()
            val result = runCatching { com.droiddeck.launcher.core.WirelessAdbFix.clearCachedApps(app) }
            val after = MemoryReadout.availableMb()
            result.onSuccess { Log.i(TAG, "cached apps closed: available memory $before -> $after MB") }
                .onFailure { Log.w(TAG, "cached apps not closed: ${it.message}") }
        }, "clear-cached-apps").start()
    }

    private fun saveWineRegistries(tree: List<Pair<Int, Long>>) {
        val servers = tree.filter { (pid, started) ->
            readStat(pid)?.second == started && WineProcesses.isWineserver(
                runCatching { File("/proc/$pid/cmdline").readBytes() }.getOrNull(),
                runCatching { File("/proc/$pid/comm").readText() }.getOrNull(),
            )
        }
        if (servers.isEmpty()) return
        servers.forEach { (pid, _) -> android.os.Process.sendSignal(pid, 15) }
        val deadline = System.currentTimeMillis() + WINE_SAVE_MS
        val saved = servers.count { (pid, _) -> waitForExit(pid, (deadline - System.currentTimeMillis()).coerceAtLeast(0)) }
        Log.i(TAG, "wineserver registry save: $saved of ${servers.size} exited after SIGTERM")
    }

    private fun descendants(root: Int): List<Pair<Int, Long>> {
        val started = HashMap<Int, Long>()
        val children = HashMap<Int, MutableList<Int>>()
        File("/proc").listFiles()?.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            val stat = readStat(pid) ?: return@forEach
            started[pid] = stat.second
            children.getOrPut(stat.first) { ArrayList() }.add(pid)
        }
        val out = ArrayList<Pair<Int, Long>>()
        val queue = ArrayDeque<Int>().apply { add(root) }
        val me = android.os.Process.myPid()
        while (queue.isNotEmpty()) {
            for (kid in children[queue.removeFirst()] ?: continue) {
                if (kid <= 1 || kid == me || kid == root) continue
                val when_ = started[kid] ?: continue
                out.add(Pair(kid, when_))
                queue.add(kid)
            }
        }
        return out
    }

    private fun readStat(pid: Int): Pair<Int, Long>? {
        val stat = try { File("/proc/$pid/stat").readText() } catch (e: Exception) { return null }
        val close = stat.lastIndexOf(')')
        if (close < 0 || close + 2 >= stat.length) return null
        val fields = stat.substring(close + 2).trim().split(Regex("\\s+"))
        if (fields.size < 20) return null
        return try { Pair(fields[1].toInt(), fields[19].toLong()) } catch (e: NumberFormatException) { null }
    }

    private fun askSteamToExit(prootPid: Int) {
        if (!File("/proc/$prootPid").exists()) return
        val request = File(LinuxRuntime.sessionRoot(this), "steam-stop")
        try {
            request.writeText("")
        } catch (e: Exception) {
            Log.w(TAG, "could not ask the Steam client to exit", e)
            return
        }
        val started = System.currentTimeMillis()
        if (waitForExit(prootPid, STEAM_PICKUP_MS) || request.exists()) {
            request.delete()
            return
        }
        val exited = waitForExit(prootPid, STEAM_EXIT_MS)
        Log.i(TAG, "Steam client ${if (exited) "exited" else "did not exit"} after ${System.currentTimeMillis() - started} ms")
    }

    private fun waitForExit(pid: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!File("/proc/$pid").exists()) return true
            try { Thread.sleep(50) } catch (e: InterruptedException) { return false }
        }
        return !File("/proc/$pid").exists()
    }

    private fun queueSteamGame(gameId: String?, trainers: String? = null, trainerGame: String? = null) {
        SessionState.gameLaunchPending = false
        if (!GameLaunchLink.validId(gameId.orEmpty()) || !SessionState.running ||
            SessionState.mode != MODE_STEAM || SessionState.stopRequested) {
            Log.w(TAG, "ignored game launch outside a running Steam session")
            return
        }
        val accepted = gameId!!
        if (pendingSteamGameId == null && SteamGameProcess.alreadyRunning(accepted, SessionState.gameId)) {
            Log.i(TAG, "game $accepted is already running; resuming it instead of launching it again")
            if (SessionState.suspended || SessionState.suspending) resumeSession()
            return
        }
        if (!pendingSteamPreviousGamePending) {
            pendingSteamPreviousGameId = SessionState.gameId
            pendingSteamPreviousGamePending = true
        }
        if (pendingSteamGameId != null) {
            Log.i(TAG, "replacing queued game ${pendingSteamGameId} with $accepted")
        }
        pendingSteamTrainers = trainers?.takeIf { it.isNotEmpty() }
        pendingSteamTrainerGame = trainerGame?.takeIf { it.isNotEmpty() }
        pendingSteamGameExitWatchToken = ++gameExitWatchToken
        SessionState.gameId = accepted
        val effectsProfileId = SessionPrefs.screenEffectsProfileId(MODE_STEAM, accepted, null)
        SessionPrefs.setActiveScreenEffectsProfile(this, effectsProfileId)
        SessionPrefs.screenEffects(this, effectsProfileId)
            .push(SessionPrefs.screenEffectsUpscaler(this, effectsProfileId))
        pendingSteamGameId = accepted
        pendingSteamGameGeneration = sessionGen
        if (SessionState.suspended) resumeSession()
        mainHandler.removeCallbacks(flushSteamGame)
        mainHandler.post(flushSteamGame)
    }

    private fun flushQueuedSteamGame() {
        val gameId = pendingSteamGameId ?: return
        val gen = pendingSteamGameGeneration
        val exitWatchToken = pendingSteamGameExitWatchToken
        if (exitWatchToken != gameExitWatchToken) return
        if (gen != sessionGen || !SessionState.running || SessionState.stopRequested ||
            SessionState.mode != MODE_STEAM || SessionState.gameId != gameId ||
            !GameLaunchLink.validId(gameId)) {
            val previousGameId = pendingSteamPreviousGameId
            val queuedProfileId = SessionPrefs.screenEffectsProfileId(MODE_STEAM, gameId, null)
            val canRestore = gen == sessionGen &&
                SessionState.running && !SessionState.stopRequested &&
                SessionState.mode == MODE_STEAM &&
                SessionState.gameId == gameId &&
                SessionPrefs.activeScreenEffectsProfileId(this) == queuedProfileId

            cancelQueuedSteamGame()

            if (canRestore) {
                SessionState.gameId = previousGameId
                val previousProfileId =
                    SessionPrefs.screenEffectsProfileId(MODE_STEAM, previousGameId, null)
                SessionPrefs.setActiveScreenEffectsProfile(this, previousProfileId)
                SessionPrefs.screenEffects(this, previousProfileId)
                    .push(SessionPrefs.screenEffectsUpscaler(this, previousProfileId))
            }
            return
        }
        if (SessionState.suspended) {
            resumeSession(restartRecovery = false)
            mainHandler.postDelayed(flushSteamGame, GAME_LAUNCH_RETRY_MS)
            return
        }
        if (SessionState.phase != SessionPhase.READY) {
            mainHandler.postDelayed(flushSteamGame, GAME_LAUNCH_RETRY_MS)
            return
        }

        val directory = LinuxRuntime.sessionRoot(this)
        val staged = File(directory, STEAM_GAME_REQUEST + ".tmp")
        val request = File(directory, STEAM_GAME_REQUEST)
        val trainers = pendingSteamTrainers
        val trainerGame = pendingSteamTrainerGame
        val written = runCatching {
            directory.mkdirs()
            val trainerRequest = File(directory, TRAINERS_REQUEST)
            val trainerStaged = File(directory, TRAINERS_REQUEST + ".tmp")
            if (trainers != null && trainerGame != null) {
                // Its own list: the guest may still have to read the one of the launch before, of the same game too.
                val list = "$TRAINERS_LIST$gameId-${System.nanoTime()}.json"
                File(directory, list).writeText(trainers)
                trainerStaged.writeText("$trainerGame\n$list\n")
                check(trainerStaged.renameTo(trainerRequest)) { "could not publish trainer request" }
            } else trainerRequest.delete()
            staged.writeText("$gameId\n")
            check(staged.renameTo(request)) { "could not publish Steam game request" }
        }.onFailure { Log.w(TAG, "could not queue Steam game $gameId", it) }.isSuccess
        if (!written) {
            mainHandler.postDelayed(flushSteamGame, GAME_LAUNCH_RETRY_MS)
            return
        }
        pendingSteamGameId = null
        pendingSteamTrainers = null
        pendingSteamTrainerGame = null
        pendingSteamGameGeneration = -1
        pendingSteamGameExitWatchToken = -1
        SessionEvents.record("steam.game_launch_requested", mapOf("gameId" to gameId, "generation" to gen))
        watchGameExit(gameId, gen, exitWatchToken, pendingSteamPreviousGameId)
        Log.i(TAG, "queued Steam game $gameId for the running client")
        com.droiddeck.launcher.runtime.GuestWorkers.expectLaunch(this)
    }

    private fun watchGameExit(
        gameId: String,
        gen: Int,
        token: Int,
        previousGameId: String? = null
    ) {
        Thread({
            var startupRemaining = GAME_START_TIMEOUT_MS
            var lastStartupCheck = android.os.SystemClock.elapsedRealtime()
            var startupWasSuspended = false
            var seen = false
            var goneSince = 0L
            var gamePid: String? = null
            while (token == gameExitWatchToken && gen == sessionGen && SessionState.running && !SessionState.stopRequested) {
                val now = android.os.SystemClock.elapsedRealtime()
                val startupSuspended = SessionState.suspended || SessionState.suspending || SessionState.phase != SessionPhase.READY
                if (!seen) {
                    if (startupSuspended) {
                        startupWasSuspended = true
                        lastStartupCheck = now
                    } else if (startupWasSuspended) {
                        startupWasSuspended = false
                        lastStartupCheck = now
                    } else {
                        startupRemaining -= (now - lastStartupCheck).coerceAtLeast(0L)
                        lastStartupCheck = now
                    }
                }
                gamePid = SteamGameProcess.runningPid(gameId, gamePid)
                if (gamePid != null || gameWindowOpen(gameId)) {
                    if (!seen) {
                        Log.i(TAG, "game $gameId started; tracking its exit")
                        mainHandler.post {
                            if (token == gameExitWatchToken && gen == sessionGen &&
                                pendingSteamPreviousGamePending &&
                                pendingSteamPreviousGameId == previousGameId) {
                                pendingSteamPreviousGameId = null
                                pendingSteamPreviousGamePending = false
                            }
                        }
                    }
                    seen = true
                    goneSince = 0L
                } else if (!seen) {
                    if (!startupSuspended && startupRemaining <= 0L) {
                        mainHandler.post {
                            if (token != gameExitWatchToken || gen != sessionGen ||
                                !SessionState.running || SessionState.stopRequested) {
                                return@post
                            }

                            if (previousGameId != null && steamGameRunning(previousGameId)) {
                                Log.w(TAG, "game $gameId did not start; restoring previous game $previousGameId")
                                SessionState.gameId = previousGameId
                                val previousProfileId =
                                    SessionPrefs.screenEffectsProfileId(MODE_STEAM, previousGameId, null)
                                val failedGameProfileId =
                                    SessionPrefs.screenEffectsProfileId(MODE_STEAM, gameId, null)
                                if (SessionPrefs.activeScreenEffectsProfileId(this@SessionService) == failedGameProfileId) {
                                    SessionPrefs.setActiveScreenEffectsProfile(this@SessionService, previousProfileId)
                                    SessionPrefs.screenEffects(this@SessionService, previousProfileId)
                                        .push(SessionPrefs.screenEffectsUpscaler(this@SessionService, previousProfileId))
                                }
                                pendingSteamPreviousGameId = null
                                pendingSteamPreviousGamePending = false
                                watchGameExit(previousGameId, gen, token)
                            } else {
                                Log.i(TAG, "game $gameId did not start; clearing its screen effects profile")
                                pendingSteamPreviousGameId = null
                                pendingSteamPreviousGamePending = false
                                clearActiveScreenEffectsProfile(gameId, gen, token)
                            }
                        }
                        return@Thread
                    }
                } else if (goneSince == 0L) {
                    goneSince = now
                } else if (now - goneSince >= GAME_EXIT_GRACE_MS) {
                    mainHandler.post {
                        if (SessionPrefs.returnAfterGame(this@SessionService)) {
                            returnAfterGame(gameId, gen, token)
                        } else {
                            clearActiveScreenEffectsProfile(gameId, gen, token)
                        }
                    }
                    return@Thread
                }
                try { Thread.sleep(GAME_EXIT_POLL_MS) } catch (e: InterruptedException) { return@Thread }
            }
        }, "game-exit-watch").start()
    }

    private fun clearActiveScreenEffectsProfile(gameId: String, gen: Int, token: Int) {
        if (token != gameExitWatchToken || gen != sessionGen || !SessionState.running || SessionState.stopRequested) return
        val gameProfileId = SessionPrefs.screenEffectsProfileId(MODE_STEAM, gameId, null)
        if (SessionPrefs.activeScreenEffectsProfileId(this) != gameProfileId) return
        SessionPrefs.setActiveScreenEffectsProfile(this, null)
        SessionPrefs.screenEffects(this, null).push(SessionPrefs.screenEffectsUpscaler(this, null))
    }

    private fun returnAfterGame(
        gameId: String,
        gen: Int,
        token: Int,
        syncDeadline: Long = SystemClock.elapsedRealtime() + MACHLATOR_SYNC_TIMEOUT_MS
    ) {
        mainHandler.postDelayed({
            if (token != gameExitWatchToken || gen != sessionGen || !SessionState.running ||
                SessionState.stopRequested || SessionState.mode != MODE_STEAM ||
                SessionState.gameId != gameId || pendingSteamGameId != null) {
                return@postDelayed
            }

            if (snapshotSaving && savingGen == gen || snapshotSaved) {
                returnAfterGame(gameId, gen, token, syncDeadline)
                return@postDelayed
            }

            if (steamGameRunning(gameId)) {
                Log.i(TAG, "game $gameId is running again; restarting its exit watcher")
                watchGameExit(gameId, gen, token)
                return@postDelayed
            }

            if (SessionState.gameLaunchPending) {
                returnAfterGame(gameId, gen, token, syncDeadline)
                return@postDelayed
            }

            if (SteamGameProcess.running()) {
                Log.i(TAG, "another Steam game is still running after $gameId; checking again")
                returnAfterGame(gameId, gen, token)
                return@postDelayed
            }

            clearActiveScreenEffectsProfile(gameId, gen, token)

            if (!SessionPrefs.returnAfterGame(this)) {
                Log.i(TAG, "return after game disabled; keeping the Steam session open")
                return@postDelayed
            }

            val session = LinuxRuntime.sessionRoot(this)
            // The save upload uses the running Steam client's connection. Explicit Stop still exits immediately.
            if (SystemClock.elapsedRealtime() < syncDeadline && File(session, MACHLATOR_SYNC).isFile) {
                returnAfterGame(gameId, gen, token, syncDeadline)
                return@postDelayed
            }
            val closing = synchronized(SessionState.launchLock) {
                if (!SessionState.gameLaunchPending) SessionState.stopRequested = true
                SessionState.stopRequested
            }
            if (!closing) {
                returnAfterGame(gameId, gen, token, syncDeadline)
                return@postDelayed
            }
            val written = runCatching { File(session, "steam-stop").writeText("") }
                .onFailure { Log.w(TAG, "could not ask the client to exit after game $gameId", it) }.isSuccess
            if (!written) {
                SessionState.stopRequested = false
                return@postDelayed
            }

            SessionEvents.record("steam.return_after_game", mapOf("gameId" to gameId))
            Log.i(TAG, "game $gameId closed: asking the client to exit and returning to the launcher")
            resumeSession(panelVisible = false)
        }, GAME_EXIT_CONFIRM_MS)
    }

    private fun steamGameRunning(gameId: String): Boolean =
        SteamGameProcess.running(gameId) || gameWindowOpen(gameId)

    private fun gameWindowOpen(gameId: String): Boolean =
        SteamGameProcess.windowOpen(gameId, com.droiddeck.launcher.agent.AgentGuest.focus(this))

    private fun resumeSession(panelVisible: Boolean = true, restartRecovery: Boolean = true) {
        cancelAdaptiveSuspend()
        automaticSave?.onReturn()
        // An explicit resume restarts the pacing; an automatic one (XR visibility, a queued launch) only marks a
        // request when an attempt is due, so an exhausted budget leaves the paused overlay idle.
        if (resumeRecovery.request(restartRecovery, SystemClock.elapsedRealtime()) && SessionState.suspended) {
            SessionState.resumeRequested = true
        }
        if (panelVisible) activityVisible = true
        screenOn = readScreenOn()
        manualPauseRequested = false
        manualHold = false
        SessionState.manualPause = false
        suspendDownloadNow = false
        if (steamSleepToken == null && (nativeSleepToken == null || nativeSleepFallback || nativeSleepIdle)) requestSteamWake()
        completeNativeSleep()
        completeSteamSleep()
        suspendAttemptFailed = false
        updateSuspendPolicy()
    }

    private fun cancelQueuedSteamGame(clearMailbox: Boolean = true) {
        mainHandler.removeCallbacks(flushSteamGame)
        pendingSteamGameId = null
        pendingSteamTrainers = null
        pendingSteamTrainerGame = null
        pendingSteamPreviousGameId = null
        pendingSteamPreviousGamePending = false
        pendingSteamGameGeneration = -1
        pendingSteamGameExitWatchToken = -1
        gameExitWatchToken++
        if (clearMailbox) clearSteamGameMailbox()
    }

    private fun clearSteamGameMailbox() {
        val directory = LinuxRuntime.sessionRoot(this)
        File(directory, STEAM_GAME_REQUEST).delete()
        File(directory, STEAM_GAME_REQUEST + ".tmp").delete()
        File(directory, TRAINERS_REQUEST).delete()
        File(directory, TRAINERS_REQUEST + ".tmp").delete()
    }

    private fun killGuestLeftovers(ended: File?) {
        val rootfs = try { File(filesDir, "linuxfs").canonicalPath } catch (e: Exception) { return } + "/"
        val leftovers = GuestLeftovers.find(rootfs, ended, OrphanReaper.spared() + android.os.Process.myPid())
        leftovers.forEach { android.os.Process.killProcess(it) }
        if (leftovers.isNotEmpty()) Log.w(TAG, "killed ${leftovers.size} guest process(es) proot no longer tracked")
    }

    private fun killStragglers() {
        val me = android.os.Process.myPid()
        val procs = File("/proc").listFiles { f -> f.name.all { it.isDigit() } } ?: return
        val spared = OrphanReaper.spared()
        var killed = 0
        for (proc in procs) {
            val pid = proc.name.toIntOrNull() ?: continue
            if (pid == me || pid in spared) continue
            val cmdline = try {
                File(proc, "cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ')
            } catch (e: Exception) {
                continue
            }
            if (STRAGGLERS.none { cmdline.contains(it) }) continue
            android.os.Process.killProcess(pid)
            killed++
        }
        if (killed > 0) Log.w(TAG, "killed $killed leftover process(es) of a previous session")
    }

    private var launchWatcher: android.os.FileObserver? = null

    private fun programStatus(dir: File): Int? =
        runCatching { File(dir, RUN_STATUS).readText().trim().toInt() }.getOrNull()

    private fun watchLaunchRequests(dir: File) {
        launchWatcher?.stopWatching()
        listOf("steam-sleep", "steam-sleep-state", "steam-sleep-ready", "steam-wake", "steam-wake.tmp",
            "steam-native-sleep", "steam-native-sleep.tmp", "steam-native-ready", "steam-native-ready.tmp",
            RUN_STATUS, "$RUN_STATUS.tmp", "epic-game", "epic-game.tmp", com.droiddeck.launcher.stores.epic.EpicClient.PLAYING,
            com.droiddeck.launcher.stores.epic.EpicClient.OPEN, com.droiddeck.launcher.stores.epic.EpicClient.FOCUSED_APP
        ).forEach { File(dir, it).delete() }
        val gen = sessionGen
        @Suppress("DEPRECATION")
        val watcher = object : android.os.FileObserver(dir.path, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == "steam-native-ready") {
                    val request = File(dir, path)
                    val token = runCatching { request.readText().trim() }.getOrNull() ?: return
                    request.delete()
                    mainHandler.post {
                        if (gen != sessionGen || !SessionState.running || token != nativeSleepToken) return@post
                        nativeSleepReady = true
                        nativeSleepTimeout?.let { mainHandler.removeCallbacks(it) }
                        nativeSleepTimeout = null
                        writeSteamSleepState(token, "paused")
                        SessionEvents.record("steam.native_sleep_prepared")
                        updateSuspendPolicy()
                    }
                    return
                }
                if (path == "steam-sleep") {
                    val request = File(dir, path)
                    val token = runCatching { request.readText().trim() }.getOrNull() ?: return
                    request.delete()
                    if (!token.matches(Regex("[a-f0-9]{32}"))) return
                    mainHandler.post {
                        if (gen != sessionGen || !SessionState.running) return@post
                        steamSleepToken = token
                        writeSteamSleepState(token, "paused")
                        suspendAttemptFailed = false
                        Log.i(TAG, "Steam requested session sleep")
                        updateSuspendPolicy()
                    }
                    return
                }
                if (path != null && path.startsWith("desktop-import-") && path.endsWith(".request")) {
                    val request = File(dir, path)
                    val text = runCatching { request.readText() }.getOrNull() ?: return
                    request.delete()
                    importForDesktop(dir, text)
                    return
                }
                if (path != "steam-launch") return
                val file = File(dir, path)
                val text = try { file.readText() } catch (e: Exception) { return }
                file.delete()
                var ui = "desktop"
                var url = ""
                var session = MODE_STEAM
                text.lineSequence().forEach { line ->
                    when {
                        line.startsWith("ui=") -> ui = line.removePrefix("ui=").trim()
                        line.startsWith("url=") -> url = line.removePrefix("url=").trim()
                        line.startsWith("session=") && line.removePrefix("session=").trim() == "desktop" -> session = MODE_DESKTOP
                    }
                }
                Log.i(TAG, "launch request from the session: " + (if (session == MODE_DESKTOP) "the desktop with " else "") +
                    "Steam $ui" + (if (url.isNotEmpty()) " $url" else ""))
                val next = Intent(this@SessionService, com.droiddeck.launcher.SessionActivity::class.java)
                    .putExtra(EXTRA_MODE, session)
                    .putExtra(EXTRA_STEAM_UI, ui)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (url.isNotEmpty()) next.putExtra(EXTRA_STEAM_URL, url)
                SessionState.queueRelaunch(next)
                android.os.Handler(android.os.Looper.getMainLooper()).post { stopSession(0, relaunch = true) }
            }
        }
        watcher.startWatching()
        launchWatcher = watcher
    }

    private val desktopImports = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun importForDesktop(dir: File, text: String) {
        val fields = text.lineSequence().mapNotNull { line ->
            line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1].trim() }
        }.toMap()
        val key = fields["id"]?.takeIf { it.matches(Regex("[0-9a-f]{16}")) } ?: return
        val guestPath = fields["path"]?.takeIf { it.startsWith("/") && !it.contains("/../") } ?: return
        val folder = fields["kind"] == "folder"
        val binds = LinuxRuntime.lastBinds(this).map { BwrapSpawner.Bind.parse(it) }
        val file = File(BwrapSpawner.hostPath(binds, LinuxRuntime.rootDir(this).path, guestPath))
        val context = applicationContext
        val lock = desktopImports.computeIfAbsent(key) { Any() }
        Thread({
            fun imported() = UserApps.desktopImport(context, key, guestPath)?.let { "ok $it" }
            val request = UserApps.Request(
                if (folder) UserApps.Source.Script(file) else UserApps.Source.AppImage(file),
                if (folder) file.parentFile?.name else null, null, mapOf(UserApps.DESKTOP_IMPORT to "$key\n$guestPath"),
            )
            val answer = synchronized(lock) {
                try {
                    imported() ?: UserApps.add(context, request) { _, _ -> }?.let { "error $it" }
                        ?: imported() ?: "error " + context.getString(R.string.user_apps_failed)
                } catch (e: Exception) {
                    Log.e(TAG, "Desktop import of $guestPath", e)
                    "error " + (e.message ?: context.getString(R.string.user_apps_failed))
                }
            }
            Log.i(TAG, "Desktop import of $guestPath: $answer")
            val result = File(dir, "desktop-import-$key.result")
            val partial = File(dir, result.name + ".tmp")
            runCatching { partial.writeText(answer.replace('\n', ' ') + "\n"); partial.renameTo(result) }
        }, "desktop-import").start()
    }

    @Volatile private var syncWatcher: android.os.FileObserver? = null

    private fun watchSyncWanted(root: File) {
        syncWatcher?.stopWatching()
        syncWatcher = null
        val store = EsyncPacks.store(root)
        if (!store.isDirectory) return
        @Suppress("DEPRECATION")
        val watcher = object : android.os.FileObserver(store.path, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path != "wanted.tsv" && path != "tools.tsv") return
                EsyncPacks.fetchInBackground(this@SessionService, root)
            }
        }
        watcher.startWatching()
        syncWatcher = watcher
    }

    @Volatile private var adaptiveTimer: Runnable? = null

    private fun cancelAdaptiveSuspend() = synchronized(stopLock) {
        adaptiveTimer?.let(mainHandler::removeCallbacks)
        adaptiveTimer = null
    }

    private fun adaptivePolicy() = AdaptiveSuspendPolicy(
        delaySeconds = SessionPrefs.adaptiveSuspendDelaySeconds(this),
        lowMemory = SessionPrefs.adaptiveSuspendOnLowMemory(this),
        running = SessionState.running, closing = SessionState.closing, stopRequested = SessionState.stopRequested,
        steam = SessionState.mode == MODE_STEAM, snapshotsOn = SessionState.snapshotsOn,
        suspended = SessionState.suspended, suspending = SessionState.suspending, resuming = SessionState.resuming,
        resumeFailed = SessionState.resumeFailed, saving = snapshotSaving, saved = snapshotSaved,
        blocked = autoSaveBlockedThisSession || suspendOperationPending || suspendController == null,
        downloadsBlocking = downloadsKeepAwake() || downloadFirstPollPending,
        signInHold = signInHold, signInNeedsSession = signInNeedsSession,
        browserActive = browserHandoff.active(SystemClock.elapsedRealtime()),
        activityVisible = activityVisible, xrVisible = xrActivityVisible, screenOn = screenOn,
    )

    private fun updateAdaptiveSuspend(expired: Boolean = false, trim: Int? = null) {
        synchronized(stopLock) {
            val policy = adaptivePolicy()
            when (policy.action(adaptiveTimer != null, expired, trim)) {
                AdaptiveSuspendPolicy.Action.KEEP -> return
                AdaptiveSuspendPolicy.Action.CANCEL -> return cancelAdaptiveSuspend()
                AdaptiveSuspendPolicy.Action.ARM -> {
                    val timer = object : Runnable {
                        override fun run() {
                            if (adaptiveTimer === this) updateAdaptiveSuspend(expired = true)
                        }
                    }
                    adaptiveTimer = timer
                    mainHandler.postDelayed(timer, policy.delaySeconds * 1000L)
                    return
                }
                AdaptiveSuspendPolicy.Action.SAVE -> cancelAdaptiveSuspend()
            }
        }
        if (readScreenOn()) saveSnapshot(automatic = true)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (SessionState.suspended) updateAdaptiveSuspend(trim = level)
    }

    private fun updateSuspendPolicy() {
        updateSuspendPolicy(null)
    }

    private fun updateSuspendPolicy(onRefrozen: (() -> Unit)?): Boolean {
        val refreeze = onRefrozen != null
        if (!SessionState.running) return false
        automaticSave?.let {
            if (hasVisibleSurface) it.onReturn()
            return false
        }
        val hidden = !hasVisibleSurface && !SessionState.closing
        val downloadsBlockingSuspend = (downloadsKeepAwake() || downloadFirstPollPending) && hidden && !suspendDownloadNow
        if (suspendPolicy == SessionPrefs.SUSPEND_MANUAL && hidden && !downloadsBlockingSuspend) {
            manualPauseRequested = true
        } else if (!hidden && !SessionState.suspended) {
            manualPauseRequested = false
        }
        val controller = suspendController ?: return false
        if (downloadsBlockingSuspend && !manualHold) acquireLocks()
        val steamPause = SessionState.mode == MODE_STEAM && (manualHold || !downloadsBlockingSuspend && when (suspendPolicy) {
            SessionPrefs.SUSPEND_AUTO, SessionPrefs.SUSPEND_NATIVE -> hidden
            SessionPrefs.SUSPEND_MANUAL -> manualPauseRequested
            else -> false
        })
        if (!steamPause) {
            completeNativeSleep()
        } else if (nativeSleepToken == null && steamSleepToken == null &&
            !SessionState.suspended && !suspendAttemptFailed) {
            prepareNativeSleep()
        }
        val prepared = SessionState.mode != MODE_STEAM || nativeSleepReady
        val shouldSuspend = refreeze || steamSleepToken != null || (manualHold && prepared) || when (suspendPolicy) {
            SessionPrefs.SUSPEND_AUTO -> hidden && prepared && !downloadsBlockingSuspend
            SessionPrefs.SUSPEND_NATIVE -> hidden && nativeSleepReady && !downloadsBlockingSuspend
            SessionPrefs.SUSPEND_MANUAL -> manualPauseRequested && prepared && !downloadsBlockingSuspend
            else -> false
        }
        val quietRumble = !screenOn || shouldSuspend || SessionState.suspended
        components.forEach { (it as? RumbleComponent)?.quiet(quietRumble) }
        if (freezePending && !shouldSuspend && !freezeCancelled) {
            freezeCancelled = true
            controller.cancelFreeze()
        }
        if (shouldSuspend && SessionState.suspended && !suspendOperationPending) SessionState.resumeRequested = false
        if (shouldSuspend && SessionState.suspended) updateAdaptiveSuspend() else cancelAdaptiveSuspend()
        // A session still held after a failed suspend or resume is released by paced resumes, whatever clears or
        // sets the latch; only an explicit resume (resumeSession) restarts the pacing.
        val held = SessionState.suspended && SessionState.resumeFailed && !shouldSuspend
        if (!suspendOperationPending && resumeRecovery.holds(held, SystemClock.elapsedRealtime())) return false
        val recovering = suspendAttemptFailed && held
        if (suspendOperationPending || (suspendAttemptFailed && !recovering) || shouldSuspend == SessionState.suspended) return false
        val gen = sessionGen
        suspendOperationPending = true
        SessionEvents.record(if (shouldSuspend) "session.suspend_requested" else "session.resume_requested", mapOf(
            "policy" to suspendPolicy, "activityVisible" to activityVisible,
            "screenOn" to screenOn, "display" to sessionDisplayId, "steamSleep" to (steamSleepToken != null),
            "xrActivityVisible" to xrActivityVisible,
            "nativeSleep" to (nativeSleepToken != null),
        ))
        if (shouldSuspend) {
            freezePending = true
            SessionState.suspending = true
            freezeCancelled = false
            val freezeSteamToken = steamSleepToken
            val freezeNativeToken = nativeSleepToken
            val pageOut = refreeze || steamSleepToken != null || nativeSleepToken != null || !activityVisible || !screenOn
            controller.freeze(
                pageOut = pageOut, spill = pageOut && SessionPrefs.diskSpill(this), resumeAudioOnFailure = !refreeze,
            ) { success ->
                val rollbackPending = !success && controller.rollbackPending
                fun finishFreeze() {
                    if (gen != sessionGen || !SessionState.running) return
                    SessionState.suspending = false
                    suspendOperationPending = false
                    freezePending = false
                    if (success) {
                        refreezeAudioOnly = false
                        SessionState.suspended = true
                        updateBridgeNoFramePauseState()
                        SessionState.resumeFailed = false
                        runCatching { com.droiddeck.launcher.power.PowerManager.onSuspendChanged(this, true) }
                        resumeRecovery.reset()
                        SessionEvents.transition(SessionPhase.SUSPENDED, "session.suspended")
                        releaseLocks()
                        refreshNotification()
                    } else {
                        if (nativeSleepToken == freezeNativeToken) completeNativeSleep()
                        if (steamSleepToken == freezeSteamToken) completeSteamSleep()
                        if (freezeCancelled) {
                            SessionEvents.record("session.suspend_cancelled")
                        } else {
                            suspendAttemptFailed = true
                            manualHold = false
                            SessionState.manualPause = false
                            Log.w(TAG, "could not confirm that the session stopped")
                        }
                        // A hidden save also leaves the audio and microphone held until a normal resume.
                        if (rollbackPending || refreeze) {
                            refreezeAudioOnly = refreeze && !rollbackPending
                            SessionState.suspended = true
                            updateBridgeNoFramePauseState()
                            SessionState.resumeFailed = rollbackPending
                            if (rollbackPending) Log.w(TAG, "could not return the session to running after the suspend failed")
                            refreshNotification()
                        }
                    }
                    updateSuspendPolicy()
                }
                mainHandler.post {
                    try {
                        finishFreeze()
                    } finally {
                        onRefrozen?.invoke()
                    }
                }
            }
        } else {
            acquireLocks()
            SessionState.resuming = true
            controller.resume { success ->
                // A loss with another spill still reading back is retried for that one; the loss is kept.
                val lost = !success && controller.guestLost && !controller.restoreOutstanding
                mainHandler.post {
                    if (gen != sessionGen || !SessionState.running) return@post
                    suspendOperationPending = false
                    SessionState.resuming = false
                    SessionState.resumeRequested = false
                    if (success) {
                        refreezeAudioOnly = false
                        SessionState.suspended = false
                        updateBridgeNoFramePauseState()
                        SessionState.resumeFailed = false
                        runCatching { com.droiddeck.launcher.power.PowerManager.onSuspendChanged(this, false) }
                        suspendAttemptFailed = false
                        resumeRecovery.reset()
                        mainHandler.removeCallbacks(retryResume)
                        SessionEvents.transition(SessionEvents.resumePhase(), "session.resumed")
                        refreshNotification()
                    } else if (lost) {
                        // Everything was continued, but a game ended without its memory back: no retry restores
                        // it, and the failure stays reported.
                        refreezeAudioOnly = false
                        SessionState.suspended = false
                        SessionState.resumeFailures++
                        SessionState.resumeFailed = true
                        suspendAttemptFailed = false
                        resumeRecovery.reset()
                        mainHandler.removeCallbacks(retryResume)
                        updateBridgeNoFramePauseState()
                        runCatching { com.droiddeck.launcher.power.PowerManager.onSuspendChanged(this, false) }
                        SessionEvents.transition(SessionEvents.resumePhase(), "session.resume_lost_guest")
                        Log.w(TAG, "a game ended before its memory was read back from storage")
                        refreshNotification()
                    } else {
                        suspendAttemptFailed = true
                        SessionState.resumeFailures++
                        SessionState.resumeFailed = true
                        Log.w(TAG, "could not confirm that the session resumed")
                        resumeRecovery.failed(SystemClock.elapsedRealtime())?.let { mainHandler.postDelayed(retryResume, it) }
                    }
                    updateSuspendPolicy()
                }
            }
        }
        return shouldSuspend
    }

    private fun writeSteamSleepState(token: String, state: String) {
        val dir = LinuxRuntime.sessionRoot(this)
        runCatching {
            val staged = File(dir, "steam-sleep-state.tmp")
            staged.writeText("$token:$state\n")
            check(staged.renameTo(File(dir, "steam-sleep-state")))
        }.onFailure { Log.w(TAG, "could not acknowledge Steam sleep", it) }
    }

    private fun completeSteamSleep() {
        val token = steamSleepToken ?: return
        writeSteamSleepState(token, "awake")
        steamSleepToken = null
    }

    private fun resumeSteamSleepOnReturn() {
        if (!manualHold && suspendPolicy in setOf(SessionPrefs.SUSPEND_AUTO, SessionPrefs.SUSPEND_NATIVE) && hasVisibleSurface) {
            if (steamSleepToken == null && (nativeSleepToken == null || nativeSleepFallback || nativeSleepIdle)) requestSteamWake()
            completeNativeSleep()
            completeSteamSleep()
        }
    }

    private fun prepareNativeSleep() {
        val token = UUID.randomUUID().toString().replace("-", "")
        nativeSleepToken = token
        nativeSleepReady = false
        nativeSleepFallback = false
        nativeSleepIdle = suspendPolicy != SessionPrefs.SUSPEND_NATIVE
        val dir = LinuxRuntime.sessionRoot(this)
        runCatching {
            val staged = File(dir, "steam-native-sleep.tmp")
            staged.writeText(if (nativeSleepIdle) "$token idle\n" else "$token\n")
            check(staged.renameTo(File(dir, "steam-native-sleep")))
        }.onFailure { Log.w(TAG, "could not request Native sleep; using timed pause", it) }
        SessionEvents.record("steam.native_sleep_requested", mapOf("idle" to nativeSleepIdle))
        val gen = sessionGen
        val timeout = Runnable {
            if (gen != sessionGen || !SessionState.running || nativeSleepToken != token) return@Runnable
            nativeSleepTimeout = null
            nativeSleepReady = true
            nativeSleepFallback = true
            writeSteamSleepState(token, "paused")
            SessionEvents.record("steam.native_sleep_timeout")
            updateSuspendPolicy()
        }
        nativeSleepTimeout = timeout
        mainHandler.postDelayed(timeout, 4000L)
    }

    private fun completeNativeSleep() {
        nativeSleepTimeout?.let { mainHandler.removeCallbacks(it) }
        nativeSleepTimeout = null
        val token = nativeSleepToken ?: return
        writeSteamSleepState(token, "awake")
        val dir = LinuxRuntime.sessionRoot(this)
        File(dir, "steam-native-sleep").delete()
        File(dir, "steam-native-ready").delete()
        nativeSleepToken = null
        nativeSleepReady = false
        nativeSleepFallback = false
        nativeSleepIdle = false
    }

    private fun requestSteamWake() {
        if (!SessionState.running || SessionState.mode != MODE_STEAM) return
        val dir = LinuxRuntime.sessionRoot(this)
        runCatching {
            val staged = File(dir, "steam-wake.tmp")
            staged.writeText("wake\n")
            check(staged.renameTo(File(dir, "steam-wake")))
        }.onFailure { Log.w(TAG, "could not request Steam wake", it) }
    }

    /** Background-only: preserve old runtimes until all earlier guest processes are gone. */
    private fun pruneSystemVulkanRuntime() {
        runCatching { SystemVulkanDriver.pruneUnused(this, !OrphanReaper.hasOtherProcesses()) }
            .onFailure { Log.w(TAG, "could not prune unused system Vulkan runtimes", it) }
    }

    private fun finishSessionStop(status: Int, stoppedGen: Int, afterStopped: () -> Unit = {}) {
        mainHandler.post {
            try {
                if (stoppedGen != sessionGen || SessionState.running) {
                    Log.i(TAG, "session $stoppedGen finished stopping after a new one started")
                    return@post
                }
                SessionState.suspended = false
                SessionState.resumeRequested = false
                SessionState.resuming = false
                SessionState.resumeFailed = false
                manualHold = false
                SessionState.manualPause = false
                SessionState.pipActive = false
                pipTask = false
                SessionState.guestPid = -1
                SessionState.snapshotsOn = false
                com.droiddeck.launcher.agent.AgentGuest.stop()
                com.droiddeck.launcher.stores.StoreLaunchRequests.stop()
                Thread({ com.droiddeck.launcher.stores.CloudSaves.uploadAllDirty(applicationContext, "session-end", running = false) }, "cloud-session-end").start()
                runCatching { com.droiddeck.launcher.agent.AgentEnv.endSession(this) }
                    .onFailure { Log.w(TAG, "clearing the agent's session environment", it) }
                releaseLocks()
                MemoryLog.stop()
                com.droiddeck.launcher.core.BackgroundAppLimit.restoreAsync(applicationContext)
                com.droiddeck.launcher.core.RedmagicPerformance.restoreAsync(applicationContext)
                if (status == 0) {
                    SessionEvents.transition(SessionPhase.IDLE, "session.stopped", mapOf("status" to status))
                } else {
                    val code = SessionState.failureCode ?: "GUEST_EXIT"
                    val message = SessionState.failureMessage ?: "Session guest exited with status $status"
                    val failureStatus = SessionState.failureStatus ?: status
                    SessionEvents.fail(code, message, failureStatus)
                }
                SessionState.steamVr = false
                com.droiddeck.launcher.glasses.Glasses.cancelSteamVrStart()
                com.droiddeck.launcher.glasses.Glasses.setVrActive(false)
                com.droiddeck.launcher.glasses.Glasses.set3dForVr(false)
                com.droiddeck.launcher.gpu.AutoDriverTrial.sessionEnded()
                val slot = hibernatedSlot
                hibernatedSlot = null
                if (slot != null) {
                    // Activity visibility intents stop when running clears, before teardown finishes.
                    if (hasVisibleSurface || (SessionActivity.hasStartedScreen && activityDisplayOn())) {
                        SessionState.autoThawSlot = slot
                    } else SessionSnapshots.notifyHibernated(this, slot)
                }
                SessionState.notifyEnded(status)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } finally {
                afterStopped()
            }
        }
    }

    private fun raiseTracer(pid: Int, gen: Int) {
        Thread({
            try {
                Thread.sleep(2000)
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (gen != sessionGen || sessionPid != pid) return@Thread
            val nice = try {
                WaylandCompositor.nativeRaisePriority(pid, TRACER_NICE)
            } catch (t: Throwable) {
                Log.w(TAG, "tracer priority", t)
                return@Thread
            }
            Log.i(TAG, "proot tracer $pid: nice $nice (asked for $TRACER_NICE)")
        }, "tracer-priority").start()
    }

    private fun failSession(gen: Int, code: String, message: String, status: Int?) {
        synchronized(stopLock) {
            if (gen == sessionGen) SessionEvents.fail(code, message, status)
        }
    }

    private fun stopSession(status: Int, gen: Int? = null, relaunch: Boolean = false) {
        if (gen != null && gen != sessionGen) {
            Log.i(TAG, "ignoring a stop from session $gen; session $sessionGen is current")
            return
        }
        completeNativeSleep()
        // The clock shift of a thawed session is for its own programs: what the app runs in the guest afterwards
        // reads the kernel's clocks.
        File(LinuxRuntime.rootDir(this), "tmp/.dd-clock-shift").delete()
        // A thawed session that ran and ends without being frozen again has moved on from what was saved.
        // One that never came up keeps it, to be thawed again or discarded.
        // a stop of an older session that races a newer one's start must not release the newer one's slot
        synchronized(stopLock) {
            if (gen != null && gen != sessionGen) return
            // Held processes cannot answer the request to exit.
            com.droiddeck.launcher.core.SteamSleep.wake()
            gameFocusListener = null
            SessionSnapshots.held = null
        }
        val ranFrom = restoreFrom?.takeIf { origin ->
            savedSlot?.let { it != origin.id } ?: (!thawCancelled && SessionState.firstFrameSeen)
        }
        if (ranFrom != null) restoreFrom = null
        val app = applicationContext
        Thread({ SessionSnapshots.sessionEnded(app, ranFrom) }, "snapshot-settle").start()
        var workers = 0
        val (ended, endedArch) = synchronized(stopLock) {
            if (gen != null && gen != sessionGen) return
            // as it is when running is cleared: startup registers its workers under this lock too
            workers = guestWorkerSession
            cancelQueuedSteamGame()
            gameExitWatchToken++
            npuBridge?.close()
            npuBridge = null
            // also when startup stopped before the guest ran
            com.droiddeck.launcher.runtime.NativeGuest.sessionMode = null
            com.droiddeck.launcher.runtime.GuestWorkers.sessionRootUncounted = null
            if (!SessionState.running) return
            if (relaunch) SessionState.confirmRelaunchStop()
            synchronized(bridgeNoFrameLock) {
                if (bridgeStartedAt > 0L) {
                    updateBridgeNoFramePauseState()
                    if (!SessionState.firstFrameSeen && !clientInstallPendingNow && !clientInstallWasPending &&
                        !(SessionState.mode == MODE_STEAM && SteamDownloadMonitor.clientInstallPending(LinuxRuntime.rootDir(this))) &&
                        bridgeNoFrameElapsedMs() > BRIDGE_NO_FRAME_MS) {
                        Log.w(TAG, "Mali bridge: no first frame in ${BRIDGE_NO_FRAME_MS / 1000} s after client bootstrap; Auto will use Venus")
                        SessionPrefs.setBridgeNoFrame(this, true)
                    }
                    bridgeStartedAt = 0L
                }
            }
            SessionEvents.record("guest.exited", mapOf("status" to status))
            SessionEvents.transition(SessionPhase.STOPPING, "session.stopping", mapOf("status" to status))
            SessionState.running = false
            cancelAdaptiveSuspend()
            automaticSave?.control?.cancelActiveSave()
            SessionSnapshots.clearFrames()
            val ended = SessionPaths.take()
            if (ended != null) SessionArtifacts.collectionStarted(ended)
            ended to SessionState.steamClientArch
        }
        SessionState.micAvailable = false
        SessionState.micEnabled = false
        com.droiddeck.launcher.agent.AgentInput.clear()
        com.droiddeck.launcher.discord.DiscordPresence.stop()
        xrActivityVisible = false
        updateDownloadMonitoring()
        val stoppedGen = sessionGen
        val stoppedSession = SessionState.sessionId
        val launcherEnded = SessionState.mode == MODE_STEAM || SessionState.mode == MODE_DESKTOP || SessionState.program == NoSteamLaunch.EPIC ||
            SessionState.program == NoSteamLaunch.BATTLENET
        SessionState.stopRequested = false
        GpuClockPin.stop(this)
        GameThreadHints.stop()
        runCatching { com.droiddeck.launcher.power.PowerManager.onSessionStop(this) }
        suspendOperationPending = false
        freezePending = false
        SessionState.suspending = false
        launchWatcher?.stopWatching()
        launchWatcher = null
        syncWatcher?.stopWatching()
        syncWatcher = null
        val prootPid = sessionPid
        sessionPid = -1
        // The kept shell goes through the same teardown, which reads its descendants before signalling it.
        val shell = SessionTerminal.detach(sessionGen)?.let { pid -> readStat(pid)?.second?.let { pid to it } }
        val auxiliary = synchronized(auxiliaryProcessesLock) {
            auxiliaryProcesses.toMap().also { auxiliaryProcesses.clear() }
        } + listOfNotNull(shell)
        BottomDesktop.stop(this, stoppedGen)
        val controller = suspendController
        suspendController = null
        if (ended != null) {
            VacDiagnostics.snapshot(this, ended)
        }
        val (stopFirst, stopLast) = com.droiddeck.launcher.gpu.VkBridgeComponent.stopOrder(components)
        fun stopPart(part: com.droiddeck.launcher.core.SessionPart) {
            try {
                part.stop()
            } catch (e: Exception) {
                Log.w(TAG, "stopping ${part.javaClass.simpleName}", e)
            }
        }
        stopFirst.forEach(::stopPart)
        components.clear()
        val collectEnded = {
            if (ended != null) Thread({ collectSessionArtifacts(ended, endedArch) }, "session-collect").start()
        }
        FakeInputWriter.releaseAllRingSlots()
        com.droiddeck.launcher.input.SteamTouchDevice.release()
        val steamClientMayRun = SessionState.mode == MODE_STEAM || SessionState.mode == MODE_DESKTOP
        val finishAfterTeardown: () -> Unit = {
            if (prootPid > 1 || auxiliary.isNotEmpty()) {
                Thread({
                    if (prootPid > 1 && steamClientMayRun) askSteamToExit(prootPid)
                    com.droiddeck.launcher.stores.gog.GogComet.end(stoppedSession)
                    auxiliary.forEach { (pid, started) -> teardown(pid, started) }
                    if (prootPid > 1) teardown(prootPid, workerSession = workers)
                    else com.droiddeck.launcher.runtime.GuestWorkers.stopGuests(workers)
                    killGuestLeftovers(ended)
                    stopLast.forEach(::stopPart)
                    com.droiddeck.launcher.runtime.HostWatchdog.release(stoppedGen)
                    pruneSystemVulkanRuntime()
                    finishSessionStop(status, stoppedGen, collectEnded)
                    if (launcherEnded) importLauncherGames()
                }, "session-teardown").start()
            } else {
                Thread({
                    com.droiddeck.launcher.runtime.GuestWorkers.stopGuests(workers)
                    stopLast.forEach(::stopPart)  // after the guest's programs in workers (see above)
                    com.droiddeck.launcher.runtime.HostWatchdog.release(stoppedGen)
                    pruneSystemVulkanRuntime()
                    com.droiddeck.launcher.stores.gog.GogComet.end(stoppedSession)
                    finishSessionStop(status, stoppedGen, collectEnded)
                    if (launcherEnded) importLauncherGames()
                }, "gog-session-stop").start()
            }
        }
        if (prootPid > 1) acquireLocks()
        if (controller != null) controller.closeAndResume(finishAfterTeardown) else finishAfterTeardown()
    }

    private fun importLauncherGames() {
        runCatching { com.droiddeck.launcher.stores.epic.EpicClientLibrary.importClientGames(this) }
            .onFailure { Log.w(TAG, "client library scan failed: ${it.javaClass.simpleName}") }
        runCatching { com.droiddeck.launcher.stores.battlenet.BattleNetClient.syncAccount(this) }
            .onFailure { Log.w(TAG, "Battle.net sign-in check failed: ${it.javaClass.simpleName}") }
        com.droiddeck.launcher.stores.StoresState.notifyLibraryChanged(this)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The agent's start trampoline finishes once it has started the session; Android removes its task a moment
        // later, often after the service is already up.
        if (rootIntent?.component?.className in setOf(
                com.droiddeck.launcher.agent.AgentStartActivity::class.java.name,
                com.droiddeck.launcher.ui.DualScreenActivity::class.java.name,
                com.droiddeck.launcher.ui.SessionTypingActivity::class.java.name,
                KeepTopActivity::class.java.name)) return
        if (pipTask || xrActivityVisible) {
            Log.i(TAG, "panel task dismissed - retaining the session under its active surface policy")
            activityVisible = false
            updateSuspendPolicy()
            return
        }
        Log.i(TAG, "task removed - ending the session")
        stopSession(0)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopSession(0)
        GameThreadHints.stop()
        runCatching { com.droiddeck.launcher.power.PowerManager.onSessionStop(this) }
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver)
            screenReceiverRegistered = false
        }
        if (displayListenerRegistered) {
            (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(displayListener)
            displayListenerRegistered = false
        }
        downloadMonitorTask?.let(mainHandler::removeCallbacks)
        downloadMonitorTask = null
        downloadMonitorExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null


    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidDeck:session")?.apply {
                    setReferenceCounted(false)
                    acquire(12L * 60L * 60L * 1000L)
                }
            }
            Log.i(TAG, "wake lock held=${wakeLock?.isHeld}")
        } catch (t: Throwable) {
            Log.w(TAG, "no wake lock (${t.message}) - the session may be killed in the background")
        }
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val allowed = DeviceSupport.lowLatencyWifiSafe()
            if (!allowed) Log.i(TAG, "wifi lock skipped: its low-latency mode resets this device")
            @Suppress("DEPRECATION")
            if (allowed && wifiLock?.isHeld != true) {
                wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DroidDeck:session-wifi")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
            Log.i(TAG, "wifi lock held=${wifiLock?.isHeld}")
        } catch (t: Throwable) {
            Log.w(TAG, "no wifi lock (${t.message}) - a backgrounded download may stall")
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "releasing the wake lock", t)
        }
        wakeLock = null
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "releasing the wifi lock", t)
        }
        wifiLock = null
    }


    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.session_channel),
            NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.session_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        manager?.createNotificationChannel(channel)

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, SessionActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, SessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val resume = PendingIntent.getActivity(
            this, 2,
            Intent(this, SessionActivity::class.java)
                .setAction(ACTION_RESUME)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(
                when {
                    automaticSave != null -> R.string.snapshot_saving
                    SessionState.suspended && !refreezeAudioOnly -> R.string.session_notification_paused
                    downloadsKeepAwake() -> R.string.session_notification_downloads
                    else -> R.string.session_notification
                }
            ))
            .setContentIntent(open)
            .apply {
                if (SessionState.suspended && automaticSave == null) {
                    addAction(Notification.Action.Builder(null, getString(R.string.resume_session), resume).build())
                } else if (automaticSave == null && downloadsKeepAwake()) {
                    val suspend = PendingIntent.getService(
                        this@SessionService, 3,
                        Intent(this@SessionService, SessionService::class.java).setAction(ACTION_SUSPEND_NOW),
                        PendingIntent.FLAG_IMMUTABLE,
                    )
                    addAction(Notification.Action.Builder(null, getString(R.string.suspend_now), suspend).build())
                }
            }
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_session), stop).build())
            .setOngoing(true)
            .setShowWhen(false)
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun downloadsKeepAwake(): Boolean =
        downloadActive && (steamDownloadsInBackground || clientInstallActive) &&
            SessionState.mode == MODE_STEAM && suspendPolicy != SessionPrefs.SUSPEND_NEVER

    private fun downloadWatchWanted(): Boolean =
        SessionState.running && SessionState.mode == MODE_STEAM && suspendPolicy != SessionPrefs.SUSPEND_NEVER &&
            (steamDownloadsInBackground || !SessionState.firstFrameSeen)

    private fun runOnDownloadMonitor(task: () -> Unit) {
        try {
            downloadMonitorExecutor.execute(task)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.d(TAG, "download monitor already shut down")
        }
    }

    private fun updateDownloadMonitoring() {
        if (!downloadWatchWanted()) {
            val wasActive = downloadActive
            downloadMonitorTask?.let(mainHandler::removeCallbacks)
            downloadMonitorTask = null
            runOnDownloadMonitor { steamDownloadMonitor.reset() }
            downloadActive = false
            downloadFirstPollPending = false
            if (clientInstallActive) SessionEvents.record("steam.client_download", mapOf("active" to false))
            clientInstallActive = false
            if (wasActive) refreshNotification()
            return
        }
        if (downloadMonitorTask != null) return
        val poll = object : Runnable {
            override fun run() {
                if (downloadMonitorTask !== this) return
                if (!downloadWatchWanted()) {
                    downloadMonitorTask = null
                    updateDownloadMonitoring()
                    updateSuspendPolicy()
                    return
                }
                val root = LinuxRuntime.rootDir(this@SessionService)
                val wasActive = downloadActive
                val wasInstalling = clientInstallActive
                clientInstallWasPending = clientInstallPendingNow
                clientInstallPendingNow = SteamDownloadMonitor.clientInstallPending(root)
                if (clientInstallPendingNow) {
                    clientInstallWasPending = true
                } else if (clientInstallWasPending && bridgeStartedAt > 0L) {
                    resetBridgeNoFrameTimer()
                    clientInstallWasPending = false
                }
                clientInstallActive = !SessionState.firstFrameSeen &&
                    (clientInstallActive || clientInstallPendingNow)
                val receivedBytes = TrafficStats.getUidRxBytes(android.os.Process.myUid())
                val client = SessionState.steamClientArch
                val mounts = steamLibraryMounts
                val self = this
                val finish = { monitored: Boolean ->
                    if (downloadMonitorTask === self) {
                        downloadActive = clientInstallActive || monitored
                        if (wasInstalling != clientInstallActive) {
                            SessionEvents.record("steam.client_download", mapOf("active" to clientInstallActive))
                            if (wasInstalling && !clientInstallActive && bridgeStartedAt > 0L) {
                                resetBridgeNoFrameTimer()
                            }
                        }
                        if (wasActive != downloadActive) refreshNotification()
                        downloadFirstPollPending = false
                        updateSuspendPolicy()
                        mainHandler.postDelayed(self, DOWNLOAD_POLL_MS)
                    }
                }
                if (clientInstallActive || !steamDownloadsInBackground) {
                    finish(false)
                    return
                }
                runOnDownloadMonitor {
                    val monitored = runCatching { steamDownloadMonitor.poll(root, receivedBytes = receivedBytes, client = client, mounts = mounts) }
                        .getOrDefault(false)
                    mainHandler.post { finish(monitored) }
                }
            }
        }
        downloadMonitorTask = poll
        downloadFirstPollPending = steamDownloadsInBackground
        mainHandler.post(poll)
    }

    private fun logControllersAtStart() {
        val pads = ArrayList<String>()
        for (id in android.view.InputDevice.getDeviceIds()) {
            val d = android.view.InputDevice.getDevice(id) ?: continue
            if (!com.droiddeck.launcher.input.PadBridge.isFromController(d)) continue
            pads.add(String.format(java.util.Locale.ROOT, "\"%s\" (%04x:%04x)", d.name, d.vendorId, d.productId))
        }
        Log.i(TAG, "controllers at start: " + (if (pads.isEmpty()) "none" else pads.joinToString(", ")) +
            "; presented to the guest as " + if (SessionState.deckPad) "switchable, starting as " + SessionPrefs.steamController(this)
            else if (SessionState.mode == MODE_STEAM && !SessionPrefs.builtinPad(this)) "one per connected controller, no built-in pad"
            else "an Xbox 360 controller")
    }

    companion object {
        private const val TAG = "SessionService"

        internal fun usesFirefoxSoftwareRender(bridge: Boolean, venus: Boolean, systemDriverSteamPath: Boolean, xclipseRadv: Boolean): Boolean =
            !bridge && !venus && !systemDriverSteamPath && xclipseRadv
        private const val TRACER_NICE = -6
        private const val MIC_RELEASE_TIMEOUT_MS = 5_000L
        private const val OUTPUT_RELEASE_TIMEOUT_MS = 2_000L
        private const val TU_DEBUG_SWITCH = "Download/droiddeck-tu-debug"
        private const val GAME_PREFIX = "DROIDDECK_GAME_"
        private const val LEGACY_ENV_SWITCH = "Download/droiddeck-env"
        private const val ENV_SWITCH_NAME = "droiddeck-env"

        fun envSwitchFile(context: Context): File? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                context.getExternalFilesDir(null)?.let { File(it, ENV_SWITCH_NAME) }
            else null
        internal const val CHANNEL_ID = "session"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.droiddeck.launcher.STOP_SESSION"
        private const val ACTION_CANCEL_THAW = "com.droiddeck.launcher.CANCEL_THAW"
        const val ACTION_RESUME = "com.droiddeck.launcher.RESUME_SESSION"
        private const val ACTION_SAVE_SNAPSHOT = "com.droiddeck.launcher.SAVE_SESSION"
        /** Restores the session saved to storage (SessionSnapshots) instead of starting a new one. */
        const val EXTRA_RESTORE_SNAPSHOT = "com.droiddeck.launcher.RESTORE_SNAPSHOT"
        /** Which frozen session to restore; the newest without it. */
        const val EXTRA_SNAPSHOT_SLOT = "com.droiddeck.launcher.SNAPSHOT_SLOT"
        private const val STEAM_UI_APP = 769L
        private const val SNAPSHOT_SEALED_MS = 900L
        private const val SAVE_STEAM_WAKE_MS = 15_000L
        private const val RELAY_LISTEN_TIMEOUT_MS = 3_000L
        const val ACTION_SUSPEND_NOW = "com.droiddeck.launcher.SUSPEND_NOW"
        private const val ACTION_PAUSE_NOW = "com.droiddeck.launcher.PAUSE_NOW"
        private const val ACTION_PIP_BEGIN = "com.droiddeck.launcher.PIP_BEGIN"
        const val ACTION_LAUNCH_GAME = "com.droiddeck.launcher.LAUNCH_STEAM_GAME"
        const val ACTION_HOME_GUIDE = "com.droiddeck.launcher.HOME_GUIDE"
        const val ACTION_AGENT_START = "com.droiddeck.launcher.AGENT_START"
        private const val ACTION_MIC_CHANGED = "com.droiddeck.launcher.MIC_CHANGED"
        private const val ACTION_SUSPEND_POLICY_CHANGED = "com.droiddeck.launcher.SUSPEND_POLICY_CHANGED"
        private const val ACTION_ACTIVITY_VISIBLE = "com.droiddeck.launcher.ACTIVITY_VISIBLE"
        private const val ACTION_ACTIVITY_HIDDEN = "com.droiddeck.launcher.ACTIVITY_HIDDEN"
        private const val ACTION_ACTIVITY_DISPLAY = "com.droiddeck.launcher.ACTIVITY_DISPLAY"
        private const val ACTION_ACTIVITY_DISPLAY_CHANGED = "com.droiddeck.launcher.ACTIVITY_DISPLAY_CHANGED"
        private const val EXTRA_DISPLAY_ID = "displayId"
        private const val EXTRA_ACTIVITY_DISPLAY_ID = "activityDisplayId"
        private const val ACTION_XR_ACTIVITY_VISIBLE = "com.droiddeck.launcher.XR_ACTIVITY_VISIBLE"
        private const val ACTION_XR_ACTIVITY_HIDDEN = "com.droiddeck.launcher.XR_ACTIVITY_HIDDEN"
        private const val ACTION_SIGN_IN_HOLD = "com.droiddeck.launcher.SIGN_IN_HOLD"
        private const val EXTRA_HOLD = "hold"
        private const val EXTRA_HOLD_RESUMES = "holdResumes"
        private const val ACTION_BROWSER_HANDOFF = "com.droiddeck.launcher.BROWSER_HANDOFF"
        private const val BROWSER_HANDOFF_TIMEOUT_MS = 10 * 60_000L
        private const val ACTION_TRACK_AUXILIARY = "com.droiddeck.launcher.TRACK_AUXILIARY"
        private const val ACTION_STOP_AUXILIARY = "com.droiddeck.launcher.STOP_AUXILIARY"
        private const val ACTION_AUXILIARY_EXITED = "com.droiddeck.launcher.AUXILIARY_EXITED"
        private const val EXTRA_AUXILIARY_PID = "auxiliaryPid"
        private val STRAGGLERS = listOf("droiddeck-session", "gamescope", "Xwayland", "steamrtarm64",
            "steamwebhelper", "linuxfs/opt/android-host/proot", "/libproot.so", "pulseaudio/libpulseaudio.so")
        private const val GRACE_MS = 1200L
        private const val BRIDGE_NO_FRAME_MS = 60_000L
        private const val WINE_SAVE_MS = 3000L
        private const val STEAM_PICKUP_MS = 1500L
        private const val STEAM_EXIT_MS = 10_000L
        private const val GAME_LAUNCH_RETRY_MS = 250L
        private const val DOWNLOAD_POLL_MS = 2_000L
        private const val STEAM_GAME_REQUEST = "steam-game"
        private const val TRAINERS_REQUEST = "trainers-game"
        private const val TRAINERS_LIST = "trainers-for-"
        private const val GAME_URL_PREFIX = "steam://rungameid/"
        private const val GAME_START_TIMEOUT_MS = 20 * 60_000L
        private const val GAME_EXIT_GRACE_MS = 10_000L
        private const val GAME_EXIT_CONFIRM_MS = 2_000L
        private const val MACHLATOR_SYNC = "machlator-cloud-pending"
        private const val MACHLATOR_SYNC_TIMEOUT_MS = 120_000L
        private const val GAME_EXIT_POLL_MS = 2_000L
        private const val NO_PAD_SWITCH = "Download/droiddeck-no-pad"
        private const val NO_UINPUT_SWITCH = "Download/droiddeck-no-uinput"
        private const val NO_DECK_PAD_SWITCH = "Download/droiddeck-no-deck-pad"
        private const val NO_STEAM_TOUCH_SWITCH = "Download/droiddeck-no-steam-touch"
        private const val FIRST_VIRTUAL_PAD = 16

        const val EXTRA_MODE = "mode"
        const val MODE_STEAM = "steam"
        const val MODE_DESKTOP = "lxqt"
        const val MODE_RUN = "run"
        const val EXTRA_PROGRAM = "program"
        private const val RUN_STATUS = "run-status"
        const val EXTRA_PROGRAM_ARGS = "programArgs"
        const val EXTRA_STEAM_UI = "steamUi"
        const val EXTRA_STEAM_URL = "steamUrl"
        // Set by the first-party Library play action on the private SessionActivity/Service path.
        // Never copied from an exported intent or Agent command.
        internal const val EXTRA_FRONTEND_STEAM_GAME = "com.droiddeck.launcher.FRONTEND_STEAM_GAME"
        const val EXTRA_GAME_ID = "gameId"
        // The added game's trainers, written by the frontend when it launches the game: the session
        // cannot look the game up again, and an empty list must mean "no trainers", not "not found".
        const val EXTRA_TRAINERS = "trainers"
        const val EXTRA_TRAINER_GAME = "trainerGame"

        fun start(
            context: Context, mode: String = MODE_STEAM, program: String? = null,
            steamUi: String? = null, steamUrl: String? = null, programArgs: Array<String>? = null,
            gameId: String? = null,
            displayId: Int = Display.DEFAULT_DISPLAY,
            frontendSteamGame: Boolean = false,
            restore: Boolean = false,
            restoreSlot: String? = null,
            trainers: String? = null,
            trainerGame: String? = null,
        ) {
            SteamClientPrefetch.cancel()
            SessionState.activityDisplayId = displayId
            val intent = Intent(context, SessionService::class.java).putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_DISPLAY_ID, displayId)
                .putExtra(EXTRA_ACTIVITY_DISPLAY_ID, displayId)
            if (restore) intent.putExtra(EXTRA_RESTORE_SNAPSHOT, true)
            if (restore && restoreSlot != null) intent.putExtra(EXTRA_SNAPSHOT_SLOT, restoreSlot)
            if (program != null) intent.putExtra(EXTRA_PROGRAM, program)
            if (programArgs != null) intent.putExtra(EXTRA_PROGRAM_ARGS, programArgs)
            if (steamUi != null) intent.putExtra(EXTRA_STEAM_UI, steamUi)
            if (steamUrl != null) intent.putExtra(EXTRA_STEAM_URL, steamUrl)
            if (frontendSteamGame) intent.putExtra(EXTRA_FRONTEND_STEAM_GAME, true)
            if (gameId != null) intent.putExtra(EXTRA_GAME_ID, gameId)
            if (trainers != null) intent.putExtra(EXTRA_TRAINERS, trainers)
            if (trainerGame != null) intent.putExtra(EXTRA_TRAINER_GAME, trainerGame)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        /** Saves the running Steam session to storage and ends it. */
        /** Saves the session to storage: through its screen when it has one up (which takes its picture first). */
        fun saveToStorage(context: Context) {
            val screen = SessionState.freezeScreen
            if (screen != null) screen() else saveNow(context)
        }

        fun saveNow(context: Context) {
            if (SessionState.running) context.startService(Intent(context, SessionService::class.java).setAction(ACTION_SAVE_SNAPSHOT))
        }

        fun stop(context: Context) {
            if (!SessionState.running) {
                SessionState.stopRequested = true
                SessionState.installCancellation?.cancel()
                return
            }
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_STOP))
        }

        /** Gives up a start that has not come up: a thaw keeps its frozen session, any other start is stopped as by [stop]. */
        fun cancelThaw(context: Context) {
            if (!SessionState.running) return stop(context)
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_CANCEL_THAW))
        }

        fun beginPip(context: Context) {
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_PIP_BEGIN))
        }

        fun setActivityVisible(context: Context, visible: Boolean, displayId: Int = contextDisplayId(context)) {
            if (!SessionState.running) return
            val action = if (visible) ACTION_ACTIVITY_VISIBLE else ACTION_ACTIVITY_HIDDEN
            SessionState.activityDisplayId = displayId
            context.startService(Intent(context, SessionService::class.java).setAction(action)
                .putExtra(EXTRA_DISPLAY_ID, displayId)
                .putExtra(EXTRA_ACTIVITY_DISPLAY_ID, displayId))
        }

        fun setActivityDisplay(context: Context, displayId: Int) {
            if (!SessionState.running) return
            SessionState.activityDisplayId = displayId
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_ACTIVITY_DISPLAY)
                .putExtra(EXTRA_DISPLAY_ID, displayId))
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_ACTIVITY_DISPLAY_CHANGED)
                .putExtra(EXTRA_ACTIVITY_DISPLAY_ID, displayId))
        }

        @Suppress("DEPRECATION")
        private fun contextDisplayId(context: Context): Int {
            val activity = context as? android.app.Activity ?: return Display.DEFAULT_DISPLAY
            return if (Build.VERSION.SDK_INT >= 30) activity.display?.displayId ?: activity.windowManager.defaultDisplay.displayId
            else activity.windowManager.defaultDisplay.displayId
        }

        fun setXrActivityVisible(context: Context, visible: Boolean) {
            if (!SessionState.running) return
            val action = if (visible) ACTION_XR_ACTIVITY_VISIBLE else ACTION_XR_ACTIVITY_HIDDEN
            context.startService(Intent(context, SessionService::class.java).setAction(action))
        }

        fun holdForSignIn(context: Context, hold: Boolean, resume: Boolean = true) {
            if (!SessionState.running) return
            context.startService(
                Intent(context, SessionService::class.java).setAction(ACTION_SIGN_IN_HOLD)
                    .putExtra(EXTRA_HOLD, hold)
                    .putExtra(EXTRA_HOLD_RESUMES, resume),
            )
        }

        fun holdForBrowserHandoff(context: Context) {
            if (!SessionState.running) return
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_BROWSER_HANDOFF))
        }

        fun pause(context: Context) {
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_PAUSE_NOW))
        }

        fun resume(context: Context) {
            if (!SessionState.running) return
            if (SessionState.suspended) SessionState.resumeRequested = true
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_RESUME))
        }

        fun launchGame(
            context: Context, gameId: String,
            trainers: String? = null, trainerGame: String? = null,
        ): Boolean {
            synchronized(SessionState.launchLock) {
                if (!GameLaunchLink.validId(gameId) || !SessionState.running ||
                    SessionState.mode != MODE_STEAM || SessionState.stopRequested) return false
                SessionState.gameLaunchPending = true
            }
            return runCatching {
                context.startService(
                    Intent(context, SessionService::class.java)
                        .setAction(ACTION_LAUNCH_GAME)
                        .putExtra(EXTRA_GAME_ID, gameId)
                        .putExtra(EXTRA_TRAINERS, trainers)
                        .putExtra(EXTRA_TRAINER_GAME, trainerGame),
                )
                true
            }.getOrElse {
                SessionState.gameLaunchPending = false
                false
            }
        }

        fun setMicEnabled(context: Context, enabled: Boolean) {
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_MIC_CHANGED)
                .putExtra("enabled", enabled))
        }

        fun suspendPolicyChanged(context: Context) {
            if (!SessionState.running) return
            context.startService(Intent(context, SessionService::class.java).setAction(ACTION_SUSPEND_POLICY_CHANGED))
        }

        fun stopTerminalProcess(context: Context, pid: Int) {
            if (pid > 1) context.startService(
                Intent(context, SessionService::class.java)
                    .setAction(ACTION_STOP_AUXILIARY)
                    .putExtra(EXTRA_AUXILIARY_PID, pid),
            )
        }

        fun registerTerminalProcess(context: Context, pid: Int) {
            if (pid > 1) context.startService(
                Intent(context, SessionService::class.java)
                    .setAction(ACTION_TRACK_AUXILIARY)
                    .putExtra(EXTRA_AUXILIARY_PID, pid),
            )
        }

        fun terminalProcessExited(context: Context, pid: Int) {
            if (pid > 1) context.startService(
                Intent(context, SessionService::class.java)
                    .setAction(ACTION_AUXILIARY_EXITED)
                    .putExtra(EXTRA_AUXILIARY_PID, pid),
            )
        }
    }
}
