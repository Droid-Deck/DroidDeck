package com.droiddeck.launcher.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coil.imageLoader
import com.droiddeck.launcher.session.SessionState

/** The launcher's decoded pictures. They are given back while a session covers the launcher and read again on its return. */
internal object LauncherPictures {
    private const val COLLECT_AFTER_MS = 2_000L

    var held by mutableStateOf(true)
        private set
    private val main = Handler(Looper.getMainLooper())
    private var started = 0

    fun launcherStarted() {
        started++
        held = true
    }

    fun launcherStopped(launcher: Context) {
        started = (started - 1).coerceAtLeast(0)
        release(launcher)
    }

    fun sessionShown(context: Context) = release(context)

    private fun release(context: Context) {
        if (!held || !covered(started, SessionState.running, SessionState.firstFrameSeen)) return
        held = false
        context.imageLoader.memoryCache?.clear()
        // Bitmap memory is native: it goes only when the collector finds the dropped references, which a quiet game can put off for long.
        main.postDelayed({ if (!held) Thread({ Runtime.getRuntime().gc() }, "launcher-pictures").start() }, COLLECT_AFTER_MS)
    }

    internal fun covered(launchersStarted: Int, sessionRunning: Boolean, sessionDrawn: Boolean): Boolean =
        launchersStarted == 0 && sessionRunning && sessionDrawn
}
