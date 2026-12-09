package com.droiddeck.launcher.npu

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import java.io.File

@Keep
class NpuUpscalerService : Service() {
    companion object {
        internal const val PROCESS_SUFFIX = ":npu"
        internal const val HEALTH = 1
        internal const val SET_POWER = 2
        internal const val ASSET_ROOT = "assetRoot"
        internal const val POWER = "power"
        internal const val SOCKETS = "sockets"
        internal const val ERROR = "error"
        private const val POLL_MS = 50L
        private const val STOP_RETRIES = 40

        private val controlThread by lazy { HandlerThread("vela-npu-control").apply { start() } }
        private var activeWorker: Thread? = null
    }

    private val control by lazy { Handler(controlThread.looper, ::handleRequest) }
    private var worker: Thread? = null
    private var observer: Messenger? = null
    private var power = NpuPowerMode.AUTO
    private var error: String? = null
    private var expectedSockets = 0

    override fun onBind(intent: Intent): IBinder {
        val root = intent.getStringExtra(ASSET_ROOT)
        val preset = NpuPowerMode.parse(intent.getStringExtra(POWER))
        control.post {
            if (Build.VERSION.SDK_INT < 31 || Application.getProcessName() != packageName + PROCESS_SUFFIX) {
                error = "Vela requires the Android 12+ :npu process"
                reportHealth()
            } else if (root == null) {
                error = "No Vela assets selected"
                reportHealth()
            } else {
                start(File(root), preset)
            }
        }
        return Messenger(control).binder
    }

    private fun start(root: File, preset: NpuPowerMode) {
        if (activeWorker?.isAlive == true) {
            control.postDelayed({ start(root, preset) }, POLL_MS)
            return
        }
        val chip = VelaHtp.forSoc(Build.SOC_MODEL)
        if (chip == null) {
            error = "Unsupported Hexagon for Vela"
            reportHealth()
            return
        }
        val graphs = chip.graphs(root)
        val stems = velaGraphStems(graphs)
        if (stems.isEmpty()) {
            error = "No readable Vela graphs in $graphs"
            reportHealth()
            return
        }
        try {
            val adsp = File(root, "adsp")
            Os.setenv("ADSP_LIBRARY_PATH", "$adsp;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp", true)
            val libraries = applicationInfo.nativeLibraryDir
            val inherited = Os.getenv("LD_LIBRARY_PATH").orEmpty().split(':').filter { it.isNotEmpty() }
            Os.setenv("LD_LIBRARY_PATH", (listOf(libraries) + inherited).distinct().joinToString(":"), true)
            System.loadLibrary("dd_vela_npu")
        } catch (e: ErrnoException) {
            error = "Cannot set the Vela library paths: ${e.message}"
        } catch (e: UnsatisfiedLinkError) {
            error = "Cannot load the Vela bridge: ${e.message}"
        }
        if (error != null) {
            reportHealth()
            return
        }

        power = preset
        expectedSockets = stems.size
        val run = Thread({
            val result = nativeRun(graphs.absolutePath, stems.joinToString(","), preset.value)
            val finished = Thread.currentThread()
            control.post {
                if (worker === finished) {
                    worker = null
                    error = if (result == -OsConstants.ENOSYS) "Vela NPU is not configured" else "Vela NPU exited ($result)"
                    reportHealth()
                }
            }
        }, "fsr4npud")
        worker = run
        activeWorker = run
        run.start()
        awaitListening()
    }

    private fun awaitListening() {
        val sockets = listeningSockets()
        when {
            sockets > 0 && sockets != expectedSockets -> {
                error = "Vela opened $sockets of $expectedSockets graph sockets"
                reportHealth()
            }
            sockets > 0 -> reportHealth()
            worker != null -> control.postDelayed(::awaitListening, POLL_MS)
        }
    }

    private fun handleRequest(request: Message): Boolean {
        if (request.sendingUid != Process.myUid()) return true
        when (request.what) {
            HEALTH -> {
                observer = request.replyTo
                reportHealth()
            }
            SET_POWER -> {
                val preset = NpuPowerMode.fromValue(request.data.getString(POWER))
                val failure = when {
                    preset == null -> "Invalid NPU power mode"
                    listeningSockets() == 0 -> "Vela NPU is not listening"
                    nativeSetPower(preset.value) != 0 -> "Vela rejected the NPU power mode"
                    else -> {
                        power = preset
                        null
                    }
                }
                reportHealth(request.replyTo, failure ?: error)
            }
        }
        return true
    }

    private fun listeningSockets(): Int = if (worker?.isAlive == true) nativeListeningSockets() else 0

    private fun reportHealth(to: Messenger? = observer, failure: String? = error) {
        val sockets = listeningSockets().takeIf { it == expectedSockets } ?: 0
        try {
            to?.send(Message.obtain(null, HEALTH).apply {
                data = Bundle().apply {
                    putInt(SOCKETS, sockets)
                    putString(POWER, power.value)
                    putString(ERROR, failure)
                }
            })
        } catch (_: RemoteException) {
            // The session went away before the reply.
        }
    }

    override fun onDestroy() {
        control.post {
            control.removeCallbacksAndMessages(null)
            observer = null
            val run = worker
            worker = null
            if (run != null) stop(run, STOP_RETRIES)
        }
        super.onDestroy()
    }

    private fun stop(run: Thread, retries: Int) {
        if (!run.isAlive || activeWorker !== run) return
        if (retries == 0) {
            Log.w("NpuUpscalerService", "Vela did not stop; terminating :npu")
            Process.killProcess(Process.myPid())
            return
        }
        // A stop during startup can arrive before Vela enters its run loop.
        nativeStop()
        control.postDelayed({ stop(run, retries - 1) }, POLL_MS)
    }

    private external fun nativeRun(graphsDir: String, graphs: String, power: String): Int
    private external fun nativeStop()
    private external fun nativeSetPower(power: String): Int
    private external fun nativeListeningSockets(): Int
}
