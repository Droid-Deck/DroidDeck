package com.droiddeck.launcher.ui

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.findViewTreeCompositionContext
import coil.imageLoader
import com.droiddeck.launcher.session.SessionState
import java.lang.ref.WeakReference

/** The launcher's decoded pictures. They are given back while a session covers the launcher and read again on its return. */
internal object LauncherPictures {
    private const val RECOMPOSE_MS = 500L
    private const val COLLECT_AFTER_MS = 2_000L

    var held by mutableStateOf(true)
        private set
    private val main = Handler(Looper.getMainLooper())
    private var started = 0
    private var stopped: WeakReference<Activity>? = null

    fun launcherStarted() {
        started++
        held = true
    }

    fun launcherStopped(launcher: Activity) {
        started = (started - 1).coerceAtLeast(0)
        stopped = WeakReference(launcher)
        release(launcher)
    }

    fun sessionShown(context: Context) = release(context)

    private fun release(context: Context) {
        if (!held || !covered(started, SessionState.running, SessionState.firstFrameSeen)) return
        held = false
        context.imageLoader.memoryCache?.clear()
        stopped?.get()?.let(::recomposeStopped)
        // Bitmap memory is native: it goes only when the collector finds the dropped references, which a quiet game can put off for long.
        main.postDelayed({ if (!held) Thread({ Runtime.getRuntime().gc() }, "launcher-pictures").start() }, COLLECT_AFTER_MS)
    }

    /** A stopped window does not recompose, so what it has composed would keep its pictures. */
    private fun recomposeStopped(launcher: Activity) {
        val content = launcher.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)
        val recomposer = content?.findViewTreeCompositionContext() as? Recomposer ?: return
        recomposer.resumeCompositionFrameClock()
        main.postDelayed({ if (!held) recomposer.pauseCompositionFrameClock() }, RECOMPOSE_MS)
    }

    internal fun covered(launchersStarted: Int, sessionRunning: Boolean, sessionDrawn: Boolean): Boolean =
        launchersStarted == 0 && sessionRunning && sessionDrawn
}
