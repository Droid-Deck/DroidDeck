package com.droiddeck.launcher.wayland

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.view.Surface
import com.droiddeck.launcher.core.FileUtils
import java.io.File

/**
 * The bottom-screen desktop's compositor. The compositor's native state is one per process, so the
 * desktop gets a process of its own while the session's compositor keeps the top screen.
 */
class BottomDesktopCompositorService : Service() {
    private var client: Messenger? = null
    /** Echoed in every reply, so the session process can tell replies to an earlier attach apart. */
    @Volatile private var attachTag = 0
    @Volatile private var attachSeq = 0
    @Volatile private var destroyed = false
    private val pending = PendingBottomAttach()
    private var turnipPackFailed = false
    private var outputWidth = 0
    private var outputHeight = 0

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_ATTACH -> {
                    pending.clear()
                    attach(msg, ++attachSeq)
                }
                MSG_DETACH -> {
                    pending.clear()
                    attachSeq++
                    CompositorHost.detach(null)
                }
                MSG_RESIZE -> resize(msg.arg1, msg.arg2)
                MSG_TOUCH -> WaylandCompositor.nativeSendTouch(msg.arg1 and 0xff, msg.arg1 shr 8,
                    msg.arg2 ushr 16, msg.arg2 and 0xffff)
                MSG_KEY -> WaylandCompositor.nativeSendKeyOrdered(msg.arg1, msg.arg2)
                MSG_POINTER -> WaylandCompositor.nativeSendPointer(1, msg.arg1, msg.arg2)
                MSG_SCENE -> WaylandCompositor.nativeSendSceneInput(msg.arg1, msg.arg2, msg.peekData()?.getInt(KEY_B) ?: 0)
                MSG_CURSOR -> if (CompositorHost.isStarted) WaylandCompositor.nativeSetCursorComposite(msg.arg1 != 0)
                MSG_NEW_GUEST -> WaylandCompositor.nativeResetFirstFrame()
                MSG_TEXT -> msg.data?.getString(KEY_TEXT)?.let { WaylandCompositor.textInputCommit(it) }
                MSG_STOP -> {
                    destroyed = true
                    pending.clear()
                    attachSeq++
                    Log.i(TAG, "bottom-screen desktop closed; ending its compositor process")
                    // A producer that dies still connected keeps the panel's surface from taking another one.
                    CompositorHost.detach(null)
                    postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        destroyed = true
        attachSeq++
        // The session process went away without saying so; nothing is left to draw for.
        android.os.Process.killProcess(android.os.Process.myPid())
        return false
    }

    override fun onDestroy() {
        destroyed = true
        attachSeq++
        super.onDestroy()
    }

    private fun attach(msg: Message, seq: Int, awaitedTurnip: Boolean = false) {
        val surface = msg.obj as? Surface ?: return
        val data = msg.data ?: return
        client = msg.replyTo
        attachTag = msg.arg1
        val runtimeDir = File(data.getString(KEY_RUNTIME_DIR) ?: return).apply { mkdirs() }
        val width = data.getInt(KEY_WIDTH)
        val height = data.getInt(KEY_HEIGHT)
        data.getString(KEY_LOG)?.let { path ->
            WaylandCompositor.setSessionLogFile(File(path))
            runCatching { android.system.Os.setenv("DD_WAYLAND_LOG", path, true) }
                .onFailure { Log.w(TAG, "could not point the compositor's log at $path", it) }
        }
        if (!CompositorHost.isStarted) {
            FileUtils.copyAsset(this, "wayland/keymap.xkb", File(runtimeDir, "keymap.xkb"))
            WaylandCompositor.setFirstFrameListener { reply(MSG_FIRST_FRAME) }
            WaylandCompositor.nativeSetScaleMode(SCALE_FIT, ALIGN_CENTER)
        }
        val turnip = com.droiddeck.launcher.gpu.TurnipDriver(this)
        if (!CompositorHost.isStarted && !awaitedTurnip && !turnipPackFailed && turnip.needsTurnipPack()) {
            val retry = Message.obtain(msg)
            pending.set(retry.data)
            Thread({
                val ready = com.droiddeck.launcher.core.AddonPack.TURNIP.awaitNow(this) { !destroyed && attachSeq == seq }
                if (!ready && !destroyed && attachSeq == seq) {
                    Log.w(TAG, "Turnip pack unavailable before bottom desktop compositor start; falling back to system driver")
                }
                handler.post {
                    try {
                        if (!destroyed && attachSeq == seq) {
                            if (!ready) turnipPackFailed = true
                            pending.clear()
                            attach(retry, seq, awaitedTurnip = true)
                        }
                    } finally {
                        retry.recycle()
                    }
                }
            }, "turnip-pack-bottom").start()
            return
        }
        val driverId = if (CompositorHost.isStarted) null else turnip.install()
        val resized = CompositorHost.isStarted && (width != outputWidth || height != outputHeight)
        val started = CompositorHost.startOrAttach(
            this, surface, runtimeDir.path, driverId?.let { turnip.driverPath(it) }, driverId?.let { turnip.libraryName(it) },
            applicationInfo.nativeLibraryDir,
            width, height, data.getFloat(KEY_REFRESH, 60f), 0,
        )
        outputWidth = width
        outputHeight = height
        if (resized) WaylandCompositor.nativeResizeOutput(width, height)
        Log.i(TAG, (if (started) "compositor started" else "compositor attached") + " at ${width}x$height in ${runtimeDir.path}")
        reply(MSG_ATTACHED)
    }

    private fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (!CompositorHost.isStarted) {
            pending.resize(width, height)
            return
        }
        if (width == outputWidth && height == outputHeight) return
        outputWidth = width
        outputHeight = height
        WaylandCompositor.nativeResizeOutput(width, height)
    }

    private fun reply(what: Int) {
        val target = client ?: return
        runCatching { target.send(Message.obtain(null, what, attachTag, 0)) }
            .onFailure { Log.w(TAG, "the session process did not take message $what", it) }
    }

    companion object {
        private const val TAG = "BottomDesktopComp"
        const val MSG_ATTACH = 1
        const val MSG_DETACH = 2
        const val MSG_TOUCH = 3
        const val MSG_KEY = 4
        const val MSG_TEXT = 5
        const val MSG_STOP = 6
        const val MSG_NEW_GUEST = 7
        const val MSG_POINTER = 8
        const val MSG_SCENE = 9
        const val MSG_CURSOR = 10
        const val MSG_RESIZE = 11
        const val MSG_ATTACHED = 101
        const val MSG_FIRST_FRAME = 102
        const val KEY_RUNTIME_DIR = "runtimeDir"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_REFRESH = "refresh"
        const val KEY_LOG = "log"
        const val KEY_TEXT = "text"
        const val KEY_B = "b"
        private const val SCALE_FIT = 1
        private const val ALIGN_CENTER = 0
    }
}

internal class PendingBottomAttach {
    private var data: Bundle? = null

    fun set(bundle: Bundle) { data = bundle }
    fun clear() { data = null }

    fun resize(width: Int, height: Int) {
        data?.apply {
            putInt(BottomDesktopCompositorService.KEY_WIDTH, width)
            putInt(BottomDesktopCompositorService.KEY_HEIGHT, height)
        }
    }
}
