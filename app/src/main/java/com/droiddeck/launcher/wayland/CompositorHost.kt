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
                if (!vsyncRunning || generation != vsyncGeneration) return@postVsyncCallback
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
            if (!vsyncRunning || generation != vsyncGeneration) return@postFrameCallback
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
    ): Boolean {
        WaylandCompositor.nativeSetClockControl(java.io.File(context.filesDir, "${com.droiddeck.launcher.runtime.LinuxRuntime.DIR}/tmp/.dd-clock").path)
        xrHandoff.supersede()
        flatBinding = Any()
        frameGenRearm.take()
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
        // A holder can still receive size changes after XR has taken the clock.
        if (!started || attached !== surface) return
        WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        xrHandoff.supersede()
        WaylandCompositor.nativeLog("screen", "surface resized: rebinding the window, frame generation re-armed after")
        WaylandCompositor.nativeSetSurface(null)
        WaylandCompositor.nativeSetSurface(surface)
        resumeVsync()
        scheduleRearm(surface, rearm)
    }

    private val frameGenRearm = FrameGenRearm(this) {
        Handler(android.os.Looper.getMainLooper()).postDelayed(it, 600)
    }

    private fun scheduleRearm(surface: Surface, rearm: () -> Unit) {
        flatBinding = Any()
        frameGenRearm.schedule {
            if (attached === surface && surface.isValid && vsyncRunning) rearm()
        }
    }

    @Synchronized
    fun rearmFrameGen(rearm: () -> Unit) {
        val screen = attached ?: return
        if (!started || !vsyncRunning) return
        WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
        WaylandCompositor.nativeLog("screen", "presenting window changed: frame generation re-armed")
        scheduleRearm(screen, rearm)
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

    private var flatBinding = Any()


    // A failed XR transfer restores this binding. Reusing the Surface after a rebind does not.
    internal fun frameGenBinding(): Any? {
        check(Thread.holdsLock(this))
        return if (started && attached?.isValid == true) flatBinding else null
    }

    private val xrHandoff = XrHandoff(this)

    fun attachXr(): Boolean = xrHandoff.transfer(
        suspendScreen = {
            check(started) { "DroidDeck compositor is not running" }
            val screen = attached
            val ticking = vsyncRunning
            val rearm = frameGenRearm.take()
            fun restore() {
                if (screen != null && screen.isValid) {
                    WaylandCompositor.nativeSetSurface(screen)
                    if (ticking) {
                        resumeVsync()
                        rearm?.let(frameGenRearm::schedule)
                    }
                } else {
                    attached = null
                }
            }
            WaylandCompositor.nativeSetSurface(null)
            pauseVsync()
            ::restore
        },
        awaitRelease = {
            WaylandCompositor.nativeVsync(System.nanoTime())
            WaylandCompositor.nativeWaitSurface(3000)
        },
        activate = {
            WaylandCompositor.nativeSetCardboard(false, 1, 0.064f, 3f, 4f, 0f, 0f, 90f, 0f, 0f, false, 0f)
            WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
            WaylandCompositor.nativeSetZeroCopy(false)
            attached = null
        },
    )

    @Synchronized
    fun detach(surface: Surface?) {
        if (!started) return
        if (surface != null && attached !== surface) return
        frameGenRearm.take()
        if (surface != null) {
            if (xrHandoff.releaseOutgoingScreen()) {
                attached = null
                return
            }
        }
        xrHandoff.supersede()
        attached = null
        pauseVsync()
        WaylandCompositor.nativeSetSurface(null)
    }

    private fun resumeVsync() {
        if (vsyncRunning) return
        val generation = ++vsyncGeneration
        vsyncRunning = true
        WaylandCompositor.nativeLog("screen", if (ownVsyncThread) "screen tick runs on its own display-priority thread" else "screen tick runs on the main thread")
        if (!ownVsyncThread) {
            val main = android.os.Looper.getMainLooper()
            if (android.os.Looper.myLooper() == main) postVsync(generation)
            else Handler(main).post { if (generation == vsyncGeneration && vsyncRunning) postVsync(generation) }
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
        xrHandoff.cancelAndRestore()
        WaylandCompositor.nativeSetClockControl(null)
        if (started) WaylandCompositor.nativeResetFirstFrame()
    }

    val isStarted: Boolean get() = started
}

/** XR rollback can restore the same screen on a different vsync generation. */
internal class FrameGenRearm(private val lock: Any, private val post: (Runnable) -> Unit) {
    private class Request(val action: () -> Unit)
    private var pending: Request? = null

    fun schedule(action: () -> Unit) = synchronized(lock) {
        val request = Request(action)
        pending = request
        post(Runnable {
            synchronized(lock) {
                if (pending === request) {
                    pending = null
                    request.action()
                }
            }
        })
    }

    fun take(): (() -> Unit)? = synchronized(lock) {
        val action = pending?.action
        pending = null
        action
    }
}
