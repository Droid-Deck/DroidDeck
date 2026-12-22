package com.droiddeck.launcher.ui

import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputElementKind
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.InputSurfaceElement
import com.droiddeck.launcher.input.OnScreenControls
import com.droiddeck.launcher.input.OnScreenLayout
import com.droiddeck.launcher.session.HingeWatcher
import com.droiddeck.launcher.session.SessionDisplay
import com.droiddeck.launcher.session.SessionPrefs
import kotlin.math.abs

/** Keeps the launcher above the fold and puts a gamepad that drives it below. */
internal class FoldMenus(private val activity: FrontEndActivity, private val scroll: (Float) -> Unit) {
    var menuHeight by mutableIntStateOf(0)
        private set
    private val handler = Handler(Looper.getMainLooper())
    private val hinge = HingeWatcher(activity) { update() }
    private val decor get() = activity.window.decorView as ViewGroup
    private var pad: PadHost? = null
    private var dismissing = false
    private val keys = HashMap<Int, HeldKey>()
    private val sticks = HashMap<String, Set<Int>>()
    private val overlays = HashMap<View, Overlay>()
    private var scrollBy = 0f
    private val scrollTick = object : Runnable {
        override fun run() {
            if (scrollBy == 0f) return
            scroll(scrollBy)
            handler.postDelayed(this, SCROLL_MS)
        }
    }

    init {
        activity.window.decorView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) handler.post { update() }
        }
    }

    fun start() { hinge.start(); update() }

    fun stop() { hinge.stop(); releaseKeys() }

    fun update() {
        val split = split()
        if (split == null && pad == null) return
        val height = split?.gameHeight ?: 0
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        val below = if (split == null) 0 else decor.height - split.gameHeight
        if (content.paddingBottom != below) content.setPadding(0, 0, 0, below)
        menuHeight = height
        if (split == null) {
            pad?.let { releaseKeys(); decor.removeView(it) }
            pad = null
            overlays.keys.toList().forEach { restore(it) }
            return
        }
        val host = pad ?: PadHost().also { pad = it; decor.addView(it) }
        host.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, split.controlsHeight, Gravity.BOTTOM)
        fitOverlays()
    }

    private fun split(): SessionDisplay.HalfFold? {
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0 || !SessionDisplay.foldable(activity) || !SessionPrefs.menuControlsWanted(activity)) return null
        hinge.hinge?.let { return SessionDisplay.halfFold(height, it.top, it.bottom) }
        if (SessionPrefs.controlsBelow(activity) != SessionPrefs.ControlsBelow.ALWAYS ||
            activity.resources.configuration.smallestScreenWidthDp < SessionDisplay.UNFOLDED_MIN_DP) return null
        val top = SessionDisplay.unfoldedGameHeight(width, height)
        return SessionDisplay.HalfFold(top, height - top)
    }

    private inner class PadHost : FrameLayout(activity) {
        private val controls = OnScreenControls(activity, null, OnScreenLayout.Dock(portrait = false, grips = false)).also {
            it.updateLayout(InputLibraries.read(activity).activeLayout(false, InputRole.PRIMARY, null))
            it.inputSurface.onInput = { element, x, y -> input(element, x, y) }
        }

        init {
            setBackgroundColor(Color.BLACK)
            isFocusable = false
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            addView(controls, LayoutParams(-1, -1))
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // A touch puts the window in touch mode, where Compose drops the focus the pad moves.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) leaveTouchMode(target())
            super.dispatchTouchEvent(event)
            return true
        }
    }

    private fun leaveTouchMode(root: View) {
        (root.findFocus() ?: root).requestFocusFromTouch()
    }

    private fun input(element: InputSurfaceElement, x: Float, y: Float) {
        when {
            element.control == InputControl.RS -> scrollWith(y)
            element.control == InputControl.LS || element.kind == InputElementKind.DPAD -> {
                val now = padDirections(x, y)
                val before = sticks.put(element.id, now).orEmpty()
                (before - now).forEach { press(it, false) }
                (now - before).forEach { press(it, true) }
            }
            else -> padKey(element.control)?.let { press(it, x > .5f) }
        }
    }

    private fun scrollWith(value: Float) {
        val next = if (abs(value) < STICK_THRESHOLD) 0f else value
        val start = scrollBy == 0f && next != 0f
        scrollBy = next
        if (start) scrollTick.run()
    }

    private inner class HeldKey(val code: Int, val root: View) : Runnable {
        val downTime = SystemClock.uptimeMillis()
        private var repeats = 0
        private var fallback: Int? = null

        fun down() {
            if (!send(root, code, downTime, true)) fallback = padFallback(code)?.also { send(root, it, downTime, true) }
            handler.postDelayed(this, REPEAT_DELAY_MS)
        }

        override fun run() {
            if (!root.isAttachedToWindow) return
            repeats++
            send(root, fallback ?: code, downTime, true, repeats)
            handler.postDelayed(this, REPEAT_MS)
        }

        fun up(cancelled: Boolean) {
            handler.removeCallbacks(this)
            val handled = send(root, code, downTime, false, cancelled = cancelled)
            fallback?.let { send(root, it, downTime, false, cancelled = cancelled || handled) }
        }
    }

    private fun press(code: Int, down: Boolean) {
        if (down) {
            if (code !in keys) keys[code] = HeldKey(code, target()).also { it.down() }
        } else keys.remove(code)?.up(false)
    }

    private fun send(root: View, code: Int, downTime: Long, down: Boolean, repeat: Int = 0, cancelled: Boolean = false): Boolean {
        val event = KeyEvent(downTime, SystemClock.uptimeMillis(), if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, repeat, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, if (cancelled) KeyEvent.FLAG_CANCELED else 0, InputDevice.SOURCE_KEYBOARD)
        return if (root === decor) activity.dispatchKeyEvent(event) else root.isAttachedToWindow && root.dispatchKeyEvent(event)
    }

    private fun releaseKeys() {
        keys.values.toList().forEach { it.up(true) }
        keys.clear()
        sticks.clear()
        scrollBy = 0f
    }

    private fun openOverlays(): List<View> = if (Build.VERSION.SDK_INT < 29) emptyList() else
        WindowInspector.getGlobalWindowViews().filter {
            val params = it.layoutParams as? WindowManager.LayoutParams
            it.isAttachedToWindow && params != null && params.type != WindowManager.LayoutParams.TYPE_BASE_APPLICATION &&
                params.type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW && it.display?.displayId == decor.display?.displayId &&
                params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
        }

    private fun target(): View = openOverlays().lastOrNull() ?: decor

    private class Overlay(val params: WindowManager.LayoutParams, val layout: ViewTreeObserver.OnGlobalLayoutListener,
        val focus: ViewTreeObserver.OnWindowFocusChangeListener)

    /** Dialogs and menus are windows of their own, centred on the whole screen and closing on any touch outside. */
    fun fitOverlays() {
        if (menuHeight == 0) return
        overlays.keys.filterNot { it.isAttachedToWindow }.forEach { overlays.remove(it) }
        for (root in openOverlays()) {
            if (root !in overlays) {
                val layout = ViewTreeObserver.OnGlobalLayoutListener { fit(root) }
                val focus = ViewTreeObserver.OnWindowFocusChangeListener { handler.post { fitOverlays() } }
                overlays[root] = Overlay(WindowManager.LayoutParams().apply { copyFrom(root.layoutParams as WindowManager.LayoutParams) }, layout, focus)
                root.viewTreeObserver.addOnGlobalLayoutListener(layout)
                root.viewTreeObserver.addOnWindowFocusChangeListener(focus)
            }
            fit(root)
        }
    }

    private fun fit(root: View) {
        if (menuHeight == 0 || !root.isAttachedToWindow || root.height == 0) return
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        val next = WindowManager.LayoutParams().apply { copyFrom(params) }
        next.flags = params.flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv() or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        if (params.type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW) {
            if (params.y + root.height > menuHeight) next.y = (menuHeight - root.height).coerceAtLeast(0)
        } else {
            next.gravity = Gravity.TOP or (params.gravity and Gravity.HORIZONTAL_GRAVITY_MASK)
            val whole = params.height != ViewGroup.LayoutParams.WRAP_CONTENT || root.height > menuHeight
            if (whole) next.height = menuHeight
            next.y = if (whole) 0 else (menuHeight - root.height) / 2
        }
        if (next.flags != params.flags || next.y != params.y || next.height != params.height || next.gravity != params.gravity)
            activity.windowManager.updateViewLayout(root, next)
    }

    private fun restore(root: View) {
        val overlay = overlays.remove(root) ?: return
        if (!root.isAttachedToWindow) return
        root.viewTreeObserver.removeOnGlobalLayoutListener(overlay.layout)
        root.viewTreeObserver.removeOnWindowFocusChangeListener(overlay.focus)
        activity.windowManager.updateViewLayout(root, overlay.params)
    }

    /** Touches beside an overlay reach the launcher while it is fitted, so they close it here. */
    fun takesTouch(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val overlay = if (event.y < menuHeight) target().takeIf { it !== decor } else null
            dismissing = overlay != null
            if (overlay != null) {
                val now = SystemClock.uptimeMillis()
                send(overlay, KeyEvent.KEYCODE_BACK, now, true)
                send(overlay, KeyEvent.KEYCODE_BACK, now, false)
            }
        }
        return dismissing
    }

    companion object {
        private const val REPEAT_DELAY_MS = 400L
        private const val REPEAT_MS = 90L
        private const val SCROLL_MS = 130L
        private const val STICK_THRESHOLD = .55f

        internal fun padDirections(x: Float, y: Float): Set<Int> = when {
            maxOf(abs(x), abs(y)) < STICK_THRESHOLD -> emptySet()
            abs(x) > abs(y) -> setOf(if (x > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
            else -> setOf(if (y > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
        }

        internal fun padKey(control: InputControl): Int? = when (control) {
            InputControl.A -> KeyEvent.KEYCODE_BUTTON_A
            InputControl.B -> KeyEvent.KEYCODE_BUTTON_B
            InputControl.X -> KeyEvent.KEYCODE_BUTTON_X
            InputControl.Y -> KeyEvent.KEYCODE_BUTTON_Y
            InputControl.LB -> KeyEvent.KEYCODE_BUTTON_L1
            InputControl.RB -> KeyEvent.KEYCODE_BUTTON_R1
            InputControl.LT -> KeyEvent.KEYCODE_BUTTON_L2
            InputControl.RT -> KeyEvent.KEYCODE_BUTTON_R2
            InputControl.SELECT -> KeyEvent.KEYCODE_BUTTON_SELECT
            InputControl.START -> KeyEvent.KEYCODE_BUTTON_START
            InputControl.UP -> KeyEvent.KEYCODE_DPAD_UP
            InputControl.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            InputControl.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            InputControl.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> null
        }

        /** The input dispatcher adds these for real gamepads. */
        internal fun padFallback(code: Int): Int? = when (code) {
            KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_DPAD_CENTER
            KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BACK
            else -> null
        }
    }
}
