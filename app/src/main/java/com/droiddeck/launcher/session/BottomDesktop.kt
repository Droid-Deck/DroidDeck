package com.droiddeck.launcher.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.view.Surface
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.runtime.DesktopCatalog
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.wayland.BottomDesktopCompositorService as Comp
import java.io.File

/**
 * KDE Plasma on the bottom screen while the session keeps the top one: its own compositor process
 * ([Comp]) and a second guest started with the session's environment, like the bottom-screen terminal.
 */
object BottomDesktop {
    private const val TAG = "BottomDesktop"
    const val SCRIPT = "/usr/local/bin/droiddeck-bottom-desktop"
    private const val TARGET_SHORT_SIDE = 720f
    private val keyTokens = java.util.concurrent.atomic.AtomicInteger(1)

    private fun nextKeyToken(): Int {
        val token = keyTokens.getAndIncrement()
        if (token > 0) return token
        keyTokens.set(2)
        return 1
    }

    enum class State { OFF, STARTING, RUNNING, ENDED, FAILED }

    private class Launch(
        val guest: List<String>,
        val binds: List<String>,
        val sessionRoot: File,
        val hostEnvironment: Array<String>,
        val root: File,
        val sessionDir: File,
        val generation: Int,
        val installed: Boolean,
        val nativeUserland: Boolean,
        val sharedStorage: File?,
    )

    @Volatile private var launch: Launch? = null
    private val launchLock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()

    @Volatile var state = State.OFF
        private set
    private var onTextInput: ((Boolean) -> Unit)? = null
    private var imeWatcher: android.os.FileObserver? = null

    private var appContext: Context? = null
    private var service: Messenger? = null
    private var binding: ServiceConnection? = null
    private var pendingAttach: Message? = null
    /** The desktop guest's proot: -1 when there is none, 0 while it is being started. */
    @Volatile private var guestPid = -1

    /** The proot to freeze with the session when it pauses. */
    val suspendPid: Int get() = guestPid
    private var guestGeneration = 0
    var outputSize = 0 to 0
        private set
    private var attachedSurface: Surface? = null
    private var cursorShown = false
    /** The session generation whose launch the running compositor and guest belong to; -1 when none. */
    private var owner = -1

    private val replies = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.arg1 != owner) return
            when (msg.what) {
                Comp.MSG_ATTACHED -> {
                    service?.let { send(it, Message.obtain(null, Comp.MSG_CURSOR, if (cursorShown) 1 else 0, 0)) }
                    if (guestPid < 0 && state == State.STARTING) startGuest()
                }
                Comp.MSG_FIRST_FRAME -> if (state == State.STARTING) setState(State.RUNNING)
            }
        }
    })

    fun prepare(
        guest: List<String>,
        binds: List<String>,
        sessionRoot: File,
        hostEnvironment: Array<String>,
        root: File,
        sessionDir: File,
        generation: Int,
        nativeUserland: Boolean,
        sharedStorage: File?,
        stillCurrent: () -> Boolean,
    ) {
        val prepared = Launch(ArrayList(guest), ArrayList(binds), sessionRoot, hostEnvironment.copyOf(), root, sessionDir, generation,
            DesktopCatalog.desktopInstalled(root), nativeUserland, sharedStorage)
        synchronized(launchLock) { if (stillCurrent()) launch = prepared }
    }

    fun available(): Boolean =
        launch?.installed == true && SessionState.running && SessionState.mode != SessionService.MODE_DESKTOP

    fun outputSizeFor(width: Int, height: Int, fullResolution: Boolean = false): Pair<Int, Int> =
        desktopOutputSize(width, height, fullResolution, TARGET_SHORT_SIDE)

    fun addListener(listener: () -> Unit) { listeners.add(listener) }

    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    /** Called on the main thread when a text field in the desktop gains or loses focus (droiddeck-ime's report). */
    fun setTextInputListener(listener: ((Boolean) -> Unit)?) { onTextInput = listener }

    private fun watchIme(dir: File) {
        imeWatcher?.stopWatching()
        dir.deleteRecursively()
        dir.mkdirs()
        @Suppress("DEPRECATION")
        imeWatcher = object : android.os.FileObserver(dir.path, MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path != "ime.json") return
                val focused = runCatching { org.json.JSONObject(File(dir, path).readText()).optBoolean("textField") }
                    .getOrNull() ?: return
                main.post { if (imeWatcher === this) onTextInput?.invoke(focused) }
            }
        }.also { it.startWatching() }
    }

    private fun setState(next: State) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { setState(next) }; return }
        if (state == next) return
        Log.i(TAG, "state $state -> $next")
        state = next
        listeners.toList().forEach { it() }
    }

    fun attach(context: Context, surface: Surface, width: Int, height: Int, refreshHz: Float) {
        val current = launch
        if (current == null || !SessionState.running) {
            setState(State.FAILED)
            return
        }
        if (owner != -1 && owner != current.generation) stop(context, owner)
        appContext = context.applicationContext
        owner = current.generation
        outputSize = width to height
        attachedSurface = surface
        val dir = File(current.sessionDir, "bottom-desktop").apply { mkdirs() }
        val msg = Message.obtain(null, Comp.MSG_ATTACH).apply {
            arg1 = owner
            obj = surface
            replyTo = replies
            data = Bundle().apply {
                putString(Comp.KEY_RUNTIME_DIR, runtimeDir(context).path)
                putInt(Comp.KEY_WIDTH, width)
                putInt(Comp.KEY_HEIGHT, height)
                putFloat(Comp.KEY_REFRESH, refreshHz)
                putString(Comp.KEY_LOG, File(dir, "wayland.log").path)
            }
        }
        if (state == State.OFF || state == State.ENDED || state == State.FAILED) setState(State.STARTING)
        val target = service
        if (target != null) send(target, msg) else {
            pendingAttach = msg
            bind(context.applicationContext)
        }
    }

    fun resize(surface: Surface, width: Int, height: Int) {
        if (surface !== attachedSurface || width <= 0 || height <= 0 || outputSize == (width to height)) return
        outputSize = width to height
        pendingAttach?.data?.apply {
            putInt(Comp.KEY_WIDTH, width)
            putInt(Comp.KEY_HEIGHT, height)
        }
        service?.let { send(it, Message.obtain(null, Comp.MSG_RESIZE, width, height)) }
    }

    fun detach(surface: Surface? = null) {
        if (surface != null && attachedSurface != null && surface !== attachedSurface) return
        attachedSurface = null
        pendingAttach = null
        service?.let { send(it, Message.obtain(null, Comp.MSG_DETACH)) }
    }

    fun sendTouch(action: Int, pointerId: Int, x: Int, y: Int) {
        val target = service ?: return
        send(target, Message.obtain(null, Comp.MSG_TOUCH, (pointerId shl 8) or (action and 0xff),
            (x.coerceIn(0, 0xffff) shl 16) or y.coerceIn(0, 0xffff)))
    }

    fun sendPointer(x: Int, y: Int) {
        val target = service ?: return
        send(target, Message.obtain(null, Comp.MSG_POINTER, x, y))
    }

    /** Button, wheel and finger-scroll input, using the `WaylandCompositor.SCENE_*` types `nativeSendSceneInput` takes. */
    fun sendScene(type: Int, a: Int, b: Int = 0) {
        val target = service ?: return
        send(target, Message.obtain(null, Comp.MSG_SCENE, type, a).apply {
            if (b != 0) data = Bundle().apply { putInt(Comp.KEY_B, b) }
        })
    }

    fun showCursor(on: Boolean) {
        cursorShown = on
        service?.let { send(it, Message.obtain(null, Comp.MSG_CURSOR, if (on) 1 else 0, 0)) }
    }

    /** False when the next attach starts a new compositor process, which needs a surface no earlier one used. */
    val connected: Boolean get() = service != null

    fun sendKey(evdev: Int, down: Boolean, recipient: Int = -1, targetEpoch: Int = -1, keyToken: Int = 0,
                hardware: Boolean = false) {
        val target = service ?: return
        val msg = Message.obtain(null, Comp.MSG_KEY, evdev, if (down) 1 else 0)
        if (recipient >= 0 || targetEpoch >= 0 || keyToken > 0 || hardware) {
            msg.data = Bundle().apply {
                if (recipient >= 0) putInt(Comp.KEY_GENERATION, recipient)
                if (targetEpoch >= 0) putInt(Comp.KEY_TARGET_EPOCH, targetEpoch)
                if (keyToken > 0) putInt(Comp.KEY_TOKEN, keyToken)
                if (hardware) putBoolean(Comp.KEY_HARDWARE, true)
            }
        }
        send(target, msg)
    }

    /** Bottom compositor's current text-input recipient generation, published by its native side. */
    fun textInputGeneration(context: Context): Int? =
        runCatching { File(runtimeDir(context), "text-input-generation").readText().trim().toInt() }.getOrNull()

    /** Whether a text-input-v3 client in the bottom compositor currently accepts committed text. */
    fun textInputActive(context: Context): Boolean =
        runCatching { File(runtimeDir(context), "text-input-active").readText().trim() == "1" }.getOrDefault(false)

    /** Bottom compositor's live raw-key target epoch, so controls keep the sender's target. */
    fun textInputTargetEpoch(context: Context): Int? =
        runCatching { File(runtimeDir(context), "text-input-generation.target").readText().trim().toInt() }.getOrNull()

    data class TextInputState(val generation: Int, val epoch: Int, val live: Boolean)

    /** Atomic generation/epoch/liveness snapshot so a sender never tags half a recipient decision. */
    fun textInputState(context: Context): TextInputState? {
        val parts = runCatching {
            File(runtimeDir(context), "text-input-generation.state").readText().trim().split(Regex("\\s+"))
        }.getOrNull() ?: return null
        if (parts.size != 3) return null
        val generation = parts[0].toIntOrNull() ?: return null
        val epoch = parts[1].toIntOrNull() ?: return null
        val live = parts[2] == "1"
        return TextInputState(generation, epoch, live)
    }

    fun sendText(text: String, recipient: Int = -1, targetEpoch: Int = -1, hardware: Boolean = false,
                 batch: Int = 0) {
        val target = service ?: return
        val controls = text.isNotEmpty() &&
            text.all { it == '\r' || it == '\n' || it == '\b' || it == '\u007f' || it == '\t' }
        val softwareControls = controls && !hardware
        if (controls && hardware) {
            val tagged = recipient >= 0 && targetEpoch >= 0
            for (c in text) {
                val evdev = when (c) {
                    '\r', '\n' -> 28
                    '\b' -> 14
                    '\u007f' -> 111
                    else -> 15
                }
                val keyToken = if (tagged) nextKeyToken() else 0
                val gen = if (tagged) recipient else -1
                val epoch = if (tagged) targetEpoch else -1
                sendKey(evdev, true, gen, epoch, keyToken, true)
                sendKey(evdev, false, gen, epoch, keyToken, true)
            }
            return
        }
        send(target, Message.obtain(null, Comp.MSG_TEXT).apply {
            data = Bundle().apply {
                putString(Comp.KEY_TEXT, text)
                if (recipient >= 0) putInt(Comp.KEY_GENERATION, recipient)
                if (targetEpoch >= 0) putInt(Comp.KEY_TARGET_EPOCH, targetEpoch)
                if (hardware) putBoolean(Comp.KEY_HARDWARE, true)
                if (softwareControls) putBoolean(Comp.KEY_CONTROL_FALLBACK, true)
                putInt(Comp.KEY_BATCH, batch)
            }
        })
    }

    fun stop(context: Context, generation: Int? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { stop(context, generation) }; return }
        synchronized(launchLock) {
            if (generation != null && launch?.generation == generation) launch = null
        }
        // A newer session may already have prepared its launch; only the desktop the stopped session started goes.
        if (generation != null && owner != generation) return
        owner = -1
        val pid = guestPid
        guestPid = -1
        guestGeneration++
        if (pid > 1) SessionService.stopTerminalProcess(context, pid)
        service?.let { send(it, Message.obtain(null, Comp.MSG_STOP)) }
        binding?.let { runCatching { context.applicationContext.unbindService(it) } }
        binding = null
        service = null
        pendingAttach = null
        imeWatcher?.stopWatching()
        imeWatcher = null
        setState(State.OFF)
    }

    private fun bind(context: Context) {
        if (binding != null) return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binding !== this || binder == null) return
                val messenger = Messenger(binder)
                service = messenger
                pendingAttach?.let { send(messenger, it) }
                pendingAttach = null
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (binding !== this) return
                Log.w(TAG, "the desktop's compositor process died")
                service = null
                binding = null
                runCatching { context.unbindService(this) }
                val pid = guestPid
                guestPid = -1
                guestGeneration++
                if (pid > 1) SessionService.stopTerminalProcess(context, pid)
                imeWatcher?.stopWatching()
                imeWatcher = null
                owner = -1
                setState(State.FAILED)
            }
        }
        binding = connection
        val bound = runCatching {
            context.bindService(Intent(context, Comp::class.java), connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrDefault(false)
        if (!bound) {
            Log.e(TAG, "could not bind the desktop's compositor")
            binding = null
            setState(State.FAILED)
        }
    }

    private fun send(target: Messenger, msg: Message) {
        runCatching { target.send(msg) }.onFailure { Log.w(TAG, "compositor message ${msg.what} not delivered", it) }
    }

    private fun runtimeDir(context: Context) = File(context.filesDir, ".wayland-rt-bottom")

    private fun startGuest() {
        val context = appContext ?: return
        val current = launch
        if (current == null || !SessionState.running || current.generation != owner) {
            setState(State.FAILED)
            return
        }
        // A freeze collects its helpers once, when it begins; a guest started after that would run on unfrozen.
        if (SessionState.suspended || SessionState.suspending) {
            setState(State.OFF)
            return
        }
        val generation = ++guestGeneration
        guestPid = 0
        val (width, height) = outputSize
        service?.let { send(it, Message.obtain(null, Comp.MSG_NEW_GUEST)) }
        Thread({
            if (!DesktopCatalog.desktopInstalled(current.root)) {
                Log.e(TAG, "the desktop package is not installed")
                main.post { if (generation == guestGeneration) { guestPid = -1; setState(State.FAILED) } }
                return@Thread
            }
            val dir = File(current.sessionDir, "bottom-desktop").apply { mkdirs() }
            val runtime = runtimeDir(context).apply { mkdirs() }
            val imeDir = File(current.sessionRoot, "bottom-desktop-ime")
            main.post { if (generation == guestGeneration) watchIme(imeDir) }
            val binds = LinuxRuntime.binds(context, current.sessionRoot, runtime, current.sharedStorage, current.binds)
            val guest = ArrayList(current.guest).apply {
                add("DD_WIDTH=$width")
                add("DD_HEIGHT=$height")
                add("DD_DEBUG_DIR=" + dir.path)
                add("DD_TOP_SESSION=" + SessionState.mode)
                add("DD_IME_DIR=" + imeDir.path)
                add(SCRIPT)
            }
            val command = if (current.nativeUserland) {
                com.droiddeck.launcher.runtime.NativeGuest.command(current.root, guest.first(), guest.drop(1))
            } else {
                LinuxRuntime.commandWithBinds(context, current.root, binds, guest)
            }
            val environment = if (current.nativeUserland) {
                val lseEmu = current.guest.lastOrNull { it.startsWith("LSE_EMU=") }?.substringAfter('=')
                com.droiddeck.launcher.runtime.NativeGuest.sessionEnvironment(current.root, binds, guest.first(), SessionPrefs.guestHostname(context), lseEmu)
                    .map { (k, v) -> "$k=$v" }.toTypedArray()
            } else current.hostEnvironment
            val line = command.joinToString(" ") { it.replace("\\", "\\\\").replace(" ", "\\ ") }
            val pid = HostProcess.start(line, environment, current.root, { status ->
                main.post {
                    if (generation != guestGeneration) return@post
                    Log.i(TAG, "the desktop ended ($status)")
                    SessionService.terminalProcessExited(context, guestPid)
                    guestPid = -1
                    guestGeneration++
                    setState(if (state == State.RUNNING || status == 0) State.ENDED else State.FAILED)
                }
            }, null, File(dir, "proot.log"))
            main.post {
                if (generation != guestGeneration || launch !== current) {
                    if (pid > 1) SessionService.stopTerminalProcess(context, pid)
                    if (generation == guestGeneration) guestPid = -1
                    return@post
                }
                if (pid <= 1) {
                    guestPid = -1
                    Log.e(TAG, "the desktop's guest did not start")
                    setState(State.FAILED)
                    return@post
                }
                if (SessionState.suspended || SessionState.suspending) {
                    SessionService.stopTerminalProcess(context, pid)
                    guestPid = -1
                    guestGeneration++
                    setState(State.OFF)
                    return@post
                }
                guestPid = pid
                SessionService.registerTerminalProcess(context, pid)
                Log.i(TAG, "desktop guest pid $pid at ${width}x$height")
            }
        }, "bottom-desktop-start").start()
    }
}

internal fun desktopOutputSize(width: Int, height: Int, fullResolution: Boolean, targetShortSide: Float): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 0 to 0
    val scale = if (fullResolution) 1f else maxOf(1f, Math.round(minOf(width, height) / targetShortSide * 2f) / 2f)
    return ((width / scale).toInt() and 1.inv()) to ((height / scale).toInt() and 1.inv())
}
