package com.droiddeck.launcher.session.xr

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardHide
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentHost
import com.droiddeck.launcher.session.QuestExperimental
import com.droiddeck.launcher.ui.AgentPage
import com.droiddeck.launcher.ui.AgentPet
import com.droiddeck.launcher.ui.DroidDeckTheme
import com.droiddeck.launcher.ui.PcKeyboard
import com.droiddeck.launcher.ui.PetFigure
import com.droiddeck.launcher.ui.TypingRequest
import com.droiddeck.launcher.ui.petStateNow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.PI

/** The 2D session window, which hands its menu to the immersive view while that is open. */
internal interface XrMenuHost {
    @Composable
    fun XrMenuContent()
    fun xrSetMenuOpen(open: Boolean)
    fun xrMenuBack()
    /** A key of DroidDeck's PC keyboard, by Linux key code, to the game. */
    fun xrSendKey(code: Int, down: Boolean)
    /** Text from the laser keyboard to the game, as the Android keyboard sends it. */
    fun xrTypeText(text: String)
    fun xrTapKey(keyCode: Int)
    /** The immersive view opened or closed; Steam's screen, which SteamVR mirrors as its Steam window, sizes for it. */
    fun xrImmersiveChanged(active: Boolean)
}

/** What the immersive view's native loop offers: surface-backed layers it composites in front of the game. */
internal interface XrLayerSource {
    val context: Context
    fun createLayer(width: Int, height: Int): Int
    fun layerSurface(id: Int): Surface?
    fun destroyLayer(id: Int)
    fun setOrbImage(image: android.graphics.Bitmap)
    fun leave()
}

/**
 * DroidDeck's own windows inside the immersive Quest view: the session menu, opened by holding the
 * controllers together, and the agent pet with its chat. Quest only. [frame] runs on the XR thread
 * each frame; the rest runs on the main thread.
 */
internal object XrPanels {
    private const val TAG = "XrPanels"
    private const val OPEN_MS = 350f
    private const val CLOSE_MS = 250f
    private const val BURST_MS = 400f

    /** The immersive view is up, so the menu and pet belong in it. Always false off Quest. */
    @Volatile
    var immersiveActive = false

    /** Counts attachments, so work posted from one immersive view is dropped once a later one, or none, is up. */
    @Volatile
    private var attachment = 0
        private set

    private val main = Handler(Looper.getMainLooper())

    /** Whether the headset shows the session; panels draw into their layers only then. */
    @Volatile
    private var drawing = false
    private val lock = Any()
    private val ops = ConcurrentLinkedQueue<() -> Unit>()
    private var source: XrLayerSource? = null
    private var host: XrHost? = null
    private var menuHost: WeakReference<XrMenuHost>? = null
    private var scope: CoroutineScope? = null

    private class Panel(val state: XrPanelState, val content: @Composable (State<List<Pair<Float, Float>>>) -> Unit) {
        val cursorState = mutableStateOf<List<Pair<Float, Float>>>(emptyList())
        var layerId = -1
        var window: XrPanelWindow? = null
        var openedMs = 0L
        var closingMs = 0L
        var resizing = false
        var cursor: List<Pair<Float, Float>> = emptyList()
    }

    private val panels = mutableListOf<Panel>()
    private val gesture = XrGesture()
    private val interaction = XrInteraction()
    private var lastFrameMs = 0L
    private var orbImageSent = false
    private var lastHead = Pose()
    private var burstMs = 0L
    private var burstAt = Vec3.ZERO
    private var lastTick = 0
    private var menuFrom: Vec3? = null
    private val typing = mutableStateOf<TypingRequest?>(null)
    /** The keyboard was opened for the game, from the session menu; a panel's text field takes it over while it types. */
    private val gameKeyboard = mutableStateOf(false)
    private val pcKeyboard = mutableStateOf(false)

    fun gateOpen(model: String, device: String, manufacturer: String, immersive: Boolean) =
        immersive && QuestExperimental.supported(model, device, manufacturer)

    fun setMenuHost(menu: XrMenuHost?) {
        menuHost = menu?.let { WeakReference(it) }
        if (immersiveActive) menu?.xrImmersiveChanged(true)
    }

    fun clearMenuHost(menu: XrMenuHost) {
        if (menuHost?.get() === menu) menuHost = null
    }

    /** Main thread: the immersive view handed over its buffers. */
    fun attach(layers: XrLayerSource, state: ByteBuffer, control: ByteBuffer) {
        if (!QuestExperimental.isSupported()) return
        synchronized(lock) {
            source = layers
            host = XrHost(state, control)
            orbImageSent = false
        }
        attachment++
        immersiveActive = true
        menuHost?.get()?.xrImmersiveChanged(true)
        scope?.cancel()
        scope = MainScope().also { scope ->
            scope.launch {
                snapshotFlow { com.droiddeck.launcher.agent.AgentGuest.focusRevision }.collect {
                    menuHost?.get()?.xrImmersiveChanged(true)
                }
            }
            scope.launch {
                snapshotFlow { AgentPet.enabled && AgentHost.installed }.collect { on ->
                    if (on) { if (!shown(XrPanelKind.PET_CHAT)) open(XrPanelKind.PET_HEAD) }
                    else { close(XrPanelKind.PET_HEAD); close(XrPanelKind.PET_CHAT) }
                }
            }
        }
    }

    /**
     * XR thread, as the session becomes visible or stops being so. OpenXR allows writing into a surface
     * swapchain only while the session is visible or focused, and requires the writes to have stopped
     * before xrEndSession, so this returns once the panels have stopped or started drawing.
     */
    fun setDrawing(visible: Boolean) {
        val done = java.util.concurrent.CountDownLatch(1)
        val apply = Runnable {
            try {
                drawing = visible
                synchronized(lock) { panels.mapNotNull { it.window } }.forEach { it.pause(!visible) }
            } finally {
                done.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run()
        else if (main.post(apply) && !done.await(1, java.util.concurrent.TimeUnit.SECONDS))
            Log.w(TAG, "panels did not ${if (visible) "start" else "stop"} drawing within a second")
    }

    /** Main thread: the immersive view is going; every panel goes with it. */
    fun detach() {
        if (!immersiveActive) return
        immersiveActive = false
        scope?.cancel()
        scope = null
        val windows = synchronized(lock) {
            source = null
            host = null
            ops.clear()
            interaction.reset()
            panels.mapNotNull { it.window }.also { panels.clear() }
        }
        windows.forEach { it.release() }
        typing.value = null
        gameKeyboard.value = false
        gesture.reset(release = false)
        menuHost?.get()?.xrSetMenuOpen(false)
        menuHost?.get()?.xrImmersiveChanged(false)
    }

    /** Main thread, from the session window's menu state. */
    fun showMenu(): Boolean {
        if (!immersiveActive) return false
        open(XrPanelKind.MENU, menuFrom)
        menuFrom = null
        return true
    }

    fun hideMenu() = close(XrPanelKind.MENU)

    /** Main thread: closes the immersive view, as a stop chosen in its menu asks. */
    fun leaveImmersive() {
        synchronized(lock) { source }?.leave()
    }

    /** Main thread: a text field in a panel wants typing, so the laser keyboard opens. */
    fun startTyping(request: TypingRequest) {
        if (!immersiveActive) return
        typing.value = request
        open(XrPanelKind.KEYBOARD)
    }

    fun stopTyping(request: TypingRequest) {
        if (typing.value !== request) return
        typing.value = null
        if (!gameKeyboard.value) close(XrPanelKind.KEYBOARD)
    }

    /**
     * Main thread: the session menu's keyboards. [pc] picks DroidDeck's PC keyboard over the Android-style one;
     * asking again for the one already open closes it. False off the immersive view, where the 2D keyboards stay.
     */
    fun toggleGameKeyboard(pc: Boolean): Boolean {
        if (!immersiveActive) return false
        if (gameKeyboard.value && pcKeyboard.value == pc && shown(XrPanelKind.KEYBOARD)) hideKeyboard()
        else showGameKeyboard(pc)
        return true
    }

    fun showGameKeyboard(pc: Boolean): Boolean {
        if (!immersiveActive) return false
        gameKeyboard.value = true
        pcKeyboard.value = pc
        open(XrPanelKind.KEYBOARD)
        return true
    }

    private fun hideKeyboard() {
        typing.value = null
        gameKeyboard.value = false
        close(XrPanelKind.KEYBOARD)
    }

    private fun shown(kind: XrPanelKind) = synchronized(lock) { panels.any { it.state.kind == kind && it.closingMs == 0L } }

    private fun open(kind: XrPanelKind, from: Vec3? = null) {
        ops += { create(kind, from) }
    }

    private fun close(kind: XrPanelKind) {
        ops += {
            panels.filter { it.state.kind == kind && it.closingMs == 0L }.forEach { panel ->
                panel.closingMs = SystemClock.uptimeMillis()
                val out = XrInteractionOut()
                interaction.release(panel.state, out)
                dispatch(out)
            }
        }
    }

    /** XR thread. */
    private fun create(kind: XrPanelKind, from: Vec3?) {
        val layers = source ?: return
        panels.firstOrNull { it.state.kind == kind }?.let { existing ->
            if (existing.closingMs != 0L) {
                existing.closingMs = 0L
                val elapsed = 1f - Math.cbrt((1.0 - existing.state.scale).coerceIn(0.0, 1.0)).toFloat()
                existing.openedMs = SystemClock.uptimeMillis() - (elapsed * OPEN_MS).toLong()
            }
            return
        }
        val placed = XrPlacement.load(layers.context, kind, lastHead)
        val state = XrPanelState(kind, placed.pose, placed.width, placed.height)
        state.scale = 0f
        state.animationFrom = from ?: placed.pose.position
        val id = layers.createLayer(state.pixelWidth, state.pixelHeight)
        val surface = if (id >= 0) layers.layerSurface(id) else null
        if (surface == null) {
            Log.w(TAG, "no layer for the ${kind.key} panel")
            if (id >= 0) layers.destroyLayer(id)
            if (kind == XrPanelKind.MENU) main.post { menuHost?.get()?.xrSetMenuOpen(false) }
            return
        }
        val panel = Panel(state, contentFor(kind))
        panel.layerId = id
        panel.openedMs = SystemClock.uptimeMillis()
        panels += panel
        val context = layers.context
        main.post {
            synchronized(lock) {
                if (panel !in panels) return@post
                panel.window = runCatching {
                    XrPanelWindow(context, surface, state.pixelWidth, state.pixelHeight, startPaused = !drawing) {
                        panel.content(panel.cursorState)
                    }
                }.onFailure {
                    Log.w(TAG, "could not show the ${kind.key} panel", it)
                    panels -= panel
                    ops += { if (source === layers) layers.destroyLayer(id) }
                    if (kind == XrPanelKind.MENU) menuHost?.get()?.xrSetMenuOpen(false)
                }.getOrNull()
            }
        }
    }

    private fun contentFor(kind: XrPanelKind): @Composable (State<List<Pair<Float, Float>>>) -> Unit = when (kind) {
        XrPanelKind.MENU -> { cursor ->
            DroidDeckTheme {
                XrPanelChrome(cursor, buttons = emptyList(), resizable = true) {
                    menuHost?.get()?.XrMenuContent()
                }
            }
        }
        XrPanelKind.PET_HEAD -> { _ ->
            DroidDeckTheme { Box(Modifier.fillMaxSize()) { PetFigure(petStateNow(), Modifier.fillMaxSize()) } }
        }
        XrPanelKind.KEYBOARD -> { cursor ->
            DroidDeckTheme {
                val buttons = listOf(
                    XrPanelButton(Icons.Outlined.KeyboardHide, stringResource(R.string.pckb_hide), ::hideKeyboard),
                    XrPanelButton(null, if (pcKeyboard.value) "Android" else "PC") { pcKeyboard.value = !pcKeyboard.value },
                )
                XrPanelChrome(cursor, buttons, resizable = true) { KeyboardContent() }
            }
        }
        XrPanelKind.PET_CHAT -> { cursor ->
            DroidDeckTheme {
                XrPanelChrome(cursor, listOf(XrPanelButton(XrCollapseIcon, stringResource(R.string.bottom_chat_close), ::collapseChat)), resizable = true) {
                    AgentPage(Modifier.fillMaxSize().padding(horizontal = 12.dp), visible = true, startTyping = false, hidesPet = false)
                }
            }
        }
    }

    /** A panel's text field takes the keyboard while it types; otherwise its keys go to the game. */
    @Composable
    private fun KeyboardContent() {
        val request = typing.value
        val host = menuHost?.get()?.takeIf { gameKeyboard.value }
        val target = request?.let(::XrFieldTarget) ?: host?.let(::XrGameTarget) ?: return
        if (pcKeyboard.value) {
            val pcText = remember(request) { request?.let { XrPcText(XrFieldTarget(it)) } }
            PcKeyboard(
                sendKey = { code, down -> pcText?.key(code, down) ?: host?.xrSendKey(code, down) },
                onAndroidKeyboard = { pcKeyboard.value = false },
                onClose = ::hideKeyboard,
                heightFraction = 1f,
                showButtons = false,
                hoverFeedback = true,
            )
        } else XrKeyboard(target)
    }

    private fun collapseChat() {
        close(XrPanelKind.PET_CHAT)
        open(XrPanelKind.PET_HEAD)
    }

    private fun expandChat(from: Vec3) {
        close(XrPanelKind.PET_HEAD)
        open(XrPanelKind.PET_CHAT, from)
    }

    /** XR thread, once per frame, from QuestXrActivity.onXrHostFrame. */
    fun frame() = synchronized(lock) {
        val host = host ?: return
        val layers = source ?: return
        val frame = host.read()
        lastHead = frame.head
        while (true) (ops.poll() ?: break).invoke()
        if (!orbImageSent) {
            orbImageSent = true
            runCatching {
                android.graphics.BitmapFactory.decodeResource(layers.context.resources, R.drawable.logo)
            }.getOrNull()?.let { layers.setOrbImage(it); it.recycle() }
        }
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 0f else ((now - lastFrameMs) / 1000f).coerceIn(0f, 0.1f)
        lastFrameMs = now
        val control = XrControlOut()
        animate(now, layers)
        val active = panels.filter { it.closingMs == 0L && it.window != null }
        if (frame.focused) {
            if (gesture.update(frame.hands[0], frame.hands[1], now)) {
                burstMs = now
                burstAt = gesture.midpoint
                lastTick = 0
                for (hand in 0..1) control.haptics[hand] = XrHaptic(60, 0.9f)
                val from = gesture.midpoint
                val posted = attachment
                main.post { if (immersiveActive && posted == attachment) toggleMenu(from) }
            } else if (gesture.phase == XrGesture.Phase.ARMING) {
                val step = (gesture.progress * 4).toInt()
                if (step > lastTick) for (hand in 0..1) control.haptics[hand] = XrHaptic(18, 0.2f + 0.15f * step)
                lastTick = step
            } else lastTick = 0
            val out = interaction.update(frame.head, frame.hands, active.map { it.state }, dt)
            for (hand in 0..1) {
                control.masks[hand] = out.masks[hand]
                control.lasers[hand] = out.lasers[hand]
                if (out.ticks[hand] && control.haptics[hand] == null) control.haptics[hand] = XrHaptic(12, 0.35f)
            }
            dispatch(out)
        } else {
            gesture.reset(release = false)
            val out = XrInteractionOut()
            interaction.cancel(out)
            dispatch(out)
        }
        control.orb = orb(now)
        panels.forEachIndexed { index, panel ->
            if (panel.layerId < 0 || panel.window == null) return@forEachIndexed
            val state = panel.state
            control.layers += XrLayerOut(panel.layerId, state.shownPose, state.width * state.scale, state.height * state.scale,
                order = if (state.kind == XrPanelKind.PET_HEAD) 100 else index)
        }
        host.write(control)
    }

    private fun orb(now: Long): XrControlOut.Orb? {
        if (gesture.phase == XrGesture.Phase.ARMING)
            return XrControlOut.Orb(gesture.midpoint, 0.02f + 0.01f * gesture.progress, gesture.progress, 0f)
        val burst = (now - burstMs) / BURST_MS
        if (burstMs != 0L && burst < 1f) return XrControlOut.Orb(burstAt, 0.03f, 1f, burst.coerceAtLeast(0.01f))
        return null
    }

    private fun animate(now: Long, layers: XrLayerSource) {
        val gone = mutableListOf<Panel>()
        for (panel in panels) {
            val state = panel.state
            if (panel.closingMs != 0L) {
                val t = ((now - panel.closingMs) / CLOSE_MS).coerceIn(0f, 1f)
                state.scale = minOf(state.scale, 1f - easeOut(t))
                if (state.animationFrom == null) state.animationFrom = state.pose.position
                if (t >= 1f) gone += panel
            } else if (state.scale < 1f) {
                state.scale = easeOut(((now - panel.openedMs) / OPEN_MS).coerceIn(0f, 1f))
                if (state.scale >= 1f) state.animationFrom = null
            }
        }
        for (panel in gone) {
            panels -= panel
            if (panel.layerId >= 0) layers.destroyLayer(panel.layerId)
            val window = panel.window
            val context = layers.context
            val state = panel.state
            val head = lastHead
            main.post {
                window?.release()
                XrPlacement.save(context, state.kind, head, state.pose, state.width, state.height)
            }
        }
    }

    private fun easeOut(t: Float) = 1f - (1f - t) * (1f - t) * (1f - t)

    /** XR thread: hands each panel its input on the main thread and follows up on moves and resizes. */
    private fun dispatch(out: XrInteractionOut) {
        val layers = source ?: return
        for (panel in panels) {
            val cursor = out.cursors[panel.state]?.toList().orEmpty()
            if (cursor != panel.cursor) {
                panel.cursor = cursor
                val target = panel.cursorState
                val window = panel.window
                main.post {
                    target.value = cursor
                    window?.hover(cursor.firstOrNull())
                }
            }
        }
        for (event in out.events) {
            val panel = panels.firstOrNull { it.state === event.panel } ?: continue
            when (event) {
                is XrPointerEvent.Back -> main.post { back(panel.state.kind) }
                is XrPointerEvent.Click -> {
                    val from = panel.state.pose.position
                    main.post { expandChat(from) }
                }
                is XrPointerEvent.Resized -> {
                    savePlacement(panel, layers)
                    resize(panel, layers)
                }
                is XrPointerEvent.Moved -> savePlacement(panel, layers)
                else -> {
                    val window = panel.window
                    main.post { window?.pointer(event) }
                }
            }
        }
    }

    /** XR thread: the place a move or resize ended at, read together now and saved on the main thread. */
    private fun savePlacement(panel: Panel, layers: XrLayerSource) {
        val state = panel.state
        val kind = state.kind
        val head = lastHead
        val pose = state.pose
        val width = state.width
        val height = state.height
        val context = layers.context
        main.post { XrPlacement.save(context, kind, head, pose, width, height) }
    }

    /** XR thread: gives a resized panel a surface of its new size once its content has moved over to it. */
    private fun resize(panel: Panel, layers: XrLayerSource) {
        val state = panel.state
        val width = XrUnits.pixels(state.width)
        val height = XrUnits.pixels(state.height)
        if (width == state.pixelWidth && height == state.pixelHeight) return
        val id = layers.createLayer(width, height)
        val surface = if (id >= 0) layers.layerSurface(id) else null
        if (surface == null) {
            if (id >= 0) layers.destroyLayer(id)
            return
        }
        val window = panel.window
        main.post {
            window?.resize(surface, width, height)
            ops += {
                if (panel in panels) {
                    val old = panel.layerId
                    panel.layerId = id
                    state.pixelWidth = width
                    state.pixelHeight = height
                    if (old >= 0) layers.destroyLayer(old)
                } else if (source === layers) layers.destroyLayer(id)
            }
        }
    }

    /** Main thread. */
    private fun toggleMenu(from: Vec3) {
        val menu = menuHost?.get() ?: return
        if (shown(XrPanelKind.MENU)) menu.xrSetMenuOpen(false)
        else {
            menuFrom = from
            menu.xrSetMenuOpen(true)
        }
    }

    /** Main thread: B on a panel goes back a step, as Back does in the 2D window. */
    private fun back(kind: XrPanelKind) {
        when (kind) {
            XrPanelKind.MENU -> menuHost?.get()?.xrMenuBack()
            XrPanelKind.PET_CHAT -> collapseChat()
            XrPanelKind.PET_HEAD -> Unit
            XrPanelKind.KEYBOARD -> hideKeyboard()
        }
    }
}

/** Where each panel kind was left, relative to where the user faced, so it comes back there. */
internal object XrPlacement {
    class Placed(val pose: Pose, val width: Float, val height: Float)

    private class Default(val yaw: Float, val distance: Float, val dy: Float, val width: Float, val height: Float)

    private val defaults = mapOf(
        XrPanelKind.MENU to Default(0f, 0.95f, -0.12f, 0.9f, 0.6f),
        XrPanelKind.PET_CHAT to Default(0.6f, 0.95f, -0.12f, 0.6f, 0.7f),
        XrPanelKind.PET_HEAD to Default(0.7f, 0.75f, -0.45f, 0.12f, 0.12f),
        XrPanelKind.KEYBOARD to Default(0f, 0.5f, -0.5f, 0.8f, 0.36f),
    )

    private fun prefs(context: Context) = context.getSharedPreferences("quest_xr_panels", Context.MODE_PRIVATE)

    fun place(kind: XrPanelKind, head: Pose, yaw: Float, distance: Float, dy: Float): Pose {
        val angle = yawOf(head.forward) + yaw
        val direction = Quat.yaw(angle).rotate(Vec3.FORWARD)
        val position = head.position + direction * distance + Vec3(0f, dy, 0f)
        return Pose(kind.orient(position, head.position), position)
    }

    fun relative(head: Pose, position: Vec3): Triple<Float, Float, Float> {
        val offset = position - head.position
        val distance = Vec3(offset.x, 0f, offset.z).length
        var yaw = yawOf(offset) - yawOf(head.forward)
        while (yaw > PI) yaw -= (2 * PI).toFloat()
        while (yaw < -PI) yaw += (2 * PI).toFloat()
        return Triple(yaw, distance, offset.y)
    }

    fun load(context: Context, kind: XrPanelKind, head: Pose): Placed {
        val fallback = defaults.getValue(kind)
        val saved = prefs(context).getString(kind.key, null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
        val values = saved?.takeIf { it.size == 5 } ?: listOf(fallback.yaw, fallback.distance, fallback.dy, fallback.width, fallback.height)
        val distance = values[1].coerceIn(XrUnits.MIN_DISTANCE, XrUnits.MAX_DISTANCE)
        val width = if (kind.resizable) values[3].coerceIn(XrUnits.MIN_METRES, XrUnits.MAX_METRES) else fallback.width
        val height = if (kind.resizable) values[4].coerceIn(XrUnits.MIN_METRES, XrUnits.MAX_METRES) else fallback.height
        return Placed(place(kind, head, values[0], distance, values[2].coerceIn(-1.5f, 1.5f)), width, height)
    }

    fun save(context: Context, kind: XrPanelKind, head: Pose, pose: Pose, width: Float, height: Float) {
        val (yaw, distance, dy) = relative(head, pose.position)
        prefs(context).edit().putString(kind.key, listOf(yaw, distance, dy, width, height).joinToString(",")).apply()
    }
}
