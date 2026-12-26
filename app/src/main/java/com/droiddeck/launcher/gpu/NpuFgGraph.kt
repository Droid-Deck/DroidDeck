package com.droiddeck.launcher.gpu

import android.content.Context
import android.os.Environment
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.TarZst
import com.droiddeck.launcher.session.UpscaleComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream

/** The RIFE 4.15-lite graph used by the compositor's NPU frame generation, fetched from Vela's NPU package. */
object NpuFgGraph {
    private const val TAG = "NpuFgGraph"
    private const val MODEL = "rife415_lite_288x160_pyr_gs16_b23.bin"
    private const val TAR_URL = "https://github.com/zrprod9-cmyk/vela/releases/download/v0.24.0/vela-npu-user-38.tar.zst"
    private const val TAR_SHA = "d67c2017070e5a3a2a4a73bbb7cd8e5045a636ee1787607618f1c517018dfb8a"
    private const val TAR_NAME = "vela-npu-user-38.tar.zst"

    sealed interface State {
        data object Missing : State
        data class Downloading(val progress: Float) : State
        data object Ready : State
        data class Failed(val message: String) : State
    }

    private val lock = Any()
    @Volatile private var busy = false
    private val mutableState = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = mutableState.asStateFlow()

    fun dataDir(context: Context) = UpscaleComponent.dataDir(context)
    fun arch(context: Context): String? =
        runCatching { UpscaleComponent.npuArch() ?: UpscaleComponent.npuOffArch() }.getOrNull()

    internal fun packagePath(arch: String): String? = when (arch) {
        "v73", "v75" -> "./graphs/$MODEL"
        "v79" -> "./graphs/v79/$MODEL"
        "v81" -> "./graphs/v81/$MODEL"
        else -> null
    }

    internal fun expectedSize(arch: String): Long = when (arch) {
        "v73", "v75" -> 3600384L
        "v79" -> 3657728L
        "v81" -> 3682304L
        else -> -1L
    }

    fun modelFile(context: Context): File? {
        val a = arch(context) ?: return null
        if (packagePath(a) == null) return null
        return File(dataDir(context), "npu_fg/$a/$MODEL")
    }

    private fun qnnReady(context: Context): Boolean {
        val npu = runCatching { UpscaleComponent.npu() }.getOrNull() ?: return false
        return npu.systemLibs || runCatching { UpscaleComponent.filesReady(context, setOf(UpscaleComponent.Group.NPU)) }.getOrDefault(false)
    }

    fun ready(context: Context): Boolean {
        val a = arch(context) ?: return false
        val f = File(dataDir(context), "npu_fg/$a/$MODEL")
        return f.isFile && f.length() == expectedSize(a) && qnnReady(context)
    }

    fun refresh(context: Context) {
        if (mutableState.value is State.Downloading) return
        mutableState.value = when {
            ready(context) -> State.Ready
            mutableState.value is State.Failed -> mutableState.value
            else -> State.Missing
        }
    }

    /** Fetches the QNN files and the RIFE graph once; safe to call repeatedly. */
    fun ensure(context: Context) {
        val app = context.applicationContext
        if (ready(app)) {
            mutableState.value = State.Ready
            return
        }
        synchronized(lock) {
            if (busy) return
            busy = true
        }
        mutableState.value = State.Downloading(0f)
        Thread({
            val result = runCatching { install(app) }
            val state = result.fold(
                onSuccess = { ok -> if (ok) State.Ready else State.Failed(Downloader.lastFailure() ?: "NPU model not installed") },
                onFailure = { State.Failed(it.message ?: it.javaClass.simpleName) },
            )
            synchronized(lock) { busy = false }
            mutableState.value = state
            if (state is State.Failed) Log.w(TAG, "NPU frame generation model failed: ${state.message}")
        }, "npu-fg-model").start()
    }

    @Suppress("DEPRECATION")
    private fun copyLocal(context: Context, arch: String, part: File): Boolean {
        val roots = context.getExternalFilesDirs(null).orEmpty().filterNotNull().map { File(it, "droiddeck-npu-fg") } +
            File(Environment.getExternalStorageDirectory(), "Download/droiddeck-npu-fg")
        return roots.any { root ->
            val local = File(root, "$arch/$MODEL")
            if (!local.isFile || !local.canRead() || local.length() != expectedSize(arch)) return@any false
            runCatching {
                local.inputStream().use { i -> part.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
                true
            }.getOrDefault(false)
        }
    }

    private fun install(context: Context): Boolean {
        val a = arch(context) ?: return false
        val target = modelFile(context) ?: return false
        if (target.isFile && target.length() == expectedSize(a)) return true
        if (!UpscaleComponent.ensureNpuFiles(context) || !qnnReady(context)) {
            Log.w(TAG, "QNN files are not ready")
            return false
        }
        val part = File(target.path + ".part")
        target.parentFile?.mkdirs()
        part.delete()
        if (copyLocal(context, a, part)) {
            if (part.renameTo(target)) {
                mutableState.value = State.Downloading(1f)
                return true
            }
            part.delete()
        }
        val tar = File(context.cacheDir, TAR_NAME)
        var lastProgress = 0f
        val downloaded = Downloader.downloadFile(TAR_URL, tar, true, TAR_SHA) { p ->
            val value = (p.coerceIn(0f, 1f) * 0.9f)
            if (value - lastProgress >= 0.01f || value >= 0.9f) {
                lastProgress = value
                mutableState.value = State.Downloading(value)
            }
        }
        if (!downloaded) {
            Log.w(TAG, "download failed: ${Downloader.lastFailure()}")
            return false
        }
        val entry = packagePath(a) ?: return false
        val ok = FileInputStream(tar).use { input ->
            TarZst.extractSelected(input) { name ->
                if (name == entry || name == entry.removePrefix("./")) part else null
            }
        }
        tar.delete()
        if (!ok || !part.isFile || part.length() != expectedSize(a)) {
            part.delete()
            Log.w(TAG, "graph entry $entry missing or wrong size")
            return false
        }
        if (!part.renameTo(target)) {
            part.delete()
            return false
        }
        mutableState.value = State.Downloading(1f)
        return true
    }
}
