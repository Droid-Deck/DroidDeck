package com.droiddeck.launcher.power

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.hud.MangoReadings
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One second of what the chip is doing, for the page. */
class PowerLive(
    val fps: Double = 0.0,
    val socC: Double? = null, // Conservative raw sensor maximum for power control, not display.
    val fanPercent: Int? = null,
    val watts: Double? = null,
    val clustersMhz: List<Int> = emptyList(),
    val batteryC: Double? = null,
    val hoursLeft: Double? = null,
    val thermalStatus: Int = 0,
    val displayChipC: Int? = null,
)

/** Why DroidDeck stopped writing while the session carries on. */
enum class PowerPause { SOMETHING_ELSE, REFUSED }

class PowerUiState {
    var hardware: Hardware? by mutableStateOf(null)
    var fanPresent: Boolean by mutableStateOf(false)
    var fanScaled: Boolean by mutableStateOf(false)
    var access: PowerAccess by mutableStateOf(PowerAccess.NONE)
    var config: PowerConfig by mutableStateOf(PowerConfig())
    var perGame: Boolean by mutableStateOf(false)
    var active: Boolean by mutableStateOf(false)
    var status: AutoStatus by mutableStateOf(AutoStatus.WARMING_UP)
    var paused: PowerPause? by mutableStateOf(null)
    var foreign: List<ForeignLimit> by mutableStateOf(emptyList())
    var foreignPending: Boolean by mutableStateOf(false)
    var live: PowerLive by mutableStateOf(PowerLive())
    var ceilings: List<Int> by mutableStateOf(emptyList())
    var current: Limits? by mutableStateOf(null)
    var rootOffered: Boolean by mutableStateOf(false)
    var tuners: List<String> by mutableStateOf(emptyList())
    var deviceMode: Int? by mutableStateOf(null)
    var menus: Boolean by mutableStateOf(false)
    var onMenus: Boolean by mutableStateOf(false)
    var sleep: Boolean by mutableStateOf(false)
    var asleep: Boolean by mutableStateOf(false)
    var foreignChoice: ForeignChoice? by mutableStateOf(null)
}

/**
 * Owns the Power feature while a session runs. It writes nothing until the user has switched Power on for the game,
 * records the device's state before the first write, puts it back when the game or the session ends, and stops writing
 * the moment something else changes a limit it set.
 */
object PowerManager {
    private const val TAG = "PowerManager"
    private const val TICK_MS = 250L
    private const val SECOND_MS = 1000L
    private const val REFUSED_LIMIT = 3
    private const val GPU_PRESSURE = 0.5
    private const val GPU_FLOOR = 0.35
    private const val FAN_FALLBACK = 50
    private const val CPU_FLOOR = 0.35
    private const val MAIN_FLOOR = 0.5
    private const val VENDOR_FAN = -100
    private const val STOP_WAIT_S = 6L
    private const val WATCH_FILE = "/data/local/tmp/ddpw.sh"
    private const val WATCH_MARKER = "/data/local/tmp/ddpw.m"
    private const val WATCH_LOOP = "/data/local/tmp/ddpw.w"

    val ui = PowerUiState()

    /** Previews fill [ui] by hand; this keeps a page opening in one from reading the real device over it. */
    @Volatile internal var previewing = false

    /**
     * Every read and write runs on this one thread, so the device service is never asked two things at once and the UI
     * thread never waits on it: the page only posts here and reads [ui].
     */
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "power").apply { isDaemon = true } }
    private val frameClock = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "power-frames").apply { isDaemon = true } }
    private val scheduleLock = Any()
    private val pageObservers = AtomicInteger(0)
    @Volatile private var sessionActive = false
    @Volatile private var needAutoFrames = false
    @Volatile private var stepTask: ScheduledFuture<*>? = null
    @Volatile private var frameTask: ScheduledFuture<*>? = null
    @Volatile internal var appContext: Context? = null
    @Volatile private var steamGame: String? = null
    private var lastScene = PowerScene.NONE
    private var sleepApplied = false
    private var ownershipLost = false
    @Volatile private var targetListener: (Int) -> Unit = {}
    @Volatile private var decision: ForeignChoice? = null

    internal var writer: PowerWriter? = null
    internal var fs: SysFs = RealSysFs
    internal var screenOnOverride: ((Context) -> Boolean)? = null
    private var fanInfo: FanInfo? = null
    private var sensors: PowerSensors? = null
    private var temperatureReadings: MangoReadings? = null

    private var game: String? = null
    private var governor: AutoGovernor? = null
    private var bounds: Limits? = null
    private var saved: Saved? = null
    private var applied: Limits? = null
    private var unverifiedWrite = false
    private val uncertainCpu = HashMap<Int, MutableSet<Int>>()
    private val uncertainGpu = HashSet<Int>()
    private val uncertainFloorCpu = HashSet<Int>()
    private var uncertainFloorGpu = false
    private var touchedFan = false
    private var appliedGovernor: String? = null
    private var appliedDeviceMode: Int? = null
    private var pausedBoosts = false
    private var fanApplied = -1
    private val fanHold = FanHold()
    private var configKey = ""
    private var refused = 0
    private val buckets = ConcurrentLinkedDeque<Double>()
    @Volatile private var lastFrames = 0L
    @Volatile private var lastFramesAt = 0L

    private fun post(block: () -> Unit) {
        worker.execute { runCatching(block).onFailure { Log.w(TAG, "power", it) } }
    }

    /** How an Auto frame target reaches the session's frame limit; 0 hands the saved limit back. */
    fun setTargetListener(listener: (Int) -> Unit) {
        targetListener = listener
    }

    /** The game with focus inside a Steam session, as the session screen sees it; null on the Steam menu. */
    fun setSteamGame(id: String?) {
        steamGame = id
        appContext?.let { GameSpaceFan.update(it, gameRunning()) }
    }

    fun syncGameSpaceFan(context: Context) {
        GameSpaceFan.update(context, gameRunning(), now = true)
    }

    /** Steam's menus count as between games; any other session is treated as a game. */
    private fun gameRunning(): Boolean =
        SessionState.running && (SessionState.mode != SessionService.MODE_STEAM || steamGame != null)

    private fun currentGame(): String? =
        if (SessionState.mode == SessionService.MODE_RUN) SessionState.gameId else steamGame

    internal enum class LiveReadMode { NONE, THERMAL_ONLY, FULL }

    internal fun shouldSampleFrames(
        sessionActive: Boolean,
        suspended: Boolean,
        pageVisible: Boolean,
        needAutoFrames: Boolean,
    ): Boolean = sessionActive && !suspended && (pageVisible || needAutoFrames)

    internal fun liveReadMode(
        suspended: Boolean,
        pageVisible: Boolean,
        managing: Boolean,
        config: PowerConfig,
        hasFan: Boolean,
    ): LiveReadMode = when {
        suspended -> LiveReadMode.NONE
        pageVisible -> LiveReadMode.FULL
        managing && (config.mode == PowerMode.AUTO || (hasFan && (config.fan == FanMode.STEADY || config.fan == FanMode.CURVE))) ->
            LiveReadMode.THERMAL_ONLY
        else -> LiveReadMode.NONE
    }

    internal fun hasStepTask(): Boolean = synchronized(scheduleLock) { stepTask != null }
    internal fun hasFrameTask(): Boolean = synchronized(scheduleLock) { frameTask != null }

    private fun syncSchedules() {
        synchronized(scheduleLock) {
            val suspended = SessionState.suspended
            val wantStep = sessionActive && (!suspended || ui.sleep)
            if (wantStep && stepTask == null) {
                stepTask = worker.scheduleWithFixedDelay({
                    runCatching { step() }.onFailure { Log.w(TAG, "power step", it) }
                }, SECOND_MS, SECOND_MS, TimeUnit.MILLISECONDS)
            } else if (!wantStep && stepTask != null) {
                stepTask?.cancel(false)
                stepTask = null
            }

            val wantFrames = shouldSampleFrames(
                sessionActive = sessionActive,
                suspended = suspended,
                pageVisible = pageObservers.get() > 0,
                needAutoFrames = needAutoFrames,
            )
            if (wantFrames && frameTask == null) {
                lastFrames = runCatching { WaylandCompositor.gameFrameCount() }.getOrDefault(0L)
                lastFramesAt = SystemClock.elapsedRealtime()
                buckets.clear()
                frameTask = frameClock.scheduleAtFixedRate({ countFrames() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
            } else if (!wantFrames && frameTask != null) {
                frameTask?.cancel(false)
                frameTask = null
                buckets.clear()
            }
        }
    }

    fun onSessionStart(context: Context) {
        appContext = context.applicationContext
        steamGame = null
        synchronized(scheduleLock) {
            sessionActive = true
            needAutoFrames = false
            sleepApplied = false
            stepTask?.cancel(false)
            frameTask?.cancel(false)
            stepTask = null
            frameTask = null
            buckets.clear()
        }
        post {
            recover(context)
            probe(context)
            reloadConfig()
            syncSchedules()
        }
        syncSchedules()
    }

    /** Puts everything back before the session goes; waits a few seconds at most for the device service. */
    fun onSessionStop(context: Context) {
        steamGame = null
        GameSpaceFan.update(context, gameRunning = false, now = true)
        synchronized(scheduleLock) {
            sessionActive = false
            needAutoFrames = false
            stepTask?.cancel(false)
            frameTask?.cancel(false)
            stepTask = null
            frameTask = null
            buckets.clear()
        }
        runCatching {
            worker.submit {
                val hw = ui.hardware
                val w = writer
                if (hw != null && hw.supported && w != null && saved != null && !ownershipLost) {
                    checkForeignOwnership(context, hw, w)
                }
                restore(context, endPause = true)
                lastScene = PowerScene.NONE
                ui.asleep = false
                ui.active = false
                decision = PowerStore.foreignChoice(context)
            }.get(STOP_WAIT_S, TimeUnit.SECONDS)
        }.onFailure { Log.w(TAG, "restore at session end did not finish; the watchdog will", it) }
    }

    fun onSuspendChanged(context: Context, suspended: Boolean) {
        appContext = context.applicationContext
        if (suspended) needAutoFrames = false
        syncSchedules()
        if (suspended && ui.sleep) post { step() }
    }

    /** Tracks when the Power drawer page is visible so live telemetry and frame counting run only when needed. */
    fun setPageVisible(context: Context, visible: Boolean) {
        if (previewing) return
        if (visible) {
            pageObservers.incrementAndGet()
            appContext = context.applicationContext
            syncSchedules()
            post {
                if (ui.hardware == null) probe(context)
                reloadConfig()
                if (!SessionState.suspended) ui.live = readLive(context, LiveReadMode.FULL, needBatteryC = true)
            }
        } else {
            pageObservers.updateAndGet { (it - 1).coerceAtLeast(0) }
            syncSchedules()
        }
    }

    /** Opens the page: reads what is there so the page is right before the first tick. */
    fun refresh(context: Context) {
        if (previewing) return
        appContext = context.applicationContext
        post {
            if (ui.hardware == null) probe(context)
            reloadConfig()
            if (!SessionState.suspended) ui.live = readLive(context, LiveReadMode.FULL, needBatteryC = true)
        }
    }

    fun update(context: Context, config: PowerConfig, perGame: Boolean = ui.perGame) {
        ui.config = config
        val target = game
        post {
            // Focus can move to another game before this runs; an edit made on one game's page never lands on another.
            if (game != target) return@post
            PowerStore.save(context, game, config, perGame)
            ui.config = config
            ui.perGame = PowerStore.hasGameConfig(context, game)
        }
    }

    fun setSleep(context: Context, on: Boolean) {
        ui.sleep = on
        post {
            PowerStore.setSleep(context, on)
            syncSchedules()
        }
    }

    fun setMenus(context: Context, on: Boolean) {
        post {
            PowerStore.setMenus(context, on)
            ui.menus = on
        }
    }

    fun forgetGame(context: Context) {
        post {
            PowerStore.forgetGame(context, game)
            reloadConfig()
        }
    }

    fun backToStock(context: Context) {
        post {
            val off = ui.config.copy(enabled = false, fan = FanMode.STOCK)
            PowerStore.save(context, game, off, perGame = false)
            ui.config = off
            restore(context, endPause = true)
            ui.active = false
        }
    }

    fun chooseForeign(context: Context, choice: ForeignChoice, remember: Boolean) {
        post {
            PowerStore.setForeignChoice(context, if (remember) choice else null)
            decision = choice
            ui.foreignChoice = choice
            ui.foreignPending = false
        }
    }

    fun chooseForeignAgain(context: Context) {
        post {
            PowerStore.setForeignChoice(context, null)
            decision = null
            ui.foreignChoice = null
            restore(context, endPause = true)
            ui.foreignPending = ui.foreign.isNotEmpty()
            ui.active = false
        }
    }

    /** Starts over from what is there now: a fresh baseline and watchdog, as at the start of a game. */
    fun resume() {
        post {
            val context = appContext ?: return@post
            restore(context, endPause = true)
        }
    }

    /** Root is never asked for on its own: the page offers it and this runs once the user taps. */
    fun allowRoot(context: Context) {
        context.getSharedPreferences("power", Context.MODE_PRIVATE).edit().putBoolean("root.allowed", true).apply()
        post { probe(context) }
    }

    private fun probe(context: Context) {
        val w = PowerWriters.pick(context)
        writer = w
        fs = if (w != null) PrivilegedSysFs(w) else RealSysFs
        val hw = HardwareProbe.read(fs)
        ui.hardware = hw
        ui.access = w?.access ?: PowerAccess.NONE
        ui.rootOffered = w == null && PowerWriters.rootCouldWork()
        ui.tuners = PowerTuners.installed(context)
        ui.deviceMode = w?.let { PowerDevice.read(it) }
        ui.menus = PowerStore.menus(context)
        ui.sleep = PowerStore.sleep(context)
        fanInfo = w?.let { PowerFan.detect(it) }
        sensors = PowerSensors(if (w != null) fs else null)
        ui.fanPresent = fanInfo != null
        ui.fanScaled = fanInfo?.period != null
        if (!hw.supported) return
        val now = HardwareProbe.limits(fs, hw)
        ui.current = now
        if (now != null && saved == null) {
            val foreign = ForeignLimits.detect(hw, now)
            ui.foreign = foreign
            decision = decision ?: PowerStore.foreignChoice(context)
            ui.foreignChoice = decision
            ui.foreignPending = foreign.isNotEmpty() && decision == null
        }
    }

    private fun reloadConfig() {
        val context = appContext ?: return
        game = currentGame()
        ui.config = PowerStore.load(context, game)
        ui.perGame = PowerStore.hasGameConfig(context, game)
    }

    private fun recover(context: Context) {
        if (PowerStore.snapshot(context) == null) return
        val w = PowerWriters.pick(context)
        val hw = HardwareProbe.read(if (w != null) PrivilegedSysFs(w) else RealSysFs)
        if (w == null || !hw.supported) {
            Log.w(TAG, "state left over from an earlier session; kept until it can be restored")
            return
        }
        recover(context, w, hw)
    }

    /** Restores a snapshot an earlier restore left behind. True when nothing is left over. */
    private fun recover(context: Context, w: PowerWriter, hw: Hardware): Boolean {
        val stale = PowerSnapshot.decode(PowerStore.snapshot(context)) ?: return true
        var ok = w.run(PowerScripts.restore(hw, stale).joinToString("\n")) && restored(w, hw, stale, limits = true)
        stale.performanceMode?.let { ok = PowerDevice.set(w, it) && ok }
        stale.fan?.let { ok = PowerFan.restore(w, it) && ok }
        if (!ok) {
            Log.w(TAG, "could not restore all the state left over from an earlier session; trying again next time")
            return false
        }
        w.exec("rm -f $WATCH_MARKER $WATCH_FILE $WATCH_LOOP $WATCH_LOOP.p")
        PowerStore.setSnapshot(context, null)
        Log.w(TAG, "restored state left over from an earlier session")
        return true
    }

    /** Any display that is on counts, so a game shown on an external display is not put to sleep with the phone. */
    private fun screenOn(context: Context): Boolean {
        screenOnOverride?.let { return it(context) }
        if (context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != false) return true
        val displays = context.getSystemService(android.hardware.display.DisplayManager::class.java)?.displays.orEmpty()
        return displays.any { it.state == android.view.Display.STATE_ON }
    }

    private fun countFrames() {
        if (!sessionActive || SessionState.suspended) return
        val now = SystemClock.elapsedRealtime()
        val frames = runCatching { WaylandCompositor.gameFrameCount() }.getOrDefault(lastFrames)
        val dt = (now - lastFramesAt).coerceAtLeast(1) / 1000.0
        buckets.addLast((frames - lastFrames) / dt)
        lastFrames = frames
        lastFramesAt = now
        while (buckets.size > (4 * SECOND_MS / TICK_MS).toInt()) buckets.pollFirst()
    }

    internal fun step() {
        val context = appContext ?: return
        val suspended = SessionState.suspended
        if (suspended) {
            needAutoFrames = false
            syncSchedules()
            if (!ui.sleep) return
            val hw = ui.hardware
            val w = writer
            if (hw == null || !hw.supported || w == null || ui.foreignPending ||
                decision == ForeignChoice.READ_ONLY) return
            val screenOn = screenOn(context)
            if (screenOn) {
                if (lastScene == PowerScene.SLEEP) {
                    sleepApplied = false
                    if (!ownershipLost) checkForeignOwnership(context, hw, w)
                    if (saved != null) restore(context, endPause = false)
                    lastScene = PowerScene.NONE
                    ui.asleep = false
                    ui.active = false
                }
                return
            }
            if (ui.paused != null) return
            if (lastScene == PowerScene.SLEEP && sleepApplied) return
        } else {
            GameSpaceFan.update(context, gameRunning())
        }
        val activeGame = currentGame()
        if (activeGame != game) {
            if (saved != null) restore(context, endPause = false)
            reloadConfig()
        }
        val screenOn = if (ui.sleep) screenOn(context) else true
        val scene = PowerProfiles.scene(
            screenOn, ui.sleep, activeGame, SessionState.mode == SessionService.MODE_STEAM, ui.menus, ui.config,
        )
        if (scene != lastScene) {
            Log.i(TAG, "scene $lastScene -> $scene")
            lastScene = scene
            if (scene != PowerScene.SLEEP) sleepApplied = false
        }
        ui.onMenus = scene == PowerScene.MENUS
        ui.asleep = scene == PowerScene.SLEEP
        val config = when (scene) {
            PowerScene.SLEEP -> PowerProfiles.SLEEP
            PowerScene.MENUS -> PowerProfiles.MENUS
            else -> ui.config
        }
        val hw = ui.hardware
        val w = writer
        val canManage = hw != null && hw.supported && w != null && scene != PowerScene.NONE &&
            !ui.foreignPending && decision != ForeignChoice.READ_ONLY
        val managing = canManage && ui.paused == null
        needAutoFrames = managing && scene == PowerScene.GAME && config.mode == PowerMode.AUTO
        syncSchedules()
        val liveMode = liveReadMode(
            suspended = suspended,
            pageVisible = pageObservers.get() > 0,
            managing = managing,
            config = config,
            hasFan = fanInfo != null,
        )
        if (liveMode != LiveReadMode.NONE) {
            ui.live = readLive(context, liveMode, needBatteryC = config.mode == PowerMode.AUTO)
        }
        if (!canManage) {
            if (saved != null) restore(context, endPause = false)
            ui.active = false
            return
        }
        if (ui.paused != null) return
        if (checkForeignOwnership(context, hw, w)) return
        if (saved == null && !begin(context, hw, w)) {
            // Nothing is applied while an earlier restore is still pending or the baseline can't be read.
            ui.active = false
            return
        }
        val key = "${config.mode}.${config.bias}.${config.targetFps}.$game.$scene"
        if (key != configKey) {
            configKey = key
            governor = null
            fanApplied = Int.MIN_VALUE
            if (config.mode == PowerMode.AUTO && scene == PowerScene.GAME) targetListener(config.targetFps) else targetListener(0)
        }
        val wanted = when (config.mode) {
            PowerMode.AUTO -> auto(context, hw, config)
            PowerMode.CUSTOM -> custom(hw, config)
        }
        val limitsApplied = applyLimits(hw, w, wanted)
        applyGovernor(context, hw, w, if (config.mode == PowerMode.CUSTOM) config.governor else null)
        applyDeviceMode(context, w, config.performanceMode)
        // The vendor stops the fan shortly after the screen goes off, and any fan write starts it again, so sleep leaves
        // the fan alone; waking changes the scene and the game's fan setting is applied afresh.
        if (scene != PowerScene.SLEEP) applyFan(context, w, config)
        sleepApplied = scene == PowerScene.SLEEP && limitsApplied
        ui.active = true
    }

    private fun checkForeignOwnership(context: Context, hw: Hardware, w: PowerWriter): Boolean {
        val read = HardwareProbe.ceilings(fs, hw)
        if (read != null) ui.current = ui.current?.let { merge(it, read) } ?: read
        val expected = applied ?: saved?.limits
        if (read != null && expected != null && !ownedCeilings(read, expected)) {
            ui.paused = PowerPause.SOMETHING_ELSE
            ownershipLost = true
            // The limits are the other tool's now: the watchdog and the next start keep only what DroidDeck still
            // owns (fan, governor, performance mode), so neither writes the old limits over the other tool's.
            saved?.let { s ->
                val owned = s.copy(limits = Limits(emptyMap(), null))
                saved = owned
                PowerStore.setSnapshot(context, PowerSnapshot.encode(owned))
                watch(hw, w, owned, launch = false)
            }
            Log.w(TAG, "a limit was changed by something else; stopped writing and left the limits to it")
            return true
        }
        return false
    }

    /** Records everything that is about to change. False when it could not be read, and then nothing is written. */
    private fun begin(context: Context, hw: Hardware, w: PowerWriter): Boolean {
        // An earlier restore that did not finish goes first, or its leftovers would become the new baseline.
        if (PowerStore.snapshot(context) != null) {
            recover(context)
            if (PowerStore.snapshot(context) != null) return false
        }
        val before = HardwareProbe.limits(fs, hw) ?: return false
        // Every node's own mode is needed to hand it back as it was; a guess could leave a node locked after Power stops.
        val read = w.readMany(PowerScripts.nodes(hw), "stat -c %a")
        if (read.values.any { it.isNullOrBlank() }) return false
        val modes = read.mapValues { it.value!!.trim() }
        val fan = if (fanInfo != null) PowerFan.save(w) else null
        val snapshot = Saved(before, modes, fan)
        PowerStore.setSnapshot(context, PowerSnapshot.encode(snapshot))
        saved = snapshot
        bounds = if (decision == ForeignChoice.TAKE_OVER) hw.stock() else before
        governor = null
        applied = null
        clearUncertainWrites()
        touchedFan = false
        watch(hw, w, snapshot)
        pauseOwnBoosts(context)
        return true
    }

    /**
     * DroidDeck's own GPU pin and performance hints push clocks up, which works against limits that hold them down, so
     * they rest while Power is managing the game and come back after.
     */
    private fun pauseOwnBoosts(context: Context) {
        pausedBoosts = true
        runCatching { com.droiddeck.launcher.session.GameThreadHints.stop() }
        runCatching { com.droiddeck.launcher.session.GpuClockPin.stop(context) }
    }

    private fun resumeOwnBoosts(context: Context) {
        if (!pausedBoosts) return
        pausedBoosts = false
        if (!SessionState.running) return
        runCatching { com.droiddeck.launcher.session.GameThreadHints.start(context) }
        runCatching { com.droiddeck.launcher.session.GpuClockPin.start(context) }
    }

    private fun merge(old: Limits, ceilings: Limits): Limits = Limits(
        old.cpu.mapValues { (p, l) -> ceilings.cpu[p]?.let { l.copy(maxKhz = it.maxKhz) } ?: l },
        ceilings.gpu?.let { g -> old.gpu?.copy(maxLevel = g.maxLevel) ?: g } ?: old.gpu,
    )

    private fun auto(context: Context, hw: Hardware, config: PowerConfig): Limits {
        val outer = bounds ?: hw.stock()
        val g = governor ?: run {
            val count = hw.clusters.size + if (hw.gpu != null) 1 else 0
            val bound = IntArray(count) { upperIndex(hw, outer, it) }
            val floor = IntArray(count) { autoFloor(hw, it, bound[it]) }
            val learned = PowerStore.learned(context, game, config.targetFps, config.bias)
            val initial = if (learned != null && learned.size == count) learned else bound.copyOf()
            AutoGovernor(bound, floor, initial).also { governor = it }
        }
        if (g.tick(sample(hw, g.ceilings), config.targetFps, config.bias, config.batteryLimitC)) {
            PowerStore.saveLearned(context, game, config.targetFps, config.bias, g.ceilings)
        }
        ui.status = g.status
        ui.ceilings = g.ceilings.toList()
        return limitsFor(hw, outer, g.ceilings)
    }

    /**
     * The lowest ceiling Auto may try. On chips with three or more clusters the efficiency cluster is left at its
     * ceiling: it saves little and slows the threads Android parks there. The busiest clusters keep at least half their
     * range so a quiet scene cannot leave the next busy one short.
     */
    private fun autoFloor(hw: Hardware, i: Int, bound: Int): Int = when {
        i >= hw.clusters.size -> (bound * GPU_FLOOR).toInt()
        hw.clusters.size >= 3 && i == 0 -> bound
        i == hw.clusters.lastIndex || i == hw.clusters.lastIndex - 1 -> (bound * MAIN_FLOOR).toInt()
        else -> (bound * CPU_FLOOR).toInt()
    }

    private fun custom(hw: Hardware, config: PowerConfig): Limits {
        val outer = bounds ?: hw.stock()
        val count = hw.clusters.size + if (hw.gpu != null) 1 else 0
        val ceilings = IntArray(count) { i ->
            val bound = upperIndex(hw, outer, i)
            val explicit = if (i < hw.clusters.size) config.clusterMax.getOrNull(i) else config.gpuMax
            (explicit ?: (bound * config.budget / 100.0).toInt()).coerceIn(0, bound)
        }
        ui.ceilings = ceilings.toList()
        ui.status = AutoStatus.HOLDING
        val limits = limitsFor(hw, outer, ceilings)
        val gpu = hw.gpu
        val floor = config.gpuMin
        if (gpu == null || floor == null || limits.gpu == null) return limits
        val minLevel = gpu.levelOf(floor.coerceIn(0, gpu.indexOf(limits.gpu.maxLevel)))
        return limits.copy(gpu = limits.gpu.copy(minLevel = minLevel))
    }

    private fun upperIndex(hw: Hardware, outer: Limits, i: Int): Int =
        if (i < hw.clusters.size) hw.clusters[i].indexAtOrBelow(outer.cpu[hw.clusters[i].policy]?.maxKhz ?: hw.clusters[i].highest)
        else hw.gpu!!.indexOf(outer.gpu?.maxLevel ?: 0)

    /**
     * Ceilings become limits. Floors stay where the device has them; when a ceiling has to go below one, the floor drops
     * to the lowest step instead of following the ceiling, so the cores can still rest rather than being pinned.
     */
    private fun limitsFor(hw: Hardware, outer: Limits, ceilings: IntArray): Limits {
        val base = saved?.limits ?: outer
        val cpu = hw.clusters.mapIndexed { i, c ->
            val max = c.stepsKhz[ceilings[i].coerceIn(0, c.top)]
            val floor = base.cpu[c.policy]?.minKhz ?: c.lowest
            c.policy to ClusterLimit(if (floor <= max) floor else c.lowest, max)
        }.toMap()
        val gpu = hw.gpu?.let { g ->
            val level = g.levelOf(ceilings.getOrElse(hw.clusters.size) { g.top }.coerceIn(0, g.top))
            val floor = base.gpu?.minLevel ?: g.top
            GpuLimit(if (floor >= level) floor else g.top, level)
        }
        return PowerClamp.limits(hw, outer, Limits(cpu, gpu))
    }

    private fun sample(hw: Hardware, ceilings: IntArray): AutoSample {
        val window = buckets.toList()
        val target = ui.config.targetFps
        val late = if (window.isEmpty()) 0.0 else window.count { it < target * 0.9 }.toDouble() / window.size
        val pressure = DoubleArray(ceilings.size) { i ->
            if (i < hw.clusters.size) {
                val c = hw.clusters[i]
                val cur = RealSysFs.read(PowerNodes.curFreq(c.policy))?.toIntOrNull() ?: 0
                (cur.toDouble() / c.stepsKhz[ceilings[i].coerceIn(0, c.top)]).coerceIn(0.0, 1.0)
            } else GPU_PRESSURE
        }
        val fps = if (window.isEmpty()) 0.0 else window.average()
        return AutoSample(fps, late, pressure, ui.live.socC ?: 0.0, ui.live.batteryC)
    }

    private fun applyLimits(hw: Hardware, w: PowerWriter, wanted: Limits): Boolean {
        if (wanted == applied && !unverifiedWrite) return true
        val before = saved ?: return false
        val baseline = applied ?: before.limits
        val scriptBaseline = if (uncertainFloorCpu.isEmpty() && !uncertainFloorGpu) baseline else Limits(
            baseline.cpu.filterKeys { it !in uncertainFloorCpu },
            if (uncertainFloorGpu) null else baseline.gpu,
        )
        val ok = w.run(PowerScripts.limits(hw, wanted, scriptBaseline, before.modes).joinToString("\n"))
        val read = HardwareProbe.ceilings(fs, hw)
        if (!ok || read == null || !sameCeilings(read, wanted)) {
            unverifiedWrite = true
            reconcileFailedWrite(wanted, baseline, read)
            refused++
            if (refused >= REFUSED_LIMIT) {
                ui.paused = PowerPause.REFUSED
                Log.w(TAG, "the limits were not accepted; stopped writing")
            }
            return false
        }
        refused = 0
        clearUncertainWrites()
        applied = wanted
        ui.current = ui.current?.let { merge(it, read) } ?: read
        return true
    }

    private fun clearUncertainWrites() {
        unverifiedWrite = false
        uncertainCpu.clear()
        uncertainGpu.clear()
        uncertainFloorCpu.clear()
        uncertainFloorGpu = false
    }

    private fun reconcileFailedWrite(wanted: Limits, baseline: Limits, read: Limits?) {
        if (read == null) {
            wanted.cpu.forEach { (p, l) ->
                uncertainCpu.getOrPut(p) { HashSet() }.add(l.maxKhz)
                if (l.minKhz != baseline.cpu[p]?.minKhz) uncertainFloorCpu.add(p)
            }
            wanted.gpu?.let { g ->
                uncertainGpu.add(g.maxLevel)
                if (g.minLevel != baseline.gpu?.minLevel) uncertainFloorGpu = true
            }
            return
        }
        val cpu = baseline.cpu.toMutableMap()
        var anyApplied = false
        for ((p, l) in wanted.cpu) {
            if (l.minKhz != baseline.cpu[p]?.minKhz) uncertainFloorCpu.add(p)
            when (val now = read.cpu[p]?.maxKhz) {
                null -> uncertainCpu.getOrPut(p) { HashSet() }.add(l.maxKhz)
                l.maxKhz -> {
                    cpu[p] = (baseline.cpu[p] ?: l).copy(maxKhz = l.maxKhz)
                    uncertainCpu.remove(p)
                    if (l.maxKhz != baseline.cpu[p]?.maxKhz) anyApplied = true
                }
                baseline.cpu[p]?.maxKhz -> uncertainCpu.remove(p)
                // The kernel clamped the write: both values are DroidDeck's.
                else -> uncertainCpu.getOrPut(p) { HashSet() }.addAll(listOf(l.maxKhz, now))
            }
        }
        var gpu = baseline.gpu
        wanted.gpu?.let { g ->
            when (val now = read.gpu?.maxLevel) {
                null -> uncertainGpu.add(g.maxLevel)
                g.maxLevel -> {
                    gpu = (baseline.gpu ?: g).copy(maxLevel = g.maxLevel)
                    uncertainGpu.clear()
                    if (g.maxLevel != baseline.gpu?.maxLevel) anyApplied = true
                }
                baseline.gpu?.maxLevel -> uncertainGpu.clear()
                else -> uncertainGpu.addAll(listOf(g.maxLevel, now))
            }
            if (g.minLevel != baseline.gpu?.minLevel) uncertainFloorGpu = true
        }
        if (anyApplied || applied != null) {
            applied = Limits(cpu, gpu)
        }
    }

    private fun applyGovernor(context: Context, hw: Hardware, w: PowerWriter, wanted: String?) {
        val before = saved ?: return
        if (wanted == appliedGovernor) return
        if (wanted == null || wanted !in hw.governors) {
            if (before.governors.isNotEmpty()) w.run(PowerScripts.governors(hw, before.governors, before.modes).joinToString("\n"))
            appliedGovernor = null
            return
        }
        if (before.governors.isEmpty()) {
            val now = HardwareProbe.governors(fs, hw)
            saved = before.copy(governors = now).also {
                PowerStore.setSnapshot(context, PowerSnapshot.encode(it))
                watch(hw, w, it, launch = false)
            }
        }
        val all = hw.clusters.associate { it.policy to wanted }
        w.run(PowerScripts.governors(hw, all, emptyMap()).joinToString("\n"))
        appliedGovernor = wanted
    }

    private fun applyDeviceMode(context: Context, w: PowerWriter, wanted: Int?) {
        val before = saved ?: return
        if (wanted == appliedDeviceMode || ui.deviceMode == null) return
        if (wanted == null) {
            before.performanceMode?.let { PowerDevice.set(w, it) }
            appliedDeviceMode = null
            return
        }
        if (before.performanceMode == null) {
            val now = PowerDevice.read(w) ?: return
            saved = before.copy(performanceMode = now).also {
                PowerStore.setSnapshot(context, PowerSnapshot.encode(it))
                ui.hardware?.let { hw -> watch(hw, w, it, launch = false) }
            }
        }
        if (PowerDevice.set(w, wanted)) {
            appliedDeviceMode = wanted
            // The vendor changes its fan mode along with the performance mode: put ours back on top, and the original
            // back at the end.
            touchedFan = true
            fanApplied = Int.MIN_VALUE
        }
    }

    private fun applyFan(context: Context, w: PowerWriter, config: PowerConfig) {
        val info = fanInfo ?: return
        val soc = ui.live.socC
        val status = runCatching { context.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus ?: 0 }.getOrDefault(0)
        val vendor = config.fan.vendorMode
        val mode = if (info.period == null && vendor == null) FanMode.STOCK else config.fan
        val percent = when (mode) {
            FanMode.STOCK -> -1
            FanMode.QUIET, FanMode.SMART, FanMode.SPORT -> VENDOR_FAN - vendor!!
            // Without a chip reading the last duty stays, still under Android's own thermal floor.
            FanMode.STEADY -> PowerFan.safe(soc?.let { fanHold.tick(it, config.fanTargetC) } ?: lastDuty(), soc, status)
            FanMode.CURVE -> PowerFan.safe(soc?.let { config.fanCurve.duty(it, config.fanShiftC) } ?: lastDuty(), soc, status)
        }
        if (percent == fanApplied) return
        if (vendor != null) {
            if (PowerFan.setVendor(w, vendor)) touchedFan = true
        } else if (percent < 0) {
            if (touchedFan) saved?.fan?.let { PowerFan.restore(w, it) }
            touchedFan = false
        } else if (PowerFan.set(w, info, percent)) touchedFan = true
        fanApplied = percent
    }

    /** Reads the restored nodes back: a write the shell reported as done is not trusted on its own. */
    private fun restored(w: PowerWriter, hw: Hardware, saved: Saved, limits: Boolean): Boolean {
        val expected = PowerScripts.expected(hw, saved, limits)
        val wrong = PowerScripts.mismatches(
            expected,
            w.readMany(expected.first.keys.toList()),
            w.readMany(expected.second.keys.toList(), "stat -c %a"),
        )
        if (wrong.isNotEmpty()) Log.w(TAG, "restore not confirmed for ${wrong.joinToString()}")
        return wrong.isEmpty()
    }

    private fun lastDuty(): Int = fanApplied.takeIf { it >= 0 } ?: FAN_FALLBACK

    private fun restore(context: Context, endPause: Boolean) {
        val hw = ui.hardware
        val before = saved
        val w = writer
        var ok = true
        if (hw != null && before != null && w != null) {
            // Limits another tool has since changed are its own now: writing the snapshot back would undo its work.
            if (!ownershipLost) ok = w.run(PowerScripts.restore(hw, before).joinToString("\n")) && restored(w, hw, before, limits = true)
            else if (before.governors.isNotEmpty() && appliedGovernor != null) {
                ok = w.run(PowerScripts.governors(hw, before.governors, before.modes).joinToString("\n")) && restored(w, hw, before, limits = false)
            }
            // The vendor sets its own fan mode whenever the performance mode changes, so the fan goes back last.
            if (appliedDeviceMode != null) before.performanceMode?.let { ok = PowerDevice.set(w, it) && ok }
            if (touchedFan) before.fan?.let { ok = PowerFan.restore(w, it) && ok }
            // A restore that did not fully run keeps the watchdog and the snapshot, so a later start tries again.
            if (ok) w.exec("rm -f $WATCH_MARKER $WATCH_FILE $WATCH_LOOP $WATCH_LOOP.p")
        } else if (before != null) {
            ok = false
        } else if (PowerStore.snapshot(context) != null) {
            // An earlier restore that did not finish kept its snapshot; nothing is held in memory any more, so try that
            // one again instead of clearing it (Resume, Back to stock and the session's end all come through here).
            // Without access it stays for a later start.
            ok = hw != null && hw.supported && w != null && recover(context, w, hw)
        }
        val wasActive = before != null
        ownershipLost = false
        sleepApplied = false
        // A pause lasts until the user resumes, the session ends or the user changes the decision; a game change keeps it.
        if (endPause) ui.paused = null
        appliedDeviceMode = null
        resumeOwnBoosts(context)
        appliedGovernor = null
        saved = null
        applied = null
        clearUncertainWrites()
        governor = null
        touchedFan = false
        fanApplied = -1
        refused = 0
        configKey = ""
        if (ok) PowerStore.setSnapshot(context, null) else Log.w(TAG, "restore did not fully run; kept for the next start")
        if (wasActive) targetListener(0)
        val read = if (hw != null && hw.supported) HardwareProbe.limits(fs, hw) else null
        ui.current = read
        ui.ceilings = emptyList()
        if (read != null && hw != null) ui.foreign = ForeignLimits.detect(hw, read)
    }

    private fun watch(hw: Hardware, w: PowerWriter, snapshot: Saved, launch: Boolean = true) {
        val fanLines = snapshot.fan?.let {
            listOf(
                "settings put system fan_mode ${PowerFan.handBackMode(it)}",
                if (it.speed == null) "settings delete system fan_speed" else "settings put system fan_speed ${it.speed}",
            )
        }.orEmpty()
        val lines = PowerScripts.restore(hw, snapshot) +
            listOfNotNull(snapshot.performanceMode?.let { "settings put system performance_mode $it" }) + fanLines
        val ok = w.run(PowerScripts.watchdog(lines, android.os.Process.myPid(), WATCH_MARKER, WATCH_FILE, WATCH_LOOP, launch).joinToString("\n"))
        if (!ok) Log.w(TAG, "no restore watchdog; a crash is only repaired on the next start")
    }

    internal fun readLive(context: Context, mode: LiveReadMode = LiveReadMode.FULL, needBatteryC: Boolean = true): PowerLive {
        if (mode == LiveReadMode.NONE) return ui.live
        val soc = sensors?.socC()
        val battery = if (mode == LiveReadMode.FULL || needBatteryC) {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } else null
        val batteryC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }?.div(10.0)
        if (mode == LiveReadMode.THERMAL_ONLY) {
            return PowerLive(socC = soc, batteryC = batteryC)
        }
        val frames = buckets.toList().takeLast(4)
        val fps = if (frames.isEmpty()) 0.0 else frames.average()
        val hw = ui.hardware
        val mhz = hw?.clusters?.map { (RealSysFs.read(PowerNodes.curFreq(it.policy))?.toIntOrNull() ?: 0) / 1000 }.orEmpty()
        val w = writer
        val info = fanInfo
        val fan = if (w != null && info != null) PowerFan.readPercent(w, info) else null
        val status = runCatching { context.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus ?: 0 }.getOrDefault(0)
        val bm = context.getSystemService(BatteryManager::class.java)
        val currentNow = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?.takeIf { it != Int.MIN_VALUE }
        // Reuse the HUD's sensor selection for the page. The governor and fan still use the
        // conservative reading above and Android's thermal status, not this display value.
        val readings = temperatureReadings ?: MangoReadings(File(context.filesDir, "session"), LinuxRuntime.rootDir(context))
            .also { temperatureReadings = it }
        return PowerLive(fps, soc, fan, watts(battery, currentNow), mhz, batteryC, hoursLeft(battery, bm, currentNow),
            status, displayChipC = readings.chipTempC())
    }

    private val runtime = com.droiddeck.launcher.session.BatteryRuntimeEstimator()

    private fun hoursLeft(battery: Intent?, bm: BatteryManager?, currentNow: Int?): Double? {
        if (battery == null) return null
        if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) {
            runtime.reset()
            return null
        }
        val charge = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 } ?: return null
        val current = currentNow ?: return null
        return runtime.estimateHours(charge.toDouble(), com.droiddeck.launcher.session.BatteryRuntimeEstimator.toMicroamps(current.toLong()).toDouble())
    }

    private fun watts(battery: Intent?, currentNow: Int?): Double? {
        if (battery == null || currentNow == null) return null
        if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return null
        val millivolts = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        if (millivolts <= 0) return null
        return kotlin.math.abs(currentNow) / 1_000_000.0 * millivolts / 1000.0
    }

    private fun sameCeilings(a: Limits, b: Limits): Boolean =
        a.gpu?.maxLevel == b.gpu?.maxLevel && a.cpu.all { (p, l) -> b.cpu[p]?.maxKhz == l.maxKhz }

    private fun ownedCeilings(read: Limits, last: Limits): Boolean {
        val gpuOk = read.gpu == null ||
            read.gpu.maxLevel == last.gpu?.maxLevel ||
            read.gpu.maxLevel in uncertainGpu
        val cpuOk = read.cpu.all { (p, l) ->
            last.cpu[p]?.maxKhz == l.maxKhz || l.maxKhz in uncertainCpu[p].orEmpty()
        }
        return gpuOk && cpuOk
    }
}
