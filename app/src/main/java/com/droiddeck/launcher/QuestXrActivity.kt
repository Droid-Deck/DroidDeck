package com.droiddeck.launcher

import android.app.NativeActivity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.widget.Toast
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.session.QuestSteamVrLaunch as QuestMailbox
import com.droiddeck.launcher.session.SessionFiles
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.xr.XrLayerSource
import com.droiddeck.launcher.session.xr.XrPanels
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.util.UUID

class QuestXrActivity : NativeActivity(), XrLayerSource {
    private var steamVrStarted = false
    private val handoffLock = Any()
    @Volatile private var launchRequestedAtNs = 0L
    @Volatile private var closing = false
    @Volatile private var steamVrStatus = SteamVr.Status.UNAVAILABLE
    private var sessionId: String? = null
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val requestedAtNs = SteamVr.xrRequestTime(intent)
        if (closing) {
            QuestMailbox.receiverChecked(requestedAtNs, ready = false)
            return
        }
        if (requestedAtNs > launchRequestedAtNs) {
            setIntent(intent)
            launchRequestedAtNs = requestedAtNs
        } else if (requestedAtNs < launchRequestedAtNs && QuestMailbox.receiverChecked(requestedAtNs, ready = false)) {
            Toast.makeText(this, R.string.steamvr_start_interrupted, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        launchRequestedAtNs = SteamVr.xrRequestTime(intent)
        // NativeActivity opens the library itself, but the layer host's JNI methods resolve only
        // through a System.loadLibrary.
        System.loadLibrary("droiddeckxr")
        sessionId = SessionState.sessionId
        closing = !SteamVr.xrAgentReady(this)
        if (closing) QuestMailbox.receiverChecked(launchRequestedAtNs, ready = false)
        if (!closing) SessionService.setXrActivityVisible(this, true)
        super.onCreate(savedInstanceState)
        if (closing) finish()
    }

    fun onXrActive(active: Boolean) {
        if (active && closing) return
        XrPanels.setDrawing(active)
        if (active) {
            check(CompositorHost.isStarted) { "DroidDeck compositor is not running" }
            SessionService.resume(this)
            WaylandCompositor.nativeSetCardboard(false, 1, 0.064f, 3f, 4f, 0f, 0f, 90f, 0f, 0f, false, 0f)
            WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
            WaylandCompositor.nativeSetZeroCopy(false)
            CompositorHost.attachXr()
            WaylandCompositor.nativeVsync(System.nanoTime())
            check(WaylandCompositor.nativeWaitSurface(3000)) { "XR frame GPU handshake timed out" }
        }
        SessionService.setXrActivityVisible(this, active)
        if (active) startSteamVr()
    }

    private fun startSteamVr(retry: Boolean = false) {
        if (!steamVrStarted || retry) {
            steamVrStarted = true
            val owner = UUID.randomUUID().toString()
            Thread({
                val launch = QuestSteamVrLaunch()
                try {
                    val staged = runCatching { SessionFiles.xrGuestReady(this, requireClockReaders = false) }.getOrDefault(false)
                    if (!staged) {
                        val offered = QuestMailbox.receiverChecked(launchRequestedAtNs, ready = false, restartable = true)
                        if (!closing) leaveXr("SteamVR guest scripts were not updated", !offered && sessionAlive())
                        return@Thread
                    }
                    var watch = XrSteamVrWatch(SystemClock.elapsedRealtime())
                    while (!closing) {
                        if (!sessionAlive()) {
                            leaveXr("Steam session ended", false)
                            break
                        }
                        if (launchRequestedAtNs > launch.attemptedNs) {
                            val result = launch.publish({ launchRequestedAtNs }) { requestedAtNs ->
                                synchronized(steamVrLock) {
                                    val ready = synchronized(handoffLock) {
                                        !closing && sessionAlive() && QuestMailbox.prepareGuest(requestedAtNs)
                                    }
                                    QuestMailbox.dispatchGuest(requestedAtNs, ready) {
                                        SteamVr.startQuest(this, owner, requestedAtNs)
                                    }
                                }
                            }
                            if (result == SteamVr.XrStart.LOCK_TIMEOUT) {
                                QuestMailbox.guestResult(launch.attemptedNs, SteamVr.XrStart.REJECTED)
                            }
                            if (!launch.shouldWatch(result)) {
                                runOnUiThread {
                                    if (closing || isFinishing || isDestroyed) return@runOnUiThread
                                    if (sessionAlive() && result.canRetryNewerStart(launch.attemptedNs, launchRequestedAtNs))
                                        startSteamVr(retry = true)
                                    else leaveXr("SteamVR start failed", sessionAlive())
                                }
                                break
                            }
                            if (result != SteamVr.XrStart.STARTED)
                                Log.w("DroidDeckXR", "Quest repeat Start returned $result; checking the existing runtime")
                            watch = XrSteamVrWatch(SystemClock.elapsedRealtime())
                            continue
                        }
                        val pausedBefore = guestPaused()
                        val status = SteamVr.status(this)
                        val paused = pausedBefore || guestPaused()
                        if (!paused && status != SteamVr.Status.UNAVAILABLE) steamVrStatus = status
                        launch.runningRequest(status, paused)?.let(QuestMailbox::runtimeRunning)
                        if (launchRequestedAtNs > launch.attemptedNs) continue
                        if (watch.stopped(SystemClock.elapsedRealtime(), status, paused)) {
                            leaveXr("SteamVR stopped or did not finish starting", true)
                            break
                        }
                        Thread.sleep(1000)
                    }
                } finally {
                    launch.takeUnconfirmed()?.let { QuestMailbox.guestResult(it, SteamVr.XrStart.FAILED) }
                    if (launch.needsCleanup) synchronized(steamVrLock) {
                        SteamVr.stopQuest(applicationContext, owner, sessionId)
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
        // Do not wait for the guest RPC on the UI thread.
        synchronized(handoffLock) {
            closing = true
            if (!isChangingConfigurations) QuestMailbox.receiverChecked(launchRequestedAtNs, ready = false)
        }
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
    }
}
