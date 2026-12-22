package com.droiddeck.launcher.session.xr

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalTextInputService
import androidx.compose.ui.text.input.TextInputService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.droiddeck.launcher.ui.LocalPresentationWindow

/** Keeps a panel's Compose content running while the activity that made it is stopped behind the XR view. */
private class PanelOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner, OnBackPressedDispatcherOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
    override val viewModelStore = ViewModelStore()
    override val onBackPressedDispatcher = OnBackPressedDispatcher()

    fun own(view: View) {
        view.setViewTreeLifecycleOwner(this)
        view.setViewTreeSavedStateRegistryOwner(this)
        view.setViewTreeViewModelStoreOwner(this)
        view.setViewTreeOnBackPressedDispatcherOwner(this)
    }

    init {
        saved.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        registry.currentState = Lifecycle.State.DESTROYED
        viewModelStore.clear()
    }
}

/**
 * One floating panel's Android side: a private virtual display drawing into the panel's OpenXR
 * surface, and a presentation on it holding the Compose content. Main thread only.
 */
internal class XrPanelWindow(
    private val context: Context,
    private var surface: Surface,
    width: Int,
    height: Int,
    startPaused: Boolean,
    private val content: @Composable () -> Unit,
) {
    private var paused = startPaused
    private val owner = PanelOwner()
    private val textInput = TextInputService(XrTextInput())
    private val display: VirtualDisplay = context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
        "DroidDeck XR panel", width, height, XrUnits.DPI, surface.takeUnless { paused }, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
    )
    private val presentation = PanelPresentation(context, display.display)
    private var downTime = 0L
    private var target: View? = null
    /** The controllers pressing the panel, by hand, as fingers of one touch. */
    private val touches = linkedMapOf<Int, Pair<Float, Float>>()
    private var hovering: View? = null
    private var hoverAt = 0f to 0f
    private var cursor: Pair<Float, Float>? = null

    init {
        try {
            presentation.show()
        } catch (failure: RuntimeException) {
            release()
            throw failure
        }
    }

    val displayId: Int get() = display.display.displayId

    fun resize(surface: Surface, width: Int, height: Int) {
        this.surface = surface
        if (!paused) display.surface = surface
        display.resize(width, height, XrUnits.DPI)
    }

    /** Stops drawing into the panel's layer, or starts again. */
    fun pause(pause: Boolean) {
        if (pause == paused) return
        paused = pause
        display.surface = if (pause) null else surface
    }

    fun release() {
        runCatching { presentation.dismiss() }
        owner.destroy()
        display.release()
    }

    private inner class PanelPresentation(outer: Context, display: android.view.Display) : Presentation(outer, display) {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
            val compose = ComposeView(context).apply {
                defaultFocusHighlightEnabled = false
                owner.own(this)
                setContent {
                    CompositionLocalProvider(
                        LocalPresentationWindow provides true,
                        LocalTextInputService provides textInput,
                    ) { content() }
                }
            }
            val frame = FrameLayout(context).apply {
                defaultFocusHighlightEnabled = false
                addView(compose, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            setContentView(frame)
            window?.decorView?.let {
                it.defaultFocusHighlightEnabled = false
                owner.own(it)
            }
        }
    }

    /**
     * The topmost window on this panel's display under the point, so popups and dialogs get the input.
     * A focusable popup or dialog on top takes a press outside it too, as on a touchscreen, where it
     * dismisses itself rather than letting the press act on what is behind it.
     */
    private fun rootAt(x: Float, y: Float): View? {
        val roots = WindowInspector.getGlobalWindowViews().filter { it.isAttachedToWindow && it.display?.displayId == displayId && it.isShown }
        val location = IntArray(2)
        fun contains(root: View): Boolean {
            root.getLocationOnScreen(location)
            return x >= location[0] && y >= location[1] && x < location[0] + root.width && y < location[1] + root.height
        }
        val top = roots.lastOrNull() ?: return null
        val focusable = (top.layoutParams as? WindowManager.LayoutParams)
            ?.let { it.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0 } ?: false
        if (roots.size > 1 && focusable && !contains(top)) return top
        return roots.lastOrNull(::contains) ?: top
    }

    /** Sends every finger in [touches] to [target]; [action] is already shifted by its pointer index where it needs one. */
    private fun sendTouches(action: Int, time: Long) {
        val view = target ?: return
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val properties = touches.keys.map { hand ->
            MotionEvent.PointerProperties().apply { id = hand; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }.toTypedArray()
        val coords = touches.values.map { (x, y) ->
            MotionEvent.PointerCoords().apply { this.x = x - location[0]; this.y = y - location[1]; pressure = 1f; size = 1f }
        }.toTypedArray()
        val event = MotionEvent.obtain(downTime, time, action, touches.size, properties, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun indexed(action: Int, hand: Int) =
        action or (touches.keys.indexOf(hand) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    private fun send(view: View, action: Int, x: Float, y: Float, time: Long, generic: Boolean, scroll: Float = 0f): Boolean {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val properties = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = if (generic) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x - location[0]
            this.y = y - location[1]
            pressure = 1f
            size = 1f
            if (scroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, scroll)
        })
        val source = if (generic) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        val event = MotionEvent.obtain(if (generic) time else downTime, time, action, 1, properties, coords, 0, 0, 1f, 1f, 0, 0, source, 0)
        return try {
            if (generic) view.dispatchGenericMotionEvent(event) else view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    /** The laser resting on the panel, as a mouse hovering, so keys and buttons light under it. Null: it left. */
    fun hover(at: Pair<Float, Float>?) {
        cursor = at
        if (target != null) return
        val now = SystemClock.uptimeMillis()
        val root = at?.let { (x, y) -> rootAt(x, y) }
        if (root !== hovering) endHover(now)
        if (root == null || at == null) return
        if (hovering == null) send(root, MotionEvent.ACTION_HOVER_ENTER, at.first, at.second, now, generic = true)
        send(root, MotionEvent.ACTION_HOVER_MOVE, at.first, at.second, now, generic = true)
        hovering = root
        hoverAt = at
    }

    private fun endHover(now: Long) {
        hovering?.let { send(it, MotionEvent.ACTION_HOVER_EXIT, hoverAt.first, hoverAt.second, now, generic = true) }
        hovering = null
    }

    fun pointer(event: XrPointerEvent) {
        val now = SystemClock.uptimeMillis()
        when (event) {
            is XrPointerEvent.Down -> {
                if (event.hand in touches) return
                touches[event.hand] = event.x to event.y
                if (touches.size == 1) {
                    endHover(now)
                    downTime = now
                    target = rootAt(event.x, event.y)
                    sendTouches(MotionEvent.ACTION_DOWN, now)
                } else sendTouches(indexed(MotionEvent.ACTION_POINTER_DOWN, event.hand), now)
            }
            is XrPointerEvent.Move -> {
                if (event.hand !in touches) return
                touches[event.hand] = event.x to event.y
                sendTouches(MotionEvent.ACTION_MOVE, now)
            }
            is XrPointerEvent.Up -> {
                if (event.hand !in touches) return
                touches[event.hand] = event.x to event.y
                if (touches.size > 1) {
                    sendTouches(indexed(MotionEvent.ACTION_POINTER_UP, event.hand), now)
                    touches -= event.hand
                } else {
                    sendTouches(MotionEvent.ACTION_UP, now)
                    touches.clear()
                    target = null
                    hover(cursor)
                }
            }
            is XrPointerEvent.Cancel -> {
                if (event.hand !in touches) return
                sendTouches(MotionEvent.ACTION_CANCEL, now)
                touches.clear()
                target = null
            }
            is XrPointerEvent.Scroll -> rootAt(event.x, event.y)?.let {
                send(it, MotionEvent.ACTION_SCROLL, event.x, event.y, now, generic = true, scroll = event.amount)
            }
            else -> Unit
        }
    }
}
