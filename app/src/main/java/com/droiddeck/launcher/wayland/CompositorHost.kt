package com.droiddeck.launcher.wayland

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState

object CompositorHost {
    @Volatile
    private var started = false

    @Volatile
    var displayChoice: String? = null

    @Volatile
    private var vsyncRunning = false

    @Volatile
    private var ownVsyncThread = true

    private val vsyncThread: HandlerThread by lazy {
        HandlerThread("droiddeck-vsync", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    }
    private val vsyncHandler: Handler by lazy { Handler(vsyncThread.looper) }

    @Volatile
    private var vsyncGeneration = 0

    private fun postVsync(generation: Int) {
        val choreographer = Choreographer.getInstance()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            choreographer.postVsyncCallback { data ->
                if (generation != vsyncGeneration) return@postVsyncCallback
                val lines = data.frameTimelines
                val line = data.preferredFrameTimeline
                val period = if (lines.size > 1) {
                    lines[1].expectedPresentationTimeNanos - lines[0].expectedPresentationTimeNanos
                } else {
                    0L
                }
                WaylandCompositor.nativeFrameTimeline(line.expectedPresentationTimeNanos, line.deadlineNanos, period)
                WaylandCompositor.nativeVsync(data.frameTimeNanos)
                if (vsyncRunning) postVsync(generation)
            }
            return
        }
        choreographer.postFrameCallback { frameTimeNanos ->
            if (generation != vsyncGeneration) return@postFrameCallback
            WaylandCompositor.nativeVsync(frameTimeNanos)
            if (vsyncRunning) postVsync(generation)
        }
    }

    @Synchronized
    fun startOrAttach(
        context: android.content.Context,
        surface: Surface,
        xdgRuntimeDir: String,
        driverPath: String?,
        libraryName: String?,
        nativeLibDir: String,
        outputWidth: Int,
        outputHeight: Int,
        refreshHz: Float,
        fpsLimit: Int,
        layerFpsLimit: Int = fpsLimit,
        frameRateVote: Float = refreshHz,
        publishTextRecipient: Boolean = false,
        textRecipientPath: String? = null,
    ): Boolean {
        WaylandCompositor.nativeSetClockControl(java.io.File(context.filesDir, "${com.droiddeck.launcher.runtime.LinuxRuntime.DIR}/tmp/.dd-clock").path)
        ownVsyncThread = SessionPrefs.vsyncThread(context)
        WaylandCompositor.nativeSetRenderOnCommit(SessionPrefs.renderOnCommit(context))
        blackFrameInsertion = SessionPrefs.blackFrameInsertion(context)
        WaylandCompositor.nativeSetBlackFrameInsertion(blackFrameInsertion)
        pace(refreshHz, fpsLimit, layerFpsLimit, frameRateVote)
        if (!SessionState.running) WaylandCompositor.nativeSetOutputSize(outputWidth, outputHeight)
        if (started) {
            attached = surface
            WaylandCompositor.nativeSetSurface(surface)
            resumeVsync()
            return false
        }
        com.droiddeck.launcher.gpu.TpUbwcHint.applyToProcess(context)
        // A new native compositor starts with no guest text input; its first report rebuilds the snapshot.
        WaylandCompositor.resetTextInputState()
        if (publishTextRecipient) {
            val recipientDir = com.droiddeck.launcher.runtime.LinuxRuntime.sessionRoot(context)
            recipientDir.mkdirs()
            WaylandCompositor.setTextRecipientPath(java.io.File(recipientDir, "text-input-generation").path)
        } else if (textRecipientPath != null) {
            val recipientFile = java.io.File(textRecipientPath)
            recipientFile.parentFile?.mkdirs()
            WaylandCompositor.setTextRecipientPath(recipientFile.path)
        }
        WaylandCompositor.nativeStartWithSurface(
            surface, xdgRuntimeDir, driverPath, libraryName, nativeLibDir,
            SessionPrefs.displayDriverFromAuto(context),
        )
        attached = surface
        started = true
        resumeVsync()
        return true
    }

    private var blackFrameInsertion = false
    private var pictureHolds = 0

    private fun pace(refreshHz: Float, fpsLimit: Int, layerFpsLimit: Int, frameRateVote: Float) {
        WaylandCompositor.nativeSetFpsLimit(fpsLimit)
        surfaceFrameRate = SessionPrefs.layerFrameRate(layerFpsLimit, frameRateVote, blackFrameInsertion)
        applySurfaceFrameRate()
        WaylandCompositor.nativeSetLayerFrameRate(surfaceFrameRate)
        WaylandCompositor.nativeSetOutputRefreshRate(refreshHz)
        SessionState.refreshHz = refreshHz
    }

    @Synchronized
    fun updatePacing(refreshHz: Float, fpsLimit: Int, layerFpsLimit: Int = fpsLimit, frameRateVote: Float = refreshHz) {
        if (started) pace(refreshHz, fpsLimit, layerFpsLimit, frameRateVote)
    }

    @Synchronized
    fun setBlackFrameInsertion(on: Boolean, refreshHz: Float, fpsLimit: Int, layerFpsLimit: Int = fpsLimit, frameRateVote: Float = refreshHz) {
        blackFrameInsertion = on
        WaylandCompositor.nativeSetBlackFrameInsertion(on)
        if (started) pace(refreshHz, fpsLimit, layerFpsLimit, frameRateVote)
    }

    /** Presents only pictures until the matching release; false when nothing is strobing. */
    @Synchronized
    fun holdPicture(): Boolean {
        if (!started || !blackFrameInsertion) return false
        if (pictureHolds++ == 0) WaylandCompositor.nativeSetPictureHold(true)
        return true
    }

    @Synchronized
    fun releasePicture() {
        if (pictureHolds == 0) return
        if (--pictureHolds == 0) WaylandCompositor.nativeSetPictureHold(false)
    }

    @Synchronized
    fun resize(surface: Surface, rearm: () -> Unit) {
        if (!started) return
        WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        WaylandCompositor.nativeLog("screen", "surface resized: rebinding the window, frame generation re-armed after")
        WaylandCompositor.nativeSetSurface(null)
        attached = surface
        WaylandCompositor.nativeSetSurface(surface)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(rearm, 600)
    }

    fun rearmFrameGen(rearm: () -> Unit) {
        if (!started) return
        WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        WaylandCompositor.nativeLog("screen", "presenting window changed: frame generation re-armed")
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(rearm, 600)
    }

    private var surfaceFrameRate = 0f
    private var appliedSurfaceFrameRate = Float.NaN
    private var attached: Surface? = null
        set(value) {
            field = value
            appliedSurfaceFrameRate = Float.NaN
            applySurfaceFrameRate()
        }

    private fun applySurfaceFrameRate() {
        val surface = attached ?: return
        if (Build.VERSION.SDK_INT < 30 || !surface.isValid || appliedSurfaceFrameRate == surfaceFrameRate) return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                surface.setFrameRate(surfaceFrameRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ALWAYS)
            } else {
                surface.setFrameRate(surfaceFrameRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
            appliedSurfaceFrameRate = surfaceFrameRate
        } catch (t: IllegalArgumentException) {
            Log.w("CompositorHost", "surface frame rate", t)
        } catch (t: IllegalStateException) {
            Log.w("CompositorHost", "surface frame rate", t)
        }
    }

    @Synchronized
    fun attachXr() {
        check(started) { "DroidDeck compositor is not running" }
        pauseVsync()
        attached = null
        WaylandCompositor.nativeSetTickRate(0f)
        WaylandCompositor.nativeSetSurface(null)
    }

    /** The rate of the window's ticks; without a window a headset ticks the compositor at its own rate. */
    @Synchronized
    fun setTickRate(hz: Float) {
        if (started) WaylandCompositor.nativeSetTickRate(if (attached != null) hz else 0f)
    }

    @Synchronized
    fun detach(surface: Surface?) {
        if (!started) return
        if (surface != null && attached != null && attached !== surface) return
        attached = null
        pauseVsync()
        WaylandCompositor.nativeSetTickRate(0f)
        WaylandCompositor.nativeSetSurface(null)
    }

    private fun resumeVsync() {
        if (vsyncRunning) return
        val generation = ++vsyncGeneration
        vsyncRunning = true
        WaylandCompositor.nativeLog("screen", if (ownVsyncThread) "screen tick runs on its own display-priority thread" else "screen tick runs on the main thread")
        if (!ownVsyncThread) {
            postVsync(generation)
            return
        }
        vsyncHandler.post {
            synchronized(this) {
                if (!vsyncRunning || generation != vsyncGeneration) return@post
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !WaylandCompositor.nativeStartVsync()) {
                    postVsync(generation)
                }
            }
        }
    }

    private fun pauseVsync() {
        vsyncRunning = false
        ++vsyncGeneration
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) WaylandCompositor.nativeStopVsync()
    }

    @Synchronized
    fun newSession() {
        WaylandCompositor.nativeSetClockControl(null)
        WaylandCompositor.resetTextInputState()
        if (started) WaylandCompositor.nativeResetFirstFrame()
    }

    val isStarted: Boolean get() = started

    fun unusableForNewSession(
        sessionRunning: Boolean,
        deviceUnusable: () -> Boolean = WaylandCompositor::displayDeviceUnusable,
    ): Boolean = started && !sessionRunning && deviceUnusable()
}
