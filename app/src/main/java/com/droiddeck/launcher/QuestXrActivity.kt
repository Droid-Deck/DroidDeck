package com.droiddeck.launcher

import android.app.NativeActivity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.widget.Toast
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.xr.XrLayerSource
import com.droiddeck.launcher.session.xr.XrPanels
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor

class QuestXrActivity : NativeActivity(), XrLayerSource {
    private var steamVrStarted = false
    private var retryAttachAt = 0L
    @Volatile private var closing = false
    @Volatile private var steamVrStatus = SteamVr.Status.UNAVAILABLE
    private var sessionId: String? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        // NativeActivity opens the library itself, but the layer host's JNI methods resolve only
        // through a System.loadLibrary.
        System.loadLibrary("droiddeckxr")
        sessionId = SessionState.sessionId
        SessionService.setXrActivityVisible(this, true)
        super.onCreate(savedInstanceState)
    }

    fun onXrActive(active: Boolean): Boolean {
        if (active && (closing || SystemClock.elapsedRealtime() < retryAttachAt)) return false
        retryAttachAt = 0L
        var ready = false
        try {
            if (active) {
                if (!sessionAlive()) {
                    leaveXr("Steam session ended", false)
                    return false
                }
                check(CompositorHost.isStarted) { "DroidDeck compositor is not running" }
                SessionService.resume(this)
                ready = CompositorHost.attachXr()
                if (!ready) retryAttachAt = SystemClock.elapsedRealtime() + 250L
            }
        } finally {
            XrPanels.setDrawing(ready)
            SessionService.setXrActivityVisible(this, !closing && (ready || retryAttachAt != 0L))
        }
        if (ready) startSteamVr()
        return ready
    }

    private fun startSteamVr() {
        if (!steamVrStarted) {
            steamVrStarted = true
            Thread({
                try {
                    val started = synchronized(steamVrLock) {
                        if (closing || !sessionAlive()) false else {
                            steamVrOwner = this
                            SteamVr.run(this, "start")
                        }
                    }
                    if (!started) {
                        if (!closing) leaveXr("SteamVR start failed", sessionAlive())
                        return@Thread
                    }
                    val watch = QuestSteamVrWatch(SystemClock.elapsedRealtime())
                    while (!closing) {
                        if (!sessionAlive()) {
                            leaveXr("Steam session ended", false)
                            break
                        }
                        val pausedBefore = guestPaused()
                        val status = SteamVr.status(this)
                        val paused = pausedBefore || guestPaused()
                        if (!paused) steamVrStatus = status
                        if (watch.stopped(SystemClock.elapsedRealtime(), status, paused)) {
                            leaveXr("SteamVR stopped or did not finish starting", true)
                            break
                        }
                        Thread.sleep(1000)
                    }
                } finally {
                    synchronized(steamVrLock) {
                        if (steamVrOwner === this) {
                            if (sessionAlive()) SteamVr.run(this, "stop")
                            steamVrOwner = null
                        }
                    }
                }
            }, "quest-steamvr-start").start()
        }
    }

    private fun guestPaused() = SessionState.suspending || SessionState.suspended || SessionState.resuming

    private fun sessionAlive() = SessionState.running && !SessionState.stopRequested &&
        sessionId != null && SessionState.sessionId == sessionId

    private fun leaveXr(reason: String, failed: Boolean) {
        Log.w("DroidDeckXR", reason)
        closing = true
        runOnUiThread {
            if (failed) Toast.makeText(this, R.string.cardboard_steamvr_failed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    fun onXrFrame(frameTimeNanos: Long) {
        WaylandCompositor.nativeVsync(frameTimeNanos)
    }

    fun onXrStatus(): Int = steamVrStatus.ordinal

    fun onXrHostBuffers(state: java.nio.ByteBuffer, control: java.nio.ByteBuffer) {
        runOnUiThread { if (!closing) XrPanels.attach(this, state, control) }
    }

    fun onXrHostFrame() = XrPanels.frame()

    override val context: android.content.Context get() = this
    override fun createLayer(width: Int, height: Int) = nativeCreateLayer(width, height)
    override fun layerSurface(id: Int) = nativeLayerSurface(id)
    override fun destroyLayer(id: Int) = nativeDestroyLayer(id)
    override fun setOrbImage(image: android.graphics.Bitmap) = nativeSetOrbImage(image)
    override fun leave() {
        closing = true
        finish()
    }

    private external fun nativeCreateLayer(width: Int, height: Int): Int
    private external fun nativeLayerSurface(id: Int): Surface?
    private external fun nativeDestroyLayer(id: Int)
    private external fun nativeSetOrbImage(image: android.graphics.Bitmap)

    override fun onDestroy() {
        closing = true
        XrPanels.detach()
        SessionService.setXrActivityVisible(this, false)
        super.onDestroy()
    }

    override fun onStop() {
        SessionService.setXrActivityVisible(this, false)
        super.onStop()
    }

    companion object {
        private val steamVrLock = Any()
        private var steamVrOwner: QuestXrActivity? = null
    }
}
