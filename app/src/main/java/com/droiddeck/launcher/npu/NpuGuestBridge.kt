package com.droiddeck.launcher.npu

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import com.droiddeck.launcher.BuildConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal enum class NpuPowerMode(val value: String) {
    AUTO("auto"), ECO("eco"), PERF("perf");

    companion object {
        fun fromValue(value: String?) = entries.firstOrNull { it.value.equals(value?.trim(), ignoreCase = true) }
        fun parse(value: String?) = fromValue(value) ?: AUTO
    }
}

internal enum class VelaHtp(val version: String) {
    V79("79"), V81("81");

    val stub get() = "libQnnHtpV${version}Stub.so"
    val skel get() = "adsp/libQnnHtpV${version}Skel.so"
    fun graphs(root: File) = File(root, "graphs/v$version")

    companion object {
        private val supportedModels = Regex("SM(8750|8850)(P)?(-[A-Z0-9]+)?", RegexOption.IGNORE_CASE)

        fun forSoc(model: String?): VelaHtp? =
            when (model?.trim()?.let(supportedModels::matchEntire)?.groupValues?.get(1)) {
                "8750" -> V79
                "8850" -> V81
                else -> null
            }
    }
}

internal fun velaGraphStems(directory: File): List<String> = directory.listFiles().orEmpty()
    .asSequence()
    .filter { it.extension == "bin" && it.isFile && it.canRead() && it.length() > 0 }
    .map { it.nameWithoutExtension }
    .filter { it.isNotEmpty() && !it.startsWith('.') && ',' !in it }
    .sorted()
    .toList()

internal enum class NpuUpscalingAvailability { UNSUPPORTED, BUILD_DISABLED, MISSING_FILES, READY }

internal class NpuGuestBridge private constructor(
    private val context: Context,
    private val config: Config,
) : ServiceConnection, AutoCloseable {
    companion object {
        private const val TAG = "NpuGuestBridge"
        private const val LAYER_DIR = "/opt/droiddeck-vela"
        private const val LAYER_PATH = "VK_ADD_IMPLICIT_LAYER_PATH"
        private val QAIRT_LIBS = listOf("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so")

        private fun deviceChip(): VelaHtp? {
            if (Build.VERSION.SDK_INT < 31 || !Build.SUPPORTED_ABIS.contains("arm64-v8a")) return null
            return VelaHtp.forSoc(Build.SOC_MODEL)
        }

        fun availability(context: Context): NpuUpscalingAvailability {
            val chip = deviceChip() ?: return NpuUpscalingAvailability.UNSUPPORTED
            if (!BuildConfig.VELA_NPU_BRIDGE) return NpuUpscalingAvailability.BUILD_DISABLED
            val ready = assets(context.filesDir, File(context.applicationInfo.nativeLibraryDir), chip, npusr = true)
            return if (ready == null) NpuUpscalingAvailability.MISSING_FILES else NpuUpscalingAvailability.READY
        }

        fun forSession(context: Context, environment: List<String>, upscalingEnabled: Boolean): NpuGuestBridge? {
            if (!BuildConfig.VELA_NPU_BRIDGE) return null
            val chip = deviceChip() ?: return null
            val config = config(context.filesDir, File(context.applicationInfo.nativeLibraryDir), environment, chip, upscalingEnabled)
                ?: return null
            return NpuGuestBridge(context.applicationContext, config)
        }

        internal fun config(
            files: File, libraries: File, environment: List<String>, chip: VelaHtp,
            upscalingEnabled: Boolean = false,
        ): Config? {
            val universal = environment.env("VELA_NPUSR")
            val fsr = environment.env("VELA_NPU")
            val npusr = environment.env("DISABLE_VELA_NPUSR") == null &&
                (universal == "1" || (universal == null && fsr == null && upscalingEnabled))
            if (!npusr && (fsr != "1" || environment.env("DISABLE_VELA_NPU") != null)) return null

            val model = environment.env("VELA_NPUSR_MODEL")?.takeIf { it.isNotBlank() }
            val customSocket = !environment.env("VELA_NPUSR_SOCK").isNullOrBlank()
            val assets = assets(files, libraries, chip, npusr, allowCustomGraph = model != null || customSocket)
                ?: return null
            return Config(
                assets.root, npusr, NpuPowerMode.parse(environment.env("DD_NPU_POWER_MODE")),
                if (npusr) model ?: assets.cunnyModel ?: "cunny" else null,
            )
        }

        private data class Assets(val root: File, val cunnyModel: String?)

        private fun assets(
            files: File, libraries: File, chip: VelaHtp, npusr: Boolean, allowCustomGraph: Boolean = false,
        ): Assets? {
            if (!libraries.has(chip.stub) || QAIRT_LIBS.any { !libraries.has(it) }) return null
            val layer = if (npusr) "npusr" else "npu"
            for (root in listOf(File(files, "npu/vela"), File(files, "npu/vela37"))) {
                val layers = File(root, "layers")
                if (!layers.has("VkLayer_VELA_$layer.json") || !layers.has("libVkLayer_VELA_$layer.so") ||
                    !root.has(chip.skel)) continue
                val graphs = velaGraphStems(chip.graphs(root))
                if (graphs.isEmpty()) continue
                val model = when {
                    graphs.any { it.startsWith("cunny_8x32_") || it.startsWith("cunny8x32_") } -> "cunny_hq"
                    graphs.any { it.startsWith("cunny_") || it.startsWith("cunny4x32_") } -> "cunny"
                    else -> null
                }
                if (!npusr || model != null || allowCustomGraph) return Assets(root, model)
            }
            return null
        }

        private fun File.has(path: String) = File(this, path).let { it.isFile && it.canRead() }
        private fun List<String>.env(key: String) =
            lastOrNull { it.startsWith("$key=") }?.substringAfter('=')
    }

    internal data class Config(val root: File, val npusr: Boolean, val power: NpuPowerMode, val universalModel: String?) {
        val layerBind: String get() = "${File(root, "layers").absolutePath}:$LAYER_DIR"

        fun configureEnvironment(environment: MutableList<String>) {
            val previous = environment.env(LAYER_PATH)?.takeIf { it.isNotBlank() }
            fun set(key: String, value: String) {
                environment.removeAll { it.startsWith("$key=") }
                environment.add("$key=$value")
            }
            set(LAYER_PATH, listOfNotNull(LAYER_DIR, previous).joinToString(":"))
            set("VELA_NPU", if (npusr) "0" else "1")
            set("VELA_NPUSR", if (npusr) "1" else "0")
            universalModel?.let { set("VELA_NPUSR_MODEL", it) }
        }
    }

    private val startup = CountDownLatch(1)
    private val replies = Messenger(Handler(Looper.getMainLooper(), ::onHealth))
    private var closed = false
    private var bindingRequested = false
    @Volatile private var ready = false

    val layerBind: String get() = config.layerBind
    fun configureEnvironment(environment: MutableList<String>) = config.configureEnvironment(environment)

    fun awaitReady(): Boolean {
        val bound = synchronized(this) {
            if (closed) return false
            val intent = Intent(context, NpuUpscalerService::class.java)
                .putExtra(NpuUpscalerService.ASSET_ROOT, config.root.absolutePath)
                .putExtra(NpuUpscalerService.POWER, config.power.value)
            bindingRequested = true
            try {
                context.bindService(intent, this, Context.BIND_AUTO_CREATE)
            } catch (e: SecurityException) {
                Log.w(TAG, "Cannot bind :npu", e)
                false
            }
        }
        if (!bound) return false
        return try {
            if (!startup.await(5, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out waiting for :npu")
                false
            } else ready
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    @Synchronized
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (closed) return
        try {
            Messenger(binder).send(Message.obtain(null, NpuUpscalerService.HEALTH).apply { replyTo = replies })
        } catch (_: RemoteException) {
            onServiceDisconnected(name)
        }
    }

    @Synchronized
    private fun onHealth(reply: Message): Boolean {
        if (closed || reply.what != NpuUpscalerService.HEALTH) return true
        val error = reply.data.getString(NpuUpscalerService.ERROR)
        val sockets = reply.data.getInt(NpuUpscalerService.SOCKETS)
        if (error != null) {
            Log.w(TAG, error)
            close()
        } else if (sockets > 0 && !ready) {
            ready = true
            Log.i(TAG, ":npu listening on $sockets sockets (${reply.data.getString(NpuUpscalerService.POWER)})")
            startup.countDown()
        }
        return true
    }

    @Synchronized
    override fun onServiceDisconnected(name: ComponentName) {
        if (!closed) Log.w(TAG, ":npu disconnected; leaving the guest session running")
        close()
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = close()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        ready = false
        if (bindingRequested) context.unbindService(this)
        startup.countDown()
    }
}
