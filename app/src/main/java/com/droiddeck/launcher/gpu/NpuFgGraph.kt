package com.droiddeck.launcher.gpu

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.TarZst
import com.droiddeck.launcher.session.UpscaleComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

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
    @Volatile private var verifiedRuntime: String? = null
    private val mutableState = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = mutableState.asStateFlow()

    private fun privateRoot(context: Context) = File(context.filesDir, "npu_fg")
    fun runtimeDir(context: Context) = File(privateRoot(context), "runtime")
    internal fun systemRuntime(context: Context): Boolean =
        runCatching { UpscaleComponent.npu()?.systemLibs == true }.getOrDefault(false)
    private fun runtimeKey(context: Context, arch: String) = runtimeDir(context).absolutePath + ":" + arch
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
        return File(privateRoot(context), "$a/$MODEL")
    }

    private fun qnnReady(context: Context): Boolean {
        val npu = runCatching { UpscaleComponent.npu() }.getOrNull() ?: return false
        return npu.systemLibs ||
            runCatching { UpscaleComponent.filesReady(context, setOf(UpscaleComponent.Group.NPU)) }.getOrDefault(false)
    }

    fun ready(context: Context): Boolean {
        val a = arch(context) ?: return false
        if (!qnnReady(context)) return false
        val f = File(privateRoot(context), "$a/$MODEL")
        if (!f.isFile || f.length() != expectedSize(a)) return false
        return systemRuntime(context) || verifiedRuntime == runtimeKey(context, a)
    }

    fun refresh(context: Context) {
        if (mutableState.value is State.Downloading) return
        mutableState.value = when {
            ready(context) -> State.Ready
            mutableState.value is State.Failed -> mutableState.value
            else -> State.Missing
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun stageFile(src: File, dst: File, f: UpscaleComponent.DataFile): Boolean {
        if (dst.isFile && dst.length() == f.size && sha256(dst) == f.sha256) {
            dst.setReadable(true, false)
            dst.setExecutable(true, false)
            return true
        }
        if (!src.isFile || src.length() != f.size) return false
        dst.parentFile?.mkdirs()
        val part = File(dst.path + ".part")
        part.delete()
        val ok = runCatching {
            src.inputStream().use { input -> part.outputStream().use { output -> input.copyTo(output, 1 shl 20) } }
            part.length() == f.size && sha256(part) == f.sha256
        }.getOrDefault(false)
        if (!ok) {
            part.delete()
            return false
        }
        if (!part.renameTo(dst)) {
            part.delete()
            return false
        }
        dst.setReadable(true, false)
        dst.setExecutable(true, false)
        return true
    }

    private fun stageRuntime(context: Context, arch: String): Boolean {
        verifiedRuntime = null
        val srcRoot = UpscaleComponent.dataDir(context)
        val dstRoot = runtimeDir(context)
        val wanted = UpscaleComponent.wantedFiles(setOf(UpscaleComponent.Group.NPU), arch)
        for (f in wanted) {
            if (!stageFile(File(srcRoot, f.relative), File(dstRoot, f.relative), f)) {
                dstRoot.deleteRecursively()
                return false
            }
        }
        verifiedRuntime = runtimeKey(context, arch)
        return true
    }

    fun delete(context: Context): Boolean {
        val app = context.applicationContext
        synchronized(lock) {
            if (busy) return false
        }
        val target = modelFile(app) ?: return false
        val removed = target.delete()
        File(target.path + ".part").delete()
        if (mutableState.value !is State.Downloading) mutableState.value = State.Missing
        return removed || !target.exists()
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

    private fun install(context: Context): Boolean {
        val a = arch(context) ?: return false
        val target = modelFile(context) ?: return false
        if (!UpscaleComponent.ensureNpuFiles(context) || !qnnReady(context)) {
            Log.w(TAG, "QNN files are not ready")
            return false
        }
        if (!systemRuntime(context)) {
            if (!stageRuntime(context, a)) {
                Log.w(TAG, "could not stage a verified copy of the NPU runtime")
                return false
            }
        } else if (UpscaleComponent.filesReady(context, setOf(UpscaleComponent.Group.NPU))) {
            if (!stageRuntime(context, a)) Log.w(TAG, "could not stage the bundled QNN runtime fallback")
        }
        if (target.isFile && target.length() == expectedSize(a)) return true
        val part = File(target.path + ".part")
        target.parentFile?.mkdirs()
        part.delete()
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
