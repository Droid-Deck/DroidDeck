package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.wayland.WaylandCompositor

/**
 * The NPU scaling filter ([SessionPrefs.UPSCALER_NPU], waylandcomp/src/npu_sr.c). It works on the finished picture, so
 * it needs nothing from the game, only Qualcomm's QNN libraries: the phone's own or the ones [UpscaleComponent]
 * downloads. The compositor scales with FSR 1 until they are here and the graph for the game's size is built.
 */
internal object NpuScalingFilter {
    private val NPU_FILES = setOf(UpscaleComponent.Group.NPU)
    private var configuredActivation: String? = null
    private var preparationGeneration = 0

    /** Hands the compositor its scaling filter, and the NPU's files with the NPU filter. */
    fun setUpscaler(context: Context, mode: Int) {
        if (mode == SessionPrefs.UPSCALER_NPU) prepare(context.applicationContext)
        WaylandCompositor.nativeSetUpscaler(mode)
    }

    /** Downloads what [mode] needs, for a filter picked before a session. */
    fun fetch(context: Context, mode: Int) {
        if (mode == SessionPrefs.UPSCALER_NPU && UpscaleComponent.npu()?.systemLibs == false) {
            UpscaleComponent.ensure(context, NPU_FILES)
        }
    }

    @Synchronized
    private fun prepare(context: Context) {
        val npu = UpscaleComponent.npu()
        if (npu == null) {
            preparationGeneration++
            configuredActivation = null
            WaylandCompositor.nativeSetNpuUpscalerDir(null)
            return
        }
        val dir = UpscaleNpuCache.fsr4Dir(context)
        val activation = "${npu.arch}:${npu.systemLibs}:${dir.absolutePath}"
        val sameActivation = configuredActivation == activation
        val generation = ++preparationGeneration
        if (!sameActivation) {
            configuredActivation = null
            WaylandCompositor.nativeSetNpuUpscalerDir(null)
        }
        if (npu.systemLibs) {
            dir.mkdirs()
            configuredActivation = activation
            WaylandCompositor.nativeSetNpuUpscalerDir(dir.absolutePath)
        } else UpscaleComponent.ensure(context, NPU_FILES) { ok ->
            synchronized(this) {
                if (generation != preparationGeneration) return@synchronized
                if (ok) {
                    configuredActivation = activation
                    WaylandCompositor.nativeSetNpuUpscalerDir(dir.absolutePath)
                } else {
                    configuredActivation = null
                    WaylandCompositor.nativeSetNpuUpscalerDir(null)
                }
            }
        }
    }
}
