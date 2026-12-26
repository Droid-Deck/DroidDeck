package com.droiddeck.launcher.gpu

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.wayland.WaylandCompositor

object FrameGen {
    const val ENGINE_OFF = "off"
    const val ENGINE_DDFG = "ddfg"
    private const val LEGACY_ENGINE_WINFG = "winfg"
    const val ENGINE_LSFG = "lsfg"
    const val ENGINE_ZEROFG = "zerofg"
    const val ENGINE_NPU = "npu"

    private const val DDFG_PERF_PRESET = 3
    private const val DDFG_MODEL = 4
    private const val FLOW_SCALE_DDFG = 0.60f
    private const val DEFAULT_LSFG_FLOW_PERCENT = 80
    private const val FLOW_SCALE_ZEROFG = 1.0f

    val ADAPTIVE_TARGETS = listOf(120, 90, 60)
    val LSFG_FLOW_PERCENTS = listOf(100, 80, 60)

    const val LSFG_MODEL_31 = 3
    const val LSFG_MODEL_4 = 4

    private const val PREFS = "frame_gen"

    data class Mode(
        val engine: String,
        val multiplier: Int = 2,
        val target: Int = 0,
        val npu: Boolean = false,
        val npuHudHold: Boolean = false,
    ) {
        val outputFactor: Int get() = if (engine == ENGINE_OFF) 1 else multiplier

        companion object {
            val OFF = Mode(ENGINE_OFF)
        }
    }

    data class Profile(val gameId: String?, val mode: Mode, val lsfgModel: Int = LSFG_MODEL_31) {
        fun matches(id: String?, selected: Mode, model: Int) = gameId == id && mode == selected && lsfgModel == model

        fun canReuse(previous: Profile?) = previous != null && mode == previous.mode &&
            (mode.engine != ENGINE_LSFG || (lsfgModel == previous.lsfgModel && (!mode.npu || gameId == previous.gameId)))
    }

    fun profile(context: Context, gameId: String?): Profile {
        val mode = mode(context, gameId)
        return Profile(gameId, mode, if (mode.engine == ENGINE_LSFG) lsfgModel(context) else LSFG_MODEL_31)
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
        val npuHudHold = prefs.getBoolean(gamePrefix + "npu_hud_hold", false)
        if (engine == ENGINE_LSFG && target in ADAPTIVE_TARGETS) {
            return Mode(engine, target = target, npu = npu, npuHudHold = npuHudHold)
        }
        return Mode(
            engine,
            prefs.getInt(gamePrefix + "multiplier", 2).coerceIn(2, 4),
            npu = npu,
            npuHudHold = npuHudHold,
        )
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
            .putBoolean(prefix + "npu_hud_hold", mode.npuHudHold)
            .apply()
    }

    fun clearGame(context: Context, appId: String) {
        val prefix = "game.$appId."
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(prefix + "engine")
            .remove(prefix + "multiplier")
            .remove(prefix + "target")
            .remove(prefix + "npu")
            .remove(prefix + "npu_hud_hold")
            .apply()
    }

    fun set(context: Context, mode: Mode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("engine", mode.engine).putInt("multiplier", mode.multiplier).putInt("target", mode.target)
            .putBoolean("npu", mode.npu).putBoolean("npu_hud_hold", mode.npuHudHold).apply()
    }

    fun pacerEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("pacer", false)

    fun setPacer(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("pacer", enabled).apply()
        WaylandCompositor.nativeSetFrameGenPacer(enabled)
    }

    fun clearGlobal(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("engine").remove("multiplier").remove("target").remove("npu").remove("npu_hud_hold").apply()
    }

    fun lsfgFlowPercent(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("lsfg_flow", DEFAULT_LSFG_FLOW_PERCENT)
            .takeIf { it in LSFG_FLOW_PERCENTS } ?: DEFAULT_LSFG_FLOW_PERCENT

    fun setLsfgFlowPercent(context: Context, percent: Int) {
        val previous = lsfgFlowPercent(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("lsfg_flow", percent).apply()
        if (previous != lsfgFlowPercent(context)) LsfgNpu.resetReport()
    }

    /** LSFG 4 needs a Lossless.dll from Lossless Scaling 3.3 or later; with an older one LSFG 3.1 runs. */
    fun lsfgModel(context: Context): Int =
        if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("lsfg_model", LSFG_MODEL_31) == LSFG_MODEL_4) {
            LSFG_MODEL_4
        } else {
            LSFG_MODEL_31
        }

    fun setLsfgModel(context: Context, model: Int) {
        val previous = lsfgModel(context)
        val next = if (model == LSFG_MODEL_4) LSFG_MODEL_4 else LSFG_MODEL_31
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("lsfg_model", next).apply()
        if (previous != next) LsfgNpu.resetReport()
    }

    internal fun watchLsfgSettings(context: Context, onChange: () -> Unit): () -> Unit {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "lsfg_model" || key == "lsfg_flow") onChange()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onChange()
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun label(context: Context): String = label(context, mode(context))

    fun label(context: Context, mode: Mode): String = when {
        mode.engine == ENGINE_DDFG -> context.getString(R.string.frame_gen_ddfg, mode.multiplier)
        mode.engine == ENGINE_LSFG && mode.target > 0 ->
            context.getString(R.string.frame_gen_lsfg_adaptive, mode.target) + npuTag(context, mode)
        mode.engine == ENGINE_LSFG -> context.getString(R.string.frame_gen_lsfg, mode.multiplier) + npuTag(context, mode)
        mode.engine == ENGINE_ZEROFG -> context.getString(R.string.frame_gen_zerofg, mode.multiplier)
        mode.engine == ENGINE_NPU -> context.getString(R.string.frame_gen_npu, mode.multiplier)
        else -> context.getString(R.string.frame_gen_off)
    }

    private fun npuTag(context: Context, mode: Mode) =
        if (mode.npu && lsfgModel(context) != LSFG_MODEL_4) " · NPU" else ""

    data class PreparedApply internal constructor(
        val mode: Mode,
        internal val lsfgStatus: Int? = null,
        internal val lsfgCachePath: String? = null,
    ) {
        val lsfgMissing: Boolean get() = mode.engine == ENGINE_LSFG && lsfgStatus == LsfgNative.STATUS_NOT_INSTALLED
    }

    fun prepareApply(context: Context, mode: Mode): PreparedApply {
        if (mode.engine == ENGINE_NPU) {
            NpuFgGraph.refresh(context)
            if (NpuFgGraph.ready(context)) NpuFgGraph.ensureFallback(context)
            else NpuFgGraph.ensure(context)
            return PreparedApply(mode)
        }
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

    fun applyPrepared(
        context: Context,
        prepared: PreparedApply,
        refreshHz: Float,
        profileChanged: Boolean = false,
        model: Int = lsfgModel(context),
    ): String? {
        val mode = prepared.mode
        WaylandCompositor.nativeSetFrameGenPacer(pacerEnabled(context))
        when (mode.engine) {
            ENGINE_LSFG -> {
                val status = prepared.lsfgStatus ?: LsfgNative.STATUS_NOT_INSTALLED
                val cachePath = prepared.lsfgCachePath
                if (status != LsfgNative.STATUS_OK || cachePath == null) {
                    WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
                    if (profileChanged) LsfgNpu.resetReport()
                    val problem = context.getString(
                        when {
                            status != LsfgNative.STATUS_NOT_INSTALLED -> R.string.lsfg_problem_failed
                            LosslessInstall.installing(context) -> R.string.lsfg_installing
                            else -> R.string.lsfg_needs_steam
                        },
                    )
                    Log.w(TAG, "$problem (status $status)")
                    return problem
                }
                WaylandCompositor.nativeSetFrameGenEngine(WaylandCompositor.FG_ENGINE_LSFG)
                WaylandCompositor.nativeSetLsfgCachePath(cachePath)
                WaylandCompositor.nativeSetLsfgNpu(mode.npu, LsfgNpu.dspDir(context).path, LsfgNpu.paramsDir(context).path)
                WaylandCompositor.nativeSetLsfgNpuHudHold(mode.npu && mode.npuHudHold)
                WaylandCompositor.nativeSetLsfgModel(model)
                WaylandCompositor.nativeSetFrameGenTuning(lsfgFlowPercent(context) / 100f, refreshHz)
                WaylandCompositor.nativeSetFrameGenArmed(true, mode.multiplier, mode.target)
                if (mode.npu && profileChanged) LsfgNative.nativeNpuGameChanged()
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
            ENGINE_NPU -> {
                val arch = NpuFgGraph.arch(context)
                val model = NpuFgGraph.modelFile(context)
                if (!NpuFgGraph.ready(context) || arch == null || model == null) {
                    WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
                    NpuFgGraph.ensure(context)
                    return context.getString(R.string.npu_fg_not_ready)
                }
                WaylandCompositor.nativeSetNpuFg(
                    NpuFgGraph.runtimeDir(context).absolutePath, model.absolutePath, arch,
                    NpuFgGraph.systemRuntime(context),
                )
                WaylandCompositor.nativeSetFrameGenEngine(WaylandCompositor.FG_ENGINE_NPU)
                WaylandCompositor.nativeSetFrameGenTuning(1.0f, refreshHz)
                WaylandCompositor.nativeSetFrameGenArmed(true, mode.multiplier, 0)
            }
            else -> WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        }
        if (profileChanged) LsfgNpu.resetReport()
        Log.i(TAG, "frame generation: $mode at ${refreshHz}Hz")
        return null
    }

    private const val TAG = "FrameGen"
}
