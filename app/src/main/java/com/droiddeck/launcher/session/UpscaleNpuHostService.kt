package com.droiddeck.launcher.session

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.system.Os
import android.util.Log
import java.io.File
import java.security.SecureRandom

/**
 * The in-game upscaler's NPU helper for games on DroidDeck-Proton (glibc guest), in its own process (":upscale_npu").
 * A glibc game cannot load Qualcomm's FastRPC/QNN libraries, so its upscaler layer asks this process to run its NPU
 * graphs: the process loads the APK's upscaler layer library (like [UpscaleNpuPrepService]) and serves an abstract
 * socket (tools/upscale/layer/fsr4_npu_host.c). The graphs run on the same QNN runtime a Bionic game uses, and the
 * game's GPU imports the graph's shared buffer, so no frame is copied. Bionic games keep running the NPU themselves.
 * A crash in Qualcomm's libraries ends this process only; the game then moves to its GPU engine.
 */
class UpscaleNpuHostService : Service() {
    companion object {
        const val EXTRA_SOCKET = "socket"
        internal const val PROCESS_SUFFIX = ":upscale_npu"
        private const val TAG = "UpscaleNpuHost"
    }

    private val binder = Binder()
    private val lock = Any()
    private var destroyed = false

    override fun onBind(intent: Intent): IBinder {
        val socket = intent.getStringExtra(EXTRA_SOCKET)
        if (socket != null) Thread({ start(socket) }, "upscale-npu-host").start()
        return binder
    }

    private fun start(socket: String) {
        val ctx = applicationContext
        try {
            val npu = UpscaleComponent.npu()
            val arch = npu?.arch ?: UpscaleComponent.npuOffArch()
            if (arch == null) {
                Log.i(TAG, "no NPU on this device: not started")
                return
            }
            // The arch folder's link to the current cache is set at session start (UpscaleNpuCache.afterFiles).
            val fsr4 = UpscaleNpuCache.fsr4Dir(ctx)
            // What droiddeck-game-env gives the layer in a Bionic game; the layer sets ADSP_LIBRARY_PATH itself.
            Os.setenv("DROIDDECK_UPSCALE_HTP_ARCH", arch, true)
            Os.setenv("DROIDDECK_UPSCALE_NATIVELIB_DIR", File(UpscaleComponent.dataDir(ctx), "jni").absolutePath, true)
            System.load(File(applicationInfo.nativeLibraryDir, UpscaleComponent.LAYER_LIBRARY).absolutePath)
            // Start and stop share one lock, and a destroyed service never starts the host.
            val rc = synchronized(lock) {
                if (destroyed) return
                UpscaleNpuHostNative.nativeStart(socket, fsr4.absolutePath)
            }
            if (rc == 0) Log.i(TAG, "NPU helper ready ($arch)") else Log.w(TAG, "NPU helper did not start: errno ${-rc}")
        } catch (t: Throwable) {
            Log.e(TAG, "NPU helper did not start", t)
        }
    }

    override fun onDestroy() {
        synchronized(lock) {
            destroyed = true
            runCatching { UpscaleNpuHostNative.nativeStop() }
        }
        super.onDestroy()
    }
}

internal object UpscaleNpuHostNative {
    /** 0 = listening on the abstract socket (any earlier name is replaced), else -errno. */
    @JvmStatic external fun nativeStart(socket: String, fsr4Dir: String): Int
    @JvmStatic external fun nativeStop()
    /** [open connections, graphs set up since the start]. */
    @JvmStatic external fun nativeCounts(): IntArray
}

/**
 * A session's binding to [UpscaleNpuHostService]. Bound when the device has an NPU (switched on or not) and a game has
 * the in-game upscaler on; [env] tells the guest's layer where the helper listens. The socket name is random per app
 * process, so no other app can take it first.
 */
internal class UpscaleNpuHost private constructor(private val context: Context) : ServiceConnection, AutoCloseable {
    companion object {
        const val ENV = "DROIDDECK_UPSCALE_NPU_HOST"
        private const val TAG = "UpscaleNpuHost"

        internal val socketName: String by lazy {
            val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
            "droiddeck-upscale-npu-" + bytes.joinToString("") { "%02x".format(it) }
        }

        /** The helper can be of use in this session: an NPU this layer can run, and a game with the upscaler on. */
        internal fun wanted(npuHere: Boolean, anyUpscaler: Boolean): Boolean = npuHere && anyUpscaler

        fun forSession(context: Context): UpscaleNpuHost? {
            val npuHere = runCatching { UpscaleComponent.npu() != null || UpscaleComponent.npuOffArch() != null }.getOrDefault(false)
            val anyUpscaler = runCatching {
                val config = GameEnvironmentStore.read(context)
                config.games.keys.any { com.droiddeck.launcher.core.GameUpscaler.choice(config, it) != null }
            }.getOrDefault(false)
            if (!wanted(npuHere, anyUpscaler)) return null
            val host = UpscaleNpuHost(context.applicationContext)
            return if (host.bind()) host else null
        }
    }

    private var bound = false
    private var closed = false

    val env: String get() = "$ENV=$socketName"

    @Synchronized
    private fun bind(): Boolean {
        // The action carries the name: a new name is a new binding, so onBind runs for it.
        val intent = Intent(context, UpscaleNpuHostService::class.java)
            .setAction(socketName)
            .putExtra(UpscaleNpuHostService.EXTRA_SOCKET, socketName)
        bound = try {
            context.bindService(intent, this, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot bind the NPU helper", e)
            false
        }
        return bound
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        Log.i(TAG, "NPU helper bound")
    }

    override fun onServiceDisconnected(name: ComponentName) {
        // Its process ended (a FastRPC watchdog or a crash in Qualcomm's libraries): games move to their GPU engine.
        Log.w(TAG, "NPU helper process ended; NPU upscaling falls back to the GPU in DroidDeck-Proton games")
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        if (bound) runCatching { context.unbindService(this) }
        bound = false
    }
}
