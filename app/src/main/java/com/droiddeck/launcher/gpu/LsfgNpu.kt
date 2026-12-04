package com.droiddeck.launcher.gpu

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** LSFG's motion estimation on the Hexagon compute DSP: whether this process can run the engine, and where its files live. */
object LsfgNpu {
    const val OK = 0
    const val NO_TRANSPORT = 1
    const val NO_DSP = 2
    const val NO_DSP_LIBRARY = 3
    const val DSP_UNSUITABLE = 4
    const val UNCHECKED = -2
    const val DLL_REFUSED = -3
    private const val BUSY = -1

    data class State(val status: Int, val detail: String = "") {
        val usable: Boolean get() = status == OK

        companion object {
            val NONE = State(UNCHECKED)
        }
    }

    private const val TAG = "LsfgNpu"
    private const val DSP_LIBRARY = "libthorflow_skel.so"
    private const val ASSET = "lsfg-npu/$DSP_LIBRARY"

    var state by mutableStateOf(State.NONE)
        private set

    fun dspDir(context: Context) = File(context.filesDir, "lsfg/npu/dsp")
    fun paramsDir(context: Context) = File(context.filesDir, "lsfg/npu/params")

    fun blocked(context: Context, state: State): String? = when (state.status) {
        OK -> null
        UNCHECKED -> context.getString(R.string.lsfg_npu_checking)
        NO_TRANSPORT, NO_DSP, DSP_UNSUITABLE -> context.getString(R.string.lsfg_npu_unavailable)
        DLL_REFUSED -> context.getString(R.string.lsfg_npu_dll)
        else -> context.getString(R.string.lsfg_npu_failed)
    }

    fun report(): String = if (state == State.NONE) "not checked" else "status ${state.status} ${state.detail}".trim()

    /**
     * Asks the engine. It opens a session on the DSP, and decodes a Lossless.dll it has not seen, which takes seconds:
     * never on the main thread.
     */
    @Synchronized
    fun refresh(context: Context) {
        install(context)
        val detail = arrayOfNulls<String>(1)
        val status = try {
            LsfgNative.nativeNpuStatus(dspDir(context).path, paramsDir(context).path, detail)
        } catch (t: Throwable) {
            Log.w(TAG, "no engine in this build", t)
            NO_TRANSPORT
        }
        // An open engine can't be asked again, so the last answer stands.
        if (status == BUSY) {
            if (state == State.NONE) state = State(OK)
            return
        }
        val found = State(status, detail[0].orEmpty())
        if (found != state) Log.i(TAG, "engine status ${found.status}: ${found.detail}")
        state = found
    }

    /** Copies the DSP library out of the APK when the build ships one; a library placed there by other means is kept. */
    @Synchronized
    fun install(context: Context) {
        val dir = dspDir(context)
        val target = File(dir, DSP_LIBRARY)
        val stamp = File(dir, "$DSP_LIBRARY.stamp")
        val build = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }
            .getOrDefault(0L).toString()
        if (target.isFile && runCatching { stamp.readText() }.getOrNull() == build) return
        try {
            context.assets.open(ASSET).use { input ->
                dir.mkdirs()
                val staged = File(dir, "$DSP_LIBRARY.staged")
                staged.outputStream().use { input.copyTo(it) }
                if (!staged.renameTo(target)) {
                    staged.delete()
                    throw IOException("could not replace $target")
                }
                stamp.writeText(build)
            }
        } catch (e: FileNotFoundException) {
            return
        } catch (e: IOException) {
            Log.w(TAG, "could not install $ASSET", e)
        }
    }

}
