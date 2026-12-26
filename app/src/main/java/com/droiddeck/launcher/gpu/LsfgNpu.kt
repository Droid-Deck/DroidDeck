package com.droiddeck.launcher.gpu

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.R
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** LSFG's motion estimation on the Hexagon compute DSP: whether this process can run the engine, and where its files live. */
object LsfgNpu {
    const val OK = 0
    const val NO_TRANSPORT = 1
    const val NO_DSP = 2
    const val NO_DSP_LIBRARY = 3
    const val DSP_UNSUITABLE = 4
    const val UNCHECKED = -2
    const val DLL_REFUSED = -3
    const val FLOW_MEMORY = 0x7f02
    private const val BUSY = -1
    private const val IDLE = -4
    private const val CAPABILITY_ONLY = -1
    private const val MAX_PROBES = 15

    fun lowerFlow(percent: Int) = FrameGen.LSFG_FLOW_PERCENTS.filter { it < percent }.maxOrNull()

    data class State(val status: Int, val detail: String = "") {
        val usable: Boolean get() = status == OK

        companion object {
            val NONE = State(UNCHECKED)
        }
    }

    data class Check(val state: State, val at: Long)

    private const val TAG = "LsfgNpu"
    private const val PREFS = "lsfg_npu"
    private const val KEY_STATUS = "last_status"
    private const val KEY_DETAIL = "last_detail"
    private const val KEY_AT = "last_at"
    private const val DSP_LIBRARY = "libthorflow_skel.so"
    private const val ASSET = "lsfg-npu/$DSP_LIBRARY"

    private val reportLock = Any()
    private var state = State.NONE
    @Volatile internal var reportGeneration = 0L
        private set

    fun dspDir(context: Context) = File(context.filesDir, "lsfg/npu/dsp")
    fun paramsDir(context: Context) = File(context.filesDir, "lsfg/npu/params")

    fun blocked(context: Context, state: State): String? = when (state.status) {
        OK, FLOW_MEMORY -> null
        UNCHECKED -> context.getString(R.string.lsfg_npu_checking)
        NO_TRANSPORT, NO_DSP, DSP_UNSUITABLE -> context.getString(R.string.lsfg_npu_unavailable)
        DLL_REFUSED -> context.getString(R.string.lsfg_npu_dll)
        else -> context.getString(R.string.lsfg_npu_failed)
    }

    internal fun resetReport() = synchronized(reportLock) {
        state = State.NONE
        reportGeneration += 1
    }

    fun report(context: Context): String = synchronized(reportLock) {
        report(state, lastCheck(context))
    }

    internal fun report(current: State, last: Check?): String = when {
        current != State.NONE -> describe(current)
        last == null -> "not checked"
        else -> "no current result; last check " +
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(last.at)) + ": " + describe(last.state)
    }

    private fun describe(state: State) = "status ${state.status} ${state.detail}".trim()

    internal fun remember(context: Context, check: Check) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_STATUS, check.state.status).putString(KEY_DETAIL, check.state.detail).putLong(KEY_AT, check.at).apply()
    }

    internal fun lastCheck(context: Context): Check? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_STATUS)) return null
        return Check(State(prefs.getInt(KEY_STATUS, UNCHECKED), prefs.getString(KEY_DETAIL, null).orEmpty()), prefs.getLong(KEY_AT, 0L))
    }

    // Only a capability check opens a DSP session and may decode Lossless.dll.
    internal fun check(context: Context, liveFlow: Int): State? {
        // The old drawer effect can start another poll before Compose handles a preset change.
        if (liveFlow > 0 && liveFlow != FrameGen.lsfgFlowPercent(context)) return null
        if (liveFlow <= 0) install(context)
        // Only a capability check needs it: the menu asks for a live flow every second, and this reads the shader cache's file.
        val lsfg4 = liveFlow <= 0 && FrameGen.lsfgModel(context) == FrameGen.LSFG_MODEL_4 && Lossless.hasLsfg4(context)
        val detail = arrayOfNulls<String>(1)
        val status = try {
            LsfgNative.nativeNpuStatus(dspDir(context).path, paramsDir(context).path, detail, liveFlow, lsfg4)
        } catch (t: Throwable) {
            Log.w(TAG, "no engine in this build", t)
            NO_TRANSPORT
        }
        return when (status) {
            BUSY -> null
            IDLE -> State.NONE
            else -> State(status, detail[0].orEmpty())
        }
    }

    internal class Poll(private val liveFlow: Int) {
        val generation = reportGeneration
        private var attempts = 0
        private var capability: State? = null
        private var live = State.NONE

        val current: State get() = if (live != State.NONE) live else capability ?: State.NONE
        val finished: Boolean get() = current.status == NO_TRANSPORT ||
            (liveFlow == 0 && (capability != null || attempts >= MAX_PROBES))

        suspend fun next(context: Context, read: suspend (Int) -> State?) {
            if (finished || generation != reportGeneration) return
            if (liveFlow == 0) attempts++
            val answer = read(liveFlow) ?: return
            if (generation != reportGeneration) return
            if (liveFlow == 0) {
                if (record(context, answer, generation)) capability = answer
            } else if (answer != State.NONE) {
                if (record(context, answer, generation)) live = answer
            } else {
                if (live == State.NONE && capability != null) return
                if (!record(context, State.NONE, generation)) return
                live = State.NONE
                // Returning to a cached capability must not timestamp it as a new observation.
                if (capability != null || attempts >= MAX_PROBES) return
                attempts++
                val result = read(CAPABILITY_ONLY) ?: return
                if (record(context, result, generation)) capability = result
            }
        }
    }

    // A drawer check can finish after a game or preset change has reset the report.
    internal fun record(context: Context, found: State, generation: Long): Boolean = synchronized(reportLock) {
        if (generation != reportGeneration) return@synchronized false
        if (found == state) return@synchronized true
        if (found != State.NONE) {
            Log.i(TAG, "engine status ${found.status}: ${found.detail}")
            remember(context, Check(found, System.currentTimeMillis()))
        }
        state = found
        true
    }

    /** Copies the DSP library out of the APK. Without one in the APK, what is there stays. */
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
