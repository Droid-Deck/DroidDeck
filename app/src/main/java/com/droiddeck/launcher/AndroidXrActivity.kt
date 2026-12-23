package com.droiddeck.launcher

import android.app.NativeActivity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import android.view.KeyEvent
import android.view.Surface
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.droiddeck.launcher.input.XrGamepadInput
import com.droiddeck.launcher.input.JoyCon
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.session.SessionFiles
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor
import com.droiddeck.launcher.xr.SteamVrHandVisuals
import com.droiddeck.launcher.xr.AuraXrSettings
import com.droiddeck.launcher.xr.AuraXrMenuPresentation
import com.droiddeck.launcher.xr.XrPlatform
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

open class AndroidXrActivity : NativeActivity() {
    private lateinit var gamepad: XrGamepadInput
    private var steamVrStarted = false
    @Volatile private var launchRequestedAtNs = 0L
    @Volatile private var closing = false
    @Volatile private var xrVisible = false
    @Volatile private var steamVrStatus = SteamVr.Status.UNAVAILABLE
    private var sessionId: String? = null
    private val menuRequested = AtomicBoolean()
    @Volatile private var menuAvailable = false
    private val menuLock = Any()
    @Volatile private var menuPresentation: AuraXrMenuPresentation? = null
    @Volatile private var menuRevision = 0
    private var menuPending = false
    private var unregisterBack: (() -> Unit)? = null
    private val auraMenu: Boolean get() = this is AuraXrActivity && XrPlatform.isAuraPuck()
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val requestedAtNs = SteamVr.xrRequestTime(intent)
        if (requestedAtNs > launchRequestedAtNs) {
            setIntent(intent)
            launchRequestedAtNs = requestedAtNs
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        launchRequestedAtNs = SteamVr.xrRequestTime(intent)
        applyAndroidXrDefaults(intent)
        gamepad = XrGamepadInput(this, inputPolicy = intent.getStringExtra("xr_input")) { SessionState.padBridge }
        sessionId = SessionState.sessionId
        publishVisibility(true)
        super.onCreate(savedInstanceState)
        if (auraMenu) auraActivity = WeakReference(this)
        if (auraMenu && Build.VERSION.SDK_INT >= 33) {
            val callback = OnBackInvokedCallback { if (!onXrBack()) finish() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            unregisterBack = { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback) }
        }
    }

    override fun onResume() {
        super.onResume()
        gamepad.resume()
    }

    override fun onPause() {
        onXrMenuClosed()
        gamepad.pause()
        super.onPause()
    }

    fun onXrInputFocus(focused: Boolean) = gamepad.focus(focused)
    fun onXrGamepadMenu(): Int = gamepad.menuSequence
    fun onXrJoyConState(): IntArray? = gamepad.nativeJoyConState()
    fun onXrViewZoom(): Float = AuraXrSettings.read(this).viewZoomPercent / 100f

    fun onXrBack(canceled: Boolean = false): Boolean {
        if (canceled) return true
        if (!auraMenu || !menuAvailable || closing || !sessionAlive()) return false
        runOnUiThread {
            if (closing || isFinishing || isDestroyed || !sessionAlive()) return@runOnUiThread
            if (!menuAvailable) { finish(); return@runOnUiThread }
            synchronized(menuLock) {
                val presentation = menuPresentation
                if (presentation?.detached == true) return@runOnUiThread
                if (menuRequested.get()) {
                    if (presentation != null) presentation.back() else onXrMenuClosed()
                } else {
                    gamepad.setMenuOpen(true)
                    menuRequested.set(true)
                }
            }
        }
        return true
    }

    fun onXrMenuSupported(): Boolean = auraMenu
    fun onXrMenuAvailable(available: Boolean) { menuAvailable = available }
    fun onXrMenuRequested(): Boolean = auraMenu && menuRequested.get() && !closing && sessionAlive()

    fun onXrMenuSurface(surface: Surface?, width: Int, height: Int, timeoutMs: Int = 0): Boolean {
        if (surface == null) {
            val previous = synchronized(menuLock) {
                menuRevision++
                menuPending = false
                menuPresentation
            } ?: return true
            if (!previous.detachSurface(timeoutMs.toLong())) return false
            synchronized(menuLock) {
                if (menuPresentation === previous) menuPresentation = null
            }
            runOnUiThread { previous.close() }
            return true
        }
        if (!onXrMenuRequested()) return false
        val revision = synchronized(menuLock) {
            menuPresentation?.let { return !it.detached && it.frameReady }
            if (menuPending) return false
            menuPending = true
            menuRevision
        }
        runOnUiThread {
            synchronized(menuLock) {
                if (revision != menuRevision || !onXrMenuRequested()) return@synchronized
                // OpenXR retries an absent host until the first-frame timeout.
                menuPresentation = runCatching {
                    SessionActivity.openAuraMenu(this, surface, width, height) {
                        if (revision == menuRevision) onXrMenuClosed()
                    }
                }.getOrElse {
                    Log.e("DroidDeckXR", "Could not open the immersive menu", it)
                    menuAvailable = false
                    onXrMenuClosed()
                    null
                }
                menuPending = false
            }
        }
        return false
    }

    fun onXrMenuClosed() {
        synchronized(menuLock) {
            menuRequested.set(false)
            gamepad.setMenuOpen(false)
            onXrMenuSurface(null, 0, 0)
        }
    }

    fun onXrMenuPointer(action: Int, x: Float, y: Float) {
        val target = menuPresentation ?: return
        runOnUiThread {
            if (menuPresentation === target && menuRequested.get()) target.dispatchPointer(action, x, y)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!onXrBack()) super.onBackPressed()
    }

    fun onXrGamepadKey(device: Int, source: Int, action: Int, code: Int, scan: Int,
                       repeat: Int, meta: Int, flags: Int, downTime: Long, eventTime: Long): Boolean {
        val event = KeyEvent(downTime, eventTime, action, code, repeat, meta, device, scan, flags, source)
        if (!menuRequested.get()) return gamepad.key(event)
        gamepad.key(event)
        if (code == KeyEvent.KEYCODE_BACK && JoyCon.side(event.device) < 0) return false
        val key = JoyCon.normalize(event)
        val trigger = JoyCon.vrButton(gamepad.hybridSide(event.device), scan) == JoyCon.VR_TRIGGER
        val target = menuPresentation
        if (!trigger && target != null) runOnUiThread {
            if (menuPresentation === target && menuRequested.get()) target.dispatchKey(key)
        }
        return true
    }

    fun onXrGamepadMotion(device: Int, source: Int, action: Int, downTime: Long,
                          eventTime: Long, axes: FloatArray): Boolean {
        val event = XrGamepadInput.nativeMotionEvent(device, source, action, downTime, eventTime, axes) ?: return false
        val handled = gamepad.motion(event)
        val target = menuPresentation
        if (menuRequested.get() && target != null) {
            runOnUiThread {
                try {
                    if (menuPresentation === target && menuRequested.get()) target.dispatchMotion(event)
                } finally { event.recycle() }
            }
            return true
        }
        event.recycle()
        return handled
    }

    fun onXrActive(active: Boolean) {
        xrVisible = active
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
        publishVisibility(active)
        if (active) startSteamVr()
    }

    private fun startSteamVr(retry: Boolean = false) {
        if (!steamVrStarted || retry) {
            steamVrStarted = true
            Thread({
                var requestedAtNs = launchRequestedAtNs
                val owner = java.util.UUID.randomUUID().toString()
                var cleanup = false
                var stopped = false
                try {
                    if (!SessionFiles.xrGuestReady(this)) {
                        if (!closing) leaveXr(getString(R.string.session_graphics_runtime_failed), sessionAlive())
                        return@Thread
                    }
                    synchronized(steamVrLock) {
                        if (closing || !sessionAlive()) return@Thread
                        SteamVr.recoverAndroidXrStops(applicationContext)
                    }
                    val result = SteamVr.awaitXrStart {
                        synchronized(steamVrLock) {
                            if (closing || !sessionAlive()) return@Thread
                            requestedAtNs = launchRequestedAtNs
                            SteamVr.startAndroidXr(this, owner, requestedAtNs)
                        }
                    }
                    cleanup = result.needsCleanup
                    if (result != SteamVr.XrStart.STARTED) {
                        val reason = if (result == SteamVr.XrStart.BUSY) getString(R.string.glasses_phone_stop_steamvr)
                            else "SteamVR start failed"
                        runOnUiThread {
                            if (closing || isFinishing || isDestroyed) return@runOnUiThread
                            if (sessionAlive() && result.canRetryNewerStart(requestedAtNs, launchRequestedAtNs))
                                startSteamVr(retry = true)
                            else leaveXr(reason, sessionAlive())
                        }
                        return@Thread
                    }
                    val watch = XrSteamVrWatch(SystemClock.elapsedRealtime())
                    while (!closing) {
                        if (!sessionAlive()) {
                            leaveXr("Steam session ended", false)
                            break
                        }
                        val pausedBefore = pollingPaused()
                        val status = if (pausedBefore) SteamVr.Status.UNAVAILABLE else SteamVr.status(this)
                        val paused = pausedBefore || pollingPaused()
                        if (!paused && status != SteamVr.Status.UNAVAILABLE) steamVrStatus = status
                        if (watch.stopped(SystemClock.elapsedRealtime(), status, paused)) {
                            stopped = true
                            break
                        }
                        Thread.sleep(if (paused) 500L else 1000L)
                    }
                } finally {
                    if (cleanup) synchronized(steamVrLock) {
                        SteamVr.stopAndroidXr(applicationContext, owner, sessionId) { confirmed ->
                            if (stopped) runOnUiThread {
                                if (closing || isFinishing || isDestroyed) return@runOnUiThread
                                val alive = sessionAlive()
                                if (XrSteamVrWatch.restartAfterStop(requestedAtNs, launchRequestedAtNs, confirmed, alive)) {
                                    steamVrStatus = SteamVr.Status.UNAVAILABLE
                                    startSteamVr(retry = true)
                                } else leaveXr("SteamVR stopped or did not finish starting", alive)
                            }
                        }
                    }
                }
            }, "xr-steamvr-start").start()
        }
    }

    private fun publishVisibility(visible: Boolean) {
        xrVisibility.update(this, visible && !closing) { anyVisible ->
            SessionService.setXrActivityVisible(this, anyVisible)
        }
    }

    private fun pollingPaused() = !xrVisible || SessionState.suspending || SessionState.suspended || SessionState.resuming

    private fun sessionAlive() = SessionState.running && !SessionState.stopRequested &&
        sessionId != null && SessionState.sessionId == sessionId

    private fun leaveXr(reason: String, failed: Boolean) {
        Log.w("DroidDeckXR", reason)
        closing = true
        runOnUiThread {
            if (failed) Toast.makeText(this, getString(R.string.cardboard_steamvr_failed) + "\n" + reason, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    fun onXrError(reason: String) {
        leaveXr(reason, true)
    }

    fun onXrFrame(frameTimeNanos: Long) {
        WaylandCompositor.nativeVsync(frameTimeNanos)
    }

    fun onXrStatus(): Int = steamVrStatus.ordinal

    fun onXrHandModel(hand: Int): ByteArray? = runCatching {
        SteamVrHandVisuals.model(SessionPrefs.activeSteamRoot(this), hand != 0)
    }.onFailure { Log.w("DroidDeckXR", "SteamVR reference hand model unavailable", it) }.getOrNull()

    fun onXrShowHands(): Boolean = SteamVrHandVisuals.visible(
        File(filesDir, ".wayland-rt/droiddeck-steamvr/scene-focus.json"))

    override fun onDestroy() {
        closing = true
        onXrMenuClosed()
        if (auraActivity.get() === this) auraActivity.clear()
        unregisterBack?.invoke()
        unregisterBack = null
        gamepad.close()
        publishVisibility(false)
        super.onDestroy()
    }

    override fun onStop() {
        publishVisibility(false)
        super.onStop()
    }

    companion object {
        private var auraActivity = WeakReference<AndroidXrActivity>(null)

        internal fun stopAuraSession(sessionId: String?) {
            val activity = auraActivity.get() ?: return
            if (!activity.auraMenu || sessionId == null || activity.sessionId != sessionId) return
            activity.leaveXr("SteamVR stopped from DroidDeck menu", false)
        }

        fun launchIntent(context: Context): Intent = if (XrPlatform.isAuraPuck())
            Intent(context, AuraXrActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        else Intent(context, AndroidXrActivity::class.java)

        private val xrVisibility = com.droiddeck.xr.XrActivityVisibility()
        private val steamVrLock = Any()
    }
}

internal fun applyAndroidXrDefaults(intent: Intent) {
    if (!intent.hasExtra("xr_input")) intent.putExtra("xr_input", "auto")
}
