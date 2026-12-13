package com.droiddeck.launcher.gpu

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor

object FrameGen {
    const val ENGINE_OFF = "off"
    const val ENGINE_DDFG = "ddfg"
    private const val LEGACY_ENGINE_WINFG = "winfg"
    const val ENGINE_LSFG = "lsfg"
    const val ENGINE_ZEROFG = "zerofg"

    private const val DDFG_PERF_PRESET = 3
    private const val DDFG_MODEL = 4
    private const val FLOW_SCALE_DDFG = 0.60f
    private const val DEFAULT_LSFG_FLOW_PERCENT = 80
    private const val FLOW_SCALE_ZEROFG = 1.0f

    val ADAPTIVE_TARGETS = listOf(120, 90, 60)
    val LSFG_FLOW_PERCENTS = listOf(100, 80, 60)

    private const val PREFS = "frame_gen"

    data class Mode(val engine: String, val multiplier: Int = 2, val target: Int = 0, val npu: Boolean = false) {
        val outputFactor: Int get() = if (engine == ENGINE_OFF) 1 else multiplier

        companion object {
            val OFF = Mode(ENGINE_OFF)
        }
    }

    fun engine(context: Context): String = mode(context).engine

    fun mode(context: Context): Mode = mode(context, null)

    fun mode(context: Context, appId: String?): Mode {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val gamePrefix = appId?.takeIf { it.isNotBlank() }?.let { "game.$it." }
            ?.takeIf { prefs.contains(it + "engine") } ?: ""
        val engine = prefs.getString(gamePrefix + "engine", ENGINE_OFF)
            .let { if (it == LEGACY_ENGINE_WINFG) ENGINE_DDFG else it ?: ENGINE_OFF }
        val target = prefs.getInt(gamePrefix + "target", 0)
        val npu = prefs.getBoolean(gamePrefix + "npu", false)
        if (engine == ENGINE_LSFG && target in ADAPTIVE_TARGETS) return Mode(engine, target = target, npu = npu)
        return Mode(engine, prefs.getInt(gamePrefix + "multiplier", 2).coerceIn(2, 4), npu = npu)
    }

    fun hasGameOverride(context: Context, appId: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains("game.$appId.engine")

    fun setForGame(context: Context, appId: String, mode: Mode) {
        val prefix = "game.$appId."
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(prefix + "engine", mode.engine)
            .putInt(prefix + "multiplier", mode.multiplier)
            .putInt(prefix + "target", mode.target)
            .putBoolean(prefix + "npu", mode.npu)
            .apply()
    }

    fun clearGame(context: Context, appId: String) {
        val prefix = "game.$appId."
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(prefix + "engine")
            .remove(prefix + "multiplier")
            .remove(prefix + "target")
            .remove(prefix + "npu")
            .apply()
    }

    fun set(context: Context, mode: Mode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("engine", mode.engine).putInt("multiplier", mode.multiplier).putInt("target", mode.target)
            .putBoolean("npu", mode.npu).apply()
    }

    fun pacerEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("pacer", false)

    fun setPacer(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("pacer", enabled).apply()
        WaylandCompositor.nativeSetFrameGenPacer(enabled)
    }

    /** The compositor GPU priority (opt-in, off by default). Read once per app process, when the compositor
     *  creates its device: a change applies after DroidDeck restarts. */
    fun gpuPriorityEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("gpu_priority", false)

    /** Written with commit(), not apply(): "Restart now" exits the process right after the switch, and a background
     *  write could be lost with it. False when the value could not be saved (storage full, say): commit() has already
     *  changed the value in memory, so the old one is put back there and no restart is offered for an unsaved switch. */
    fun setGpuPriority(context: Context, enabled: Boolean): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.edit().putBoolean("gpu_priority", enabled).commit()) return true
        Log.w(TAG, "GPU priority switch not saved")
        prefs.edit().putBoolean("gpu_priority", !enabled).commit()
        return false
    }

    /** True when the switch differs from what the compositor's live device was created with, so only a restart
     *  applies it. False before the first device: that one reads the switch as it is. */
    fun gpuPriorityNeedsRestart(context: Context): Boolean {
        val live = gpuPriorityLive()
        return live >= 0 && (live == 1) != gpuPriorityEnabled(context)
    }

    /** Whether the compositor's device exists yet (gpuPriorityNeedsRestart is false before it). */
    fun gpuPriorityDeviceLive(): Boolean = gpuPriorityLive() >= 0

    private fun gpuPriorityLive(): Int =
        runCatching { WaylandCompositor.nativeCompositorGpuPriorityLive() }.getOrDefault(-1)

    /** Restarts DroidDeck so the compositor creates its device again. A running session ends first through its own stop
     *  (the notification's), so Steam, wine and proot are swept before the process goes; the menu says so. If the stop
     *  takes longer than 15 s it does not restart (that would cut the sweep) and says to press again once it ended.
     *  A cloud-save upload the restart interrupts has not cleared its dirty mark (only a finished upload or a final
     *  skip, such as cloud saves off, clears it), so the next start's recovery retries it. */
    fun restartToApply(activity: Activity) {
        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName) ?: return
        val restart = {
            activity.startActivity(Intent.makeRestartActivityTask(launch.component))
            Runtime.getRuntime().exit(0)
        }
        if (sessionEnded()) {
            restart()
            return
        }
        // The session's own stop: with no session running it cancels a runtime install or a start still on its way.
        SessionService.stop(activity)
        Thread({
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (!sessionEnded() && SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(50)
            activity.runOnUiThread {
                // Checked again here: a session started between the wait and this callback must not be cut.
                if (sessionEnded()) restart()
                else Toast.makeText(activity, R.string.frame_gen_gpu_priority_restart_wait, Toast.LENGTH_LONG).show()
            }
        }, "gpu-priority-restart").start()
    }

    /** No session, no startup and no teardown left: FAILED alone can come from a late startup failure in the middle
     *  of a stop. A snapshot save outlives the session's teardown (it is cleared once the save is in place or has
     *  failed), and ending the process inside it could lose both the new save and the slot it replaces. */
    private fun sessionEnded() =
        !SessionState.running && !SessionState.busy && !SessionState.savingSnapshot &&
            SessionState.phase in SESSION_ENDED

    private val SESSION_ENDED = setOf(SessionPhase.IDLE, SessionPhase.FAILED)

    fun clearGlobal(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("engine").remove("multiplier").remove("target").remove("npu").apply()
    }

    fun lsfgFlowPercent(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("lsfg_flow", DEFAULT_LSFG_FLOW_PERCENT)
            .takeIf { it in LSFG_FLOW_PERCENTS } ?: DEFAULT_LSFG_FLOW_PERCENT

    fun setLsfgFlowPercent(context: Context, percent: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("lsfg_flow", percent).apply()
    }

    fun label(context: Context): String = label(context, mode(context))

    fun label(context: Context, mode: Mode): String = when {
        mode.engine == ENGINE_DDFG -> context.getString(R.string.frame_gen_ddfg, mode.multiplier)
        mode.engine == ENGINE_LSFG && mode.target > 0 ->
            context.getString(R.string.frame_gen_lsfg_adaptive, mode.target) + npuTag(mode)
        mode.engine == ENGINE_LSFG -> context.getString(R.string.frame_gen_lsfg, mode.multiplier) + npuTag(mode)
        mode.engine == ENGINE_ZEROFG -> context.getString(R.string.frame_gen_zerofg, mode.multiplier)
        else -> context.getString(R.string.frame_gen_off)
    }

    private fun npuTag(mode: Mode) = if (mode.npu) " · NPU" else ""

    data class PreparedApply internal constructor(
        val mode: Mode,
        internal val lsfgStatus: Int? = null,
        internal val lsfgCachePath: String? = null,
    )

    fun prepareApply(context: Context, mode: Mode): PreparedApply {
        if (mode.engine != ENGINE_LSFG) return PreparedApply(mode)
        val status = Lossless.sync(context)
        val cachePath = Lossless.cacheFile(context)?.absolutePath
        if (mode.npu) LsfgNpu.install(context)
        return PreparedApply(mode, status, cachePath)
    }

    fun apply(context: Context, refreshHz: Float): String? =
        apply(context, mode(context), refreshHz)

    fun apply(context: Context, mode: Mode, refreshHz: Float): String? =
        applyPrepared(context, prepareApply(context, mode), refreshHz)

    fun applyPrepared(context: Context, prepared: PreparedApply, refreshHz: Float): String? {
        val mode = prepared.mode
        WaylandCompositor.nativeSetFrameGenPacer(pacerEnabled(context))
        when (mode.engine) {
            ENGINE_LSFG -> {
                val status = prepared.lsfgStatus ?: LsfgNative.STATUS_NOT_INSTALLED
                val cachePath = prepared.lsfgCachePath
                if (status != LsfgNative.STATUS_OK || cachePath == null) {
                    WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
                    val problem = context.getString(
                        if (status == LsfgNative.STATUS_NOT_INSTALLED) R.string.lsfg_needs_steam else R.string.lsfg_problem_failed,
                    )
                    Log.w(TAG, "$problem (status $status)")
                    return problem
                }
                WaylandCompositor.nativeSetFrameGenEngine(WaylandCompositor.FG_ENGINE_LSFG)
                WaylandCompositor.nativeSetLsfgCachePath(cachePath)
                WaylandCompositor.nativeSetLsfgNpu(mode.npu, LsfgNpu.dspDir(context).path, LsfgNpu.paramsDir(context).path)
                WaylandCompositor.nativeSetFrameGenTuning(lsfgFlowPercent(context) / 100f, refreshHz)
                WaylandCompositor.nativeSetFrameGenArmed(true, mode.multiplier, mode.target)
            }
            ENGINE_DDFG -> {
                WaylandCompositor.nativeSetFrameGenEngine(WaylandCompositor.FG_ENGINE_DDFG)
                WaylandCompositor.nativeSetDdFgTuning(DDFG_MODEL, DDFG_PERF_PRESET)
                WaylandCompositor.nativeSetFrameGenTuning(FLOW_SCALE_DDFG, refreshHz)
                WaylandCompositor.nativeSetFrameGenArmed(true, mode.multiplier, 0)
            }
            ENGINE_ZEROFG -> {
                WaylandCompositor.nativeSetFrameGenEngine(WaylandCompositor.FG_ENGINE_ZEROFG)
                WaylandCompositor.nativeSetFrameGenTuning(FLOW_SCALE_ZEROFG, refreshHz)
                WaylandCompositor.nativeSetFrameGenArmed(true, mode.multiplier, 0)
            }
            else -> WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        }
        Log.i(TAG, "frame generation: $mode at ${refreshHz}Hz")
        return null
    }

    private const val TAG = "FrameGen"
}
