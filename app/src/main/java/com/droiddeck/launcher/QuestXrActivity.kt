package com.droiddeck.launcher

import android.app.NativeActivity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor

open class QuestXrActivity : NativeActivity() {
    protected open val keepDesktopPanel = false
    protected open val removeTaskOnFinish = false
    private var steamVrStarted = false
    @Volatile private var closing = false
    @Volatile private var xrExitRequested = false
    @Volatile private var xrShutdownComplete = false
    private var destroying = false
    private var finishIssued = false
    private var removeTaskRequested = false
    @Volatile private var steamVrStatus = SteamVr.Status.UNAVAILABLE
    private var sessionId: String? = null
    private var xrOwner = 0L
    private var runtimeAttempt = 0L
    private val preparation by lazy { com.droiddeck.launcher.session.XrPreparation(this) }
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        com.droiddeck.launcher.core.AppLanguage.applyTo(this, newBase)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        sessionId = SessionState.sessionId
        xrOwner = SessionService.registerXrActivity()
        runtimeAttempt = com.droiddeck.launcher.session.OpenXrRuntime.sessionStarting()
        com.droiddeck.launcher.session.XrControllerModels.begin(this, runtimeAttempt)
        reportVisible(true)
        super.onCreate(savedInstanceState)
    }

    open fun onXrActive(active: Boolean) {
        if (active) {
            com.droiddeck.launcher.session.OpenXrRuntime.sessionReady(runtimeAttempt)
            check(CompositorHost.isStarted) { "DroidDeck compositor is not running" }
            if (!keepDesktopPanel) {
                SessionService.resume(this)
                WaylandCompositor.nativeSetCardboard(false, 1, 0.064f, 3f, 4f, 0f, 0f, 90f, 0f, 0f, false, 0f)
                WaylandCompositor.nativeSetFrameGenArmed(false, 0, 0)
                WaylandCompositor.nativeSetZeroCopy(false)
            }
            CompositorHost.attachXr(keepDesktopPanel)
            if (!keepDesktopPanel) {
                WaylandCompositor.nativeVsync(System.nanoTime())
                check(WaylandCompositor.nativeWaitSurface(3000)) { "Desktop surface handoff timed out" }
            }
        }
        reportVisible(active)
        if (active) startSteamVr()
    }

    protected open fun startSteamVr() {
        if (!steamVrStarted) {
            steamVrStarted = true
            Thread({
                try {
                    if (!com.droiddeck.launcher.session.SteamVrSession.prepare(this) { !closing && sessionAlive() }) {
                        if (!closing && sessionAlive()) leaveXr("SteamVR preparation failed", true)
                        return@Thread
                    }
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
            }, "xr-steamvr-start").start()
        }
    }

    private fun guestPaused() = SessionState.suspending || SessionState.suspended || SessionState.resuming

    private fun sessionAlive() = SessionState.running && !SessionState.stopRequested &&
        sessionId != null && SessionState.sessionId == sessionId

    private fun leaveXr(reason: String, failed: Boolean) {
        Log.w("DroidDeckXR", reason)
        if (failed) com.droiddeck.launcher.session.OpenXrRuntime.sessionFailed(runtimeAttempt, reason)
        closing = true
        runOnUiThread {
            if (failed) Toast.makeText(this, R.string.cardboard_steamvr_failed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    fun onXrFrame(frameTimeNanos: Long) {
        CompositorHost.xrVsync(frameTimeNanos, keepDesktopPanel)
    }

    fun onXrControllers(left: Int, right: Int, leftNative: String, rightNative: String) =
        com.droiddeck.launcher.session.XrControllerModels.controllers(this, runtimeAttempt, left, right, leftNative, rightNative)

    open fun onXrStatus(): Int = steamVrStatus.ordinal

    fun onXrPreparation(): android.graphics.Bitmap? =
        if (closing || !sessionAlive() || onXrStatus() == SteamVr.Status.RUNNING.ordinal) null else preparation.bitmap()

    fun onXrFailure(error: String) =
        com.droiddeck.launcher.session.OpenXrRuntime.sessionFailed(runtimeAttempt, error)

    final override fun finish() = requestXrExit(false)

    final override fun finishAndRemoveTask() = requestXrExit(true)

    private fun requestXrExit(removeTask: Boolean) {
        closing = true
        runOnUiThread {
            removeTaskRequested = removeTaskRequested || removeTask
            if (!destroying) {
                xrExitRequested = true
                if (xrShutdownComplete) finishActivity()
            }
        }
    }

    fun onXrExitRequested(): Boolean = xrExitRequested

    fun onXrShutdownComplete() {
        closing = true
        runOnUiThread {
            xrShutdownComplete = true
            finishActivity()
        }
    }

    private fun finishActivity() {
        if (destroying || finishIssued) return
        finishIssued = true
        if (removeTaskOnFinish || removeTaskRequested) super.finishAndRemoveTask() else super.finish()
    }

    private fun reportVisible(visible: Boolean) {
        SessionService.setXrActivityVisible(this, visible, sessionId, xrOwner)
        Log.i("DroidDeckXR", "activity=${javaClass.simpleName} task=$taskId owner=$xrOwner visible=$visible")
    }

    override fun onDestroy() {
        destroying = true
        closing = true
        com.droiddeck.launcher.session.XrControllerModels.end(runtimeAttempt)
        com.droiddeck.launcher.session.OpenXrRuntime.sessionEnded(runtimeAttempt)
        reportVisible(false)
        super.onDestroy()
    }

    override fun onStop() {
        reportVisible(false)
        super.onStop()
    }

    companion object {
        private val steamVrLock = Any()
        private var steamVrOwner: QuestXrActivity? = null
    }
}
