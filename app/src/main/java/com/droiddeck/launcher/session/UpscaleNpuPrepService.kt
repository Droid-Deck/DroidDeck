package com.droiddeck.launcher.session

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.system.Os
import android.util.Log
import java.io.File

/**
 * Builds the in-game upscaler's NPU graph caches before a game needs them ([UpscaleNpuCache]), in its own process
 * (":upscale_prep", AndroidManifest.xml): a crash in Qualcomm's libraries stays here, and the compile never holds a
 * running game's NPU lock. Loads the APK's upscaler layer library and calls wl_fsr4_qnn_precompile for each missing
 * graph. Ported from Bannerlator 175591cf (NeuralScalePrepService). Not the Vela NPU bridge (npu.NpuUpscalerService).
 */
class UpscaleNpuPrepService : Service() {
    companion object {
        const val EXTRA_GRAPHS = "graphs"
        const val EXTRA_NPU = "npu"
        internal const val PROCESS_SUFFIX = ":upscale_prep"
        private const val TAG = "UpscaleNpuPrep"
        @Volatile private var busy = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var lastStartId = 0
    @Volatile private var npu: UpscaleComponent.Npu? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val ids = intent?.getStringArrayExtra(EXTRA_GRAPHS)?.toList().orEmpty()
        if (busy) return START_NOT_STICKY
        busy = true
        npu = intent?.getSerializableExtra(EXTRA_NPU) as? UpscaleComponent.Npu
        Thread({
            val guard = UpscaleNpuCache.guardFile(applicationContext)
            try {
                guard.parentFile?.mkdirs()
                guard.writeText(android.os.Process.myPid().toString())
                run(ids)
            } catch (t: Throwable) {
                Log.e(TAG, "NPU prep failed", t)
                UpscaleNpuCache.writeStatus(applicationContext, "failed", null, t.message ?: t.javaClass.simpleName, npu = npu)
            } finally {
                guard.delete()
                // Starts that came in meanwhile asked for the same graphs (every caller asks for all). stopSelf only
                // stops with the newest start id, so this runs on the main thread like onStartCommand.
                main.post {
                    busy = false
                    stopSelf(lastStartId)
                }
            }
        }, "upscale-npu-prep").start()
        return START_NOT_STICKY
    }

    private fun run(ids: List<String>) {
        val ctx = applicationContext
        val npu = npu ?: return UpscaleNpuCache.writeStatus(ctx, "failed", null, "no usable NPU")
        val key = UpscaleNpuCache.currentKey(ctx, npu)
            ?: return UpscaleNpuCache.writeStatus(ctx, "failed", null, "upscaler files not downloaded", npu = npu)
        if (!UpscaleNpuCache.npuFilesReady(ctx, npu)) return UpscaleNpuCache.writeStatus(ctx, "failed", null, "NPU files not downloaded", npu = npu)
        val fsr4 = UpscaleNpuCache.fsr4Dir(ctx)
        val root = UpscaleNpuCache.root(ctx)
        val dir = UpscaleNpuCache.link(root, fsr4, npu.arch, key)
            ?: return UpscaleNpuCache.writeStatus(ctx, "failed", null, "cache folder not linked", npu = npu)
        UpscaleNpuCache.seed(ctx, dir, key)

        // What droiddeck-game-env gives the layer in a game (HTP arch, the bundled QNN libraries); the layer sets
        // ADSP_LIBRARY_PATH itself.
        Os.setenv("DROIDDECK_UPSCALE_HTP_ARCH", npu.arch, true)
        Os.setenv("DROIDDECK_UPSCALE_NATIVELIB_DIR", File(UpscaleComponent.dataDir(ctx), "jni").absolutePath, true)
        System.load(File(applicationInfo.nativeLibraryDir, UpscaleComponent.LAYER_LIBRARY).absolutePath)

        val wanted = UpscaleNpuCache.GRAPHS.filter { ids.isEmpty() || it.id in ids }
            .sortedBy { g -> ids.indexOf(g.id).let { if (it < 0) 99 else it } }
        val todo = wanted.filter { UpscaleNpuCache.cached(root, key, it) == null }
        var failed: String? = null
        for ((i, g) in todo.withIndex()) {
            UpscaleNpuCache.writeStatus(ctx, "running", g.id, index = i, total = todo.size, expectMs = UpscaleNpuCache.expectedMs(ctx, g), npu = npu)
            val t0 = System.nanoTime()
            var rc = UpscaleNpuPrepNative.nativePrecompile(fsr4.absolutePath, g.wpack, g.cache, g.name, "balanced")
            if (rc == 0) rc = UpscaleNpuPrepNative.nativePrecompile(fsr4.absolutePath, g.fbWpack, g.fbCache, g.fbName, "balanced")
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (rc == 0) failed = UpscaleNpuPrepNative.nativeLastError()
            else if (rc == 1) UpscaleNpuCache.rememberMs(ctx, g, ms)
            Log.i(TAG, "NPU graph ${g.id}: ${if (rc == 0) "failed ($failed)" else "ready"} in $ms ms")
        }
        UpscaleNpuCache.writeStatus(ctx, if (failed == null) "done" else "failed", null, failed, npu = npu)
    }
}
