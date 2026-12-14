package com.droiddeck.launcher.gpu

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.session.SessionPrefs

object TpUbwcHint {
    const val ENV = "FD_DEV_FEATURES"
    private const val TAG = "TpUbwcHint"

    @Volatile private var resolved = false
    @Volatile private var cached: String? = null
    @Volatile var activeMode: String? = null
        private set

    internal fun features(model: Int, systemDriverVersion: String?, samsung: Boolean = false,
                          mode: String = SessionPrefs.TP_UBWC_AUTO, glVersion: String? = null): String? {
        if (model != 740) return null
        if (mode == SessionPrefs.TP_UBWC_ON) return "enable_tp_ubwc_flag_hint=1"
        if (mode == SessionPrefs.TP_UBWC_OFF) return "enable_tp_ubwc_flag_hint=0"
        if (samsung) return "enable_tp_ubwc_flag_hint=1"
        val vulkan = vulkanBlob(systemDriverVersion) ?: return null
        val gl = glBlob(glVersion)
        // HyperOS reports Vulkan 512.676.1 for the V@0676.76 blob; trust GL when the branch matches.
        val (blob, patch) = if (gl != null && gl.first == vulkan.first) gl else vulkan
        val on = blob >= 700 || (blob == 676 && patch >= 76)
        return "enable_tp_ubwc_flag_hint=" + if (on) "1" else "0"
    }

    private fun vulkanBlob(version: String?): Pair<Int, Int>? {
        val parts = version?.split('.') ?: return null
        val blob = parts.getOrNull(1)?.toIntOrNull() ?: return null
        val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
        return blob to patch
    }

    private val GL_BLOB = Regex("""V@0*(\d+)\.(\d+)""")

    internal fun glBlob(version: String?): Pair<Int, Int>? {
        val match = version?.let { GL_BLOB.find(it) } ?: return null
        val blob = match.groupValues[1].toIntOrNull() ?: return null
        val patch = match.groupValues[2].toIntOrNull() ?: return null
        return blob to patch
    }

    @Synchronized
    fun forThisDevice(context: Context): String? {
        if (resolved) return cached
        val mode = SessionPrefs.tpUbwcMode(context)
        val gpu = GpuInfo.detect()
        val model = gpu.model
        val version = if (model == 740) VulkanInfo.query()["driver_version"] else null
        val glVersion = if (model == 740 && mode == SessionPrefs.TP_UBWC_AUTO && !gpu.oneUi8Gen2) GlesInfo.version() else null
        cached = features(model, version, gpu.oneUi8Gen2, mode, glVersion)
        activeMode = mode
        resolved = true
        Log.i(TAG, "Adreno $model${if (gpu.oneUi8Gen2) " (One UI)" else ""}, system driver ${version ?: "n/a"}${glVersion?.let { ", GL $it" } ?: ""}, mode $mode: ${cached ?: "driver default"}")
        return cached
    }

    fun prefetch(context: Context) {
        if (SessionPrefs.tpUbwcMode(context) != SessionPrefs.TP_UBWC_AUTO) return
        Thread({
            runCatching { GpuInfo.detect() }.getOrNull()
                ?.takeIf { it.model == 740 && !it.oneUi8Gen2 }
                ?.let { GlesInfo.start() }
        }, "ubwc-prefetch").start()
    }

    fun restartRequired(context: Context): Boolean = resolved && activeMode != SessionPrefs.tpUbwcMode(context)

    fun applyToProcess(context: Context) {
        val value = forThisDevice(context) ?: return
        runCatching { android.system.Os.setenv(ENV, value, true) }
            .onFailure { Log.w(TAG, "setenv $ENV failed: ${it.javaClass.simpleName}") }
    }
}
