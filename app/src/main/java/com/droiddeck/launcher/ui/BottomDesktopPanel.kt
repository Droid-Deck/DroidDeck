package com.droiddeck.launcher.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.graphics.RectF
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.GuestKeys
import com.droiddeck.launcher.input.InputSpace
import com.droiddeck.launcher.input.KeyboardHost
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.PointerGestures
import com.droiddeck.launcher.input.TouchpadGestures
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.BottomDesktop
import com.droiddeck.launcher.wayland.WaylandCompositor

@SuppressLint("ViewConstructor")
class BottomDesktopPanel internal constructor(
    context: Context,
    onClose: (() -> Unit)?,
    onMenu: (() -> Unit)?,
    steamButtons: Pair<() -> Unit, () -> Unit>?,
    onSwap: (() -> Unit)? = null,
    private val fullResolution: Boolean = false,
    picker: (() -> ScreenPicker?)? = null,
    private val extras: () -> List<BarExtra> = { emptyList() },
) : LinearLayout(context), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private val area = FrameLayout(context).apply {
        clipChildren = true
        defaultFocusHighlightEnabled = false
    }
    private val state = mutableStateOf(BottomDesktop.state)
    private val status = ComposeView(context).apply {
        defaultFocusHighlightEnabled = false
        setContent { DroidDeckTheme { BottomDesktopStatus(state.value, ::startAgain) } }
    }
    private var activeTargetEpoch: Int? = null
    private var lastTextState: BottomDesktop.TextInputState? = null
    private data class RawKeyHold(val pressKey: Long, val downTime: Long)
    private val rawKeyHolds = mutableMapOf<Int, RawKeyHold>()

    /** Reads the current snapshot, remembering the last valid value for transient read failures. */
    private fun freshTextState(): BottomDesktop.TextInputState? {
        val state = BottomDesktop.textInputState(context) ?: return null
        lastTextState = state
        return state
    }

    private fun cachedTextState(): BottomDesktop.TextInputState? = freshTextState() ?: lastTextState

    private fun deliverText(text: String, recipient: Int, hardware: Boolean, batch: Int,
                            epochOverride: Int) {
        val capturedEpoch = if (epochOverride >= 0) epochOverride else activeTargetEpoch
        val state = when {
            recipient < 0 -> null
            hardware && capturedEpoch != null -> BottomDesktop.TextInputState(recipient, capturedEpoch, true)
            else -> {
                val fresh = BottomDesktop.textInputState(context)
                val candidate = if (fresh != null) {
                    lastTextState = fresh
                    fresh
                } else {
                    lastTextState
                }
                // Software IME commits only depend on the text recipient generation; a raw key
                // target change does not invalidate them. Physical commits also require liveness.
                if (candidate != null && candidate.generation == recipient &&
                    (!hardware || candidate.live)) {
                    if (epochOverride >= 0)
                        BottomDesktop.TextInputState(candidate.generation, epochOverride, candidate.live)
                    else candidate
                } else null
            }
        }
        // Once a recipient was captured, never emit an untagged edit that could follow a successor.
        if (recipient >= 0 && state == null) return
        BottomDesktop.sendText(text, state?.generation ?: -1, state?.epoch ?: -1, hardware, batch)
    }

    private val keyboardHost = KeyboardHost(
        context,
        sendKeyEvent = { event -> sendKey(event) },
        sendText = sendText@{ text, recipient, hardware, batch ->
            deliverText(text, recipient, hardware, batch, -1)
        },
        sendTextAtEpoch = { text, recipient, hardware, batch, epoch ->
            deliverText(text, recipient, hardware, batch, epoch)
        },
        targetEpoch = { activeTargetEpoch ?: BottomDesktop.textInputTargetEpoch(context) ?: -1 },
        recipientGeneration = { cachedTextState()?.generation ?: -1 },
    )
    private var directTouch = SessionPrefs.bottomDesktopDirectTouch(context)
    private val touchMode = mutableStateOf(directTouch)
    private val trackpad = TouchpadGestures(ViewConfiguration.get(context).scaledTouchSlop.toFloat(), TrackpadInput()).apply {
        desktop = true
    }
    private var attached = false
    /** The surface was given to a compositor process; a new process cannot connect to it again. */
    private var surfaceUsed = false
    private var fullWidth = 0
    private var fullHeight = 0
    private var lastTouchY = 0f
    private var lastPressMs = 0L
    private var scrollRestX = 0f
    private var scrollRestY = 0f
    private val stateListener: () -> Unit = { showState() }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        addView(bar(onClose, onMenu, steamButtons, onSwap, picker), LayoutParams(-1, -2))
        area.addView(keyboardHost)
        addSurface()
        area.addView(status, FrameLayout.LayoutParams(-1, -1))
        addView(area, LayoutParams(-1, 0, 1f))
        keyboardHost.onImeChanged = { visible ->
            if (!visible) swallowTextPresses()
            pan()
        }
        keyboardHost.onHidden = { swallowTextPresses() }
        showTouchMode()
    }

    private fun addSurface() {
        surfaceView = SurfaceView(context).apply { defaultFocusHighlightEnabled = false }
        surfaceView.holder.addCallback(this)
        @Suppress("ClickableViewAccessibility")
        surfaceView.setOnTouchListener { _, event -> onSurfaceTouch(event) }
        area.addView(surfaceView, 1, FrameLayout.LayoutParams(fullWidth.takeIf { it > 0 } ?: -1, fullHeight.takeIf { it > 0 } ?: -1))
    }

    private fun bar(onClose: (() -> Unit)?, onMenu: (() -> Unit)?, steamButtons: Pair<() -> Unit, () -> Unit>?, onSwap: (() -> Unit)?,
        picker: (() -> ScreenPicker?)?): View =
        bottomScreenBarView(context) {
            val touch = touchMode.value
            BottomBarModel(
                context.getString(R.string.bottom_desktop_title,
                    context.getString(if (touch) R.string.bottom_desktop_mode_touch else R.string.bottom_desktop_mode_trackpad)),
                onClose, onMenu, steamButtons?.first, steamButtons?.second,
                listOfNotNull(
                    BarExtra(context.getString(if (touch) R.string.bottom_desktop_direct_touch else R.string.bottom_desktop_trackpad),
                        icon = if (touch) R.drawable.ic_bottom_touch else R.drawable.ic_bottom_mouse) { setDirectTouch(!directTouch) },
                    BarExtra(context.getString(R.string.second_show_keyboard), icon = R.drawable.ic_bottom_keyboard) { keyboardHost.toggle() },
                ) + extras() + listOfNotNull(
                    onSwap?.let { BarExtra(context.getString(R.string.swap_screens), icon = R.drawable.ic_bottom_swap, onClick = it) },
                ),
                picker = picker?.invoke(),
            )
        }

    private fun setDirectTouch(on: Boolean) {
        trackpad.cancel()
        BottomDesktop.sendTouch(3, -1, 0, 0)
        directTouch = on
        SessionPrefs.setBottomDesktopDirectTouch(context, on)
        showTouchMode()
    }

    private fun showTouchMode() {
        touchMode.value = directTouch
        BottomDesktop.showCursor(!directTouch)
        if (!directTouch && surfaceView.width > 0) {
            trackpad.bounds = RectF(0f, 0f, surfaceView.width.toFloat(), surfaceView.height.toFloat())
            trackpad.place(surfaceView.width / 2f, surfaceView.height / 2f)
            movePointer(trackpad.x, trackpad.y)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        BottomDesktop.addListener(stateListener)
        BottomDesktop.setTextInputListener { focused ->
            val tapped = SystemClock.uptimeMillis() - lastPressMs < TEXT_FIELD_TAP_MS
            val hardKeyboard = resources.configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
            if (focused && tapped && !hardKeyboard && !keyboardHost.shown) keyboardHost.show()
            else if (!focused && keyboardHost.shown) keyboardHost.hide()
        }
        showState()
        post { if (!keyboardHost.shown) requestFocus() }
    }

    override fun onDetachedFromWindow() {
        BottomDesktop.removeListener(stateListener)
        BottomDesktop.setTextInputListener(null)
        keyboardHost.takeIf { it.shown }?.hide()
        trackpad.cancel()
        status.disposeComposition()
        super.onDetachedFromWindow()
    }

    private class TextPress(
        val recipient: Int,
        val targetEpoch: Int,
        val downTime: Long,
        var active: Boolean,
    )

    private fun withTargetEpoch(epoch: Int, block: () -> Unit) {
        val previous = activeTargetEpoch
        activeTargetEpoch = epoch
        try {
            block()
        } finally {
            activeTargetEpoch = previous
        }
    }

    /** Records stay until their key-up arrives so a hidden keyboard still consumes the release. */
    private val textPresses = HashMap<Long, TextPress>()
    private val cancelledPresses = HashMap<Long, MutableSet<Long>>()

    private fun pressId(event: KeyEvent): Long =
        (event.deviceId.toLong() shl 32) xor (event.keyCode.toLong() and 0xffffffffL)

    private fun swallowTextPresses() {
        textPresses.values.forEach { it.active = false }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (BottomDesktop.state == BottomDesktop.State.RUNNING && !PadBridge.isControllerKeyEvent(event) &&
            event.keyCode != KeyEvent.KEYCODE_BACK) {
            val id = pressId(event)
            val cancelled = cancelledPresses[id]
            if (cancelled?.contains(event.downTime) == true) {
                if (event.action == KeyEvent.ACTION_UP) {
                    cancelled.remove(event.downTime)
                    if (cancelled.isEmpty()) cancelledPresses.remove(id)
                }
                return true
            }
            val press = textPresses[id]
            if (press != null && press.downTime != event.downTime) {
                // A new press replaces a record whose release was lost; swallow its late events.
                textPresses.remove(id)
                cancelledPresses.getOrPut(id) { HashSet() }.add(press.downTime)
            }
            if (event.action == KeyEvent.ACTION_UP) {
                val current = textPresses[id]
                if (current != null && current.downTime == event.downTime) {
                    textPresses.remove(id)
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_DOWN) {
                val current = textPresses[id]
                if (current != null && current.downTime == event.downTime) {
                    if (event.repeatCount == 0) return true
                    if (current.active && keyboardHost.visible && keyboardHost.handlesHardwareKey(event)) {
                        val state = if (BottomDesktop.textInputActive(context)) freshTextState() else null
                        val generation = state?.generation ?: BottomDesktop.textInputGeneration(context)
                        if (generation == current.recipient) {
                            withTargetEpoch(current.targetEpoch) {
                                keyboardHost.typeHardwareKey(event, current.recipient)
                            }
                        } else {
                            current.active = false
                        }
                    }
                    return true
                }
                if (event.repeatCount == 0 && keyboardHost.visible && keyboardHost.handlesHardwareKey(event)) {
                    val state = if (BottomDesktop.textInputActive(context)) freshTextState() else null
                    if (state != null && state.live) {
                        val evdev = GuestKeys.evdevKey(event)
                        val held = if (evdev > 0) rawKeyHolds[evdev] else null
                        if (held != null) {
                            if (held.pressKey == id && held.downTime == event.downTime) return true
                            if (held.pressKey == id) {
                                // The same device lost the earlier key-up; release its stale guest
                                // hold and swallow any late event before taking the fresh press.
                                BottomDesktop.sendKey(evdev, false)
                                rawKeyHolds.remove(evdev)
                                cancelledPresses.getOrPut(id) { HashSet() }.add(held.downTime)
                            } else {
                                // Another keyboard already delivered this raw key to the guest.
                                // Swallow the duplicate through its own release, not the original hold.
                                textPresses[id] = TextPress(state.generation, state.epoch, event.downTime, false)
                                return true
                            }
                        }
                        textPresses[id] = TextPress(state.generation, state.epoch, event.downTime, true)
                        withTargetEpoch(state.epoch) {
                            keyboardHost.typeHardwareKey(event, state.generation)
                        }
                        return true
                    }
                }
            }
            if (sendKey(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            swallowTextPresses()
            keyboardHost.cancelHardwareTyping()
        }
    }

    private fun sendKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
        val id = pressId(event)
        if (GuestKeys.send(event) { code, down ->
                BottomDesktop.sendKey(code, down)
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val prior = rawKeyHolds[code]
                    // Only the first keyboard owns a held raw key; a stale same-device press replaces it.
                    if (prior == null || prior.pressKey == id) rawKeyHolds[code] = RawKeyHold(id, event.downTime)
                } else if (event.action == KeyEvent.ACTION_UP) {
                    val held = rawKeyHolds[code]
                    if (held != null && held.pressKey == id && held.downTime == event.downTime)
                        rawKeyHolds.remove(code)
                }
            }) return true
        val ch = event.unicodeChar
        if (event.action == KeyEvent.ACTION_DOWN && ch > 0) {
            BottomDesktop.sendText(String(Character.toChars(ch)))
            return true
        }
        return false
    }

    private fun startAgain() {
        if (surfaceUsed && !BottomDesktop.connected) {
            attached = false
            surfaceUsed = false
            area.removeView(surfaceView)
            addSurface()
            return
        }
        if (!attached) return
        attached = false
        syncSurface(surfaceView.holder)
    }

    private fun showState() {
        val previous = state.value
        val next = BottomDesktop.state
        if (previous == BottomDesktop.State.RUNNING && next != BottomDesktop.State.RUNNING) {
            swallowTextPresses()
            retireRawKeyHolds()
        }
        state.value = next
        status.visibility = if (next == BottomDesktop.State.RUNNING) View.GONE else View.VISIBLE
    }

    private fun retireRawKeyHolds() {
        if (rawKeyHolds.isEmpty()) return
        for ((evdev, hold) in rawKeyHolds) {
            // The compositor process can survive a guest-only restart: release its held keys.
            BottomDesktop.sendKey(evdev, false)
            cancelledPresses.getOrPut(hold.pressKey) { HashSet() }.add(hold.downTime)
        }
        rawKeyHolds.clear()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        post { holdSurfaceSize() }
    }

    // The keyboard shrinks the window; the desktop keeps its size and slides up under it instead of being squeezed.
    private fun holdSurfaceSize() {
        val w = area.width
        val h = area.height
        if (w <= 0 || h <= 0) return
        if (w != fullWidth || h > fullHeight || !keyboardHost.shown) {
            fullWidth = w
            fullHeight = h
            val (desktopW, desktopH) = BottomDesktop.outputSizeFor(w, h, fullResolution)
            val (fitW, fitH) = if (w - desktopW in 0..1 && h - desktopH in 0..1) desktopW to desktopH
            else fitDesktop(w, h, desktopW, desktopH)
            surfaceView.layoutParams = if (fitW == w && fitH == h) FrameLayout.LayoutParams(w, h)
            else FrameLayout.LayoutParams(fitW, fitH, Gravity.CENTER_HORIZONTAL).apply { topMargin = (h - fitH) / 2 }
            surfaceView.post { syncSurface(surfaceView.holder) }
        }
        pan()
    }

    private fun imeOverlap(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        if (area.height < fullHeight) return 0
        val ime = rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: return 0
        if (ime <= 0) return 0
        val at = IntArray(2)
        area.getLocationInWindow(at)
        return (at[1] + area.height - (rootView.height - ime)).coerceIn(0, area.height)
    }

    private fun pan() {
        val visible = area.height - imeOverlap()
        val hidden = (fullHeight - visible).coerceAtLeast(0)
        val anchor = if (directTouch) lastTouchY else trackpad.y
        surfaceView.translationY = if (hidden == 0 || !keyboardHost.shown) 0f
        else -(anchor - visible * 0.4f).coerceIn(0f, hidden.toFloat())
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = syncSurface(holder)

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (holder !== surfaceView.holder) return
        attached = false
        surfaceUsed = false
        BottomDesktop.detach(holder.surface)
    }

    private fun syncSurface(holder: SurfaceHolder) {
        if (holder !== surfaceView.holder || fullWidth <= 0 || fullHeight <= 0 || !holder.surface.isValid) return
        val (width, height) = BottomDesktop.outputSizeFor(fullWidth, fullHeight, fullResolution)
        if (width <= 0 || height <= 0) return
        val frame = holder.surfaceFrame
        if (frame.width() != width || frame.height() != height) {
            val params = surfaceView.layoutParams
            if (params.width == width && params.height == height) holder.setSizeFromLayout() else holder.setFixedSize(width, height)
            return
        }
        if (attached) {
            BottomDesktop.resize(holder.surface, width, height)
            return
        }
        attached = true
        surfaceUsed = true
        BottomDesktop.attach(context, holder.surface, width, height, display?.refreshRate ?: 60f)
        showTouchMode()
    }

    private fun onSurfaceTouch(event: MotionEvent): Boolean {
        val w = surfaceView.width
        val h = surfaceView.height
        if (w <= 0 || h <= 0 || BottomDesktop.state != BottomDesktop.State.RUNNING) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP)
            lastPressMs = SystemClock.uptimeMillis()
        if (directTouch) return forwardTouch(event, w, h)
        val bounds = RectF(0f, 0f, w.toFloat(), h.toFloat())
        if (trackpad.bounds != bounds) {
            trackpad.bounds = bounds
            trackpad.place(trackpad.x, trackpad.y)
        }
        return trackpad.onTouch(event)
    }

    private fun forwardTouch(event: MotionEvent, w: Int, h: Int): Boolean {
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> 0
            MotionEvent.ACTION_MOVE -> 1
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> 2
            MotionEvent.ACTION_CANCEL -> { BottomDesktop.sendTouch(3, -1, 0, 0); return true }
            else -> return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) lastTouchY = event.y
        if (action == 1) {
            for (i in 0 until event.pointerCount) send(1, event.getPointerId(i), event.getX(i), event.getY(i), w, h)
        } else {
            val i = event.actionIndex
            send(action, event.getPointerId(i), event.getX(i), event.getY(i), w, h)
        }
        return true
    }

    private fun send(action: Int, id: Int, x: Float, y: Float, w: Int, h: Int) =
        BottomDesktop.sendTouch(action, id, InputSpace.x(x, w), InputSpace.y(y, h))

    private fun movePointer(x: Float, y: Float) =
        BottomDesktop.sendPointer(InputSpace.x(x, surfaceView.width), InputSpace.y(y, surfaceView.height))

    private inner class TrackpadInput : PointerGestures.Listener {
        override fun onMove(x: Float, y: Float) = movePointer(x, y)

        override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) {
            movePointer(x, y)
            BottomDesktop.sendScene(WaylandCompositor.SCENE_BUTTON, button, if (pressed) 1 else 0)
        }

        override fun onWheel(steps: Int) = BottomDesktop.sendScene(WaylandCompositor.SCENE_WHEEL, steps)

        override fun onScroll(dx: Float, dy: Float) {
            val (outW, outH) = BottomDesktop.outputSize
            scrollRestX += dx * outW / surfaceView.width.coerceAtLeast(1) * AXIS_UNITS_PER_PIXEL
            scrollRestY += dy * outH / surfaceView.height.coerceAtLeast(1) * AXIS_UNITS_PER_PIXEL
            val h = scrollRestX.toInt()
            val v = scrollRestY.toInt()
            if (h == 0 && v == 0) return
            scrollRestX -= h
            scrollRestY -= v
            BottomDesktop.sendScene(WaylandCompositor.SCENE_AXIS_FINGER, v, h)
        }

        override fun onScrollEnd() {
            scrollRestX = 0f
            scrollRestY = 0f
            BottomDesktop.sendScene(WaylandCompositor.SCENE_AXIS_FINGER, 0, 0)
        }

        override fun onZoom(steps: Int) {
            BottomDesktop.sendKey(KEY_LEFTCTRL, true)
            BottomDesktop.sendScene(WaylandCompositor.SCENE_WHEEL, steps)
            BottomDesktop.sendKey(KEY_LEFTCTRL, false)
        }

        override fun onThreeFingerTap(): Boolean {
            post { keyboardHost.toggle() }
            return true
        }

        override fun onLongPress() {
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val KEY_LEFTCTRL = 29
        const val AXIS_UNITS_PER_PIXEL = 3f
        const val TEXT_FIELD_TAP_MS = 1_000L
    }
}

internal fun fitDesktop(areaW: Int, areaH: Int, desktopW: Int, desktopH: Int): Pair<Int, Int> {
    if (areaW <= 0 || areaH <= 0 || desktopW <= 0 || desktopH <= 0) return areaW to areaH
    val widthLimited = areaW.toLong() * desktopH <= areaH.toLong() * desktopW
    val w = if (widthLimited) areaW else (desktopW.toLong() * areaH / desktopH).toInt()
    val h = if (widthLimited) (desktopH.toLong() * areaW / desktopW).toInt() else areaH
    return if (areaW - w <= 4 && areaH - h <= 4) areaW to areaH else w to h
}
