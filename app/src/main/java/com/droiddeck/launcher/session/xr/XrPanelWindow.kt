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
    surface: Surface,
    width: Int,
    height: Int,
    private val content: @Composable () -> Unit,
) {
    private val owner = PanelOwner()
    private val textInput = TextInputService(XrTextInput())
    private val display: VirtualDisplay = context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
        "DroidDeck XR panel", width, height, XrUnits.DPI, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
    )
    private val presentation = PanelPresentation(context, display.display)
    private var downTime = 0L
    private var target: View? = null

    init {
        presentation.show()
    }

    val displayId: Int get() = display.display.displayId

    fun resize(surface: Surface, width: Int, height: Int) {
        display.surface = surface
        display.resize(width, height, XrUnits.DPI)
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
                owner.own(this)
                setContent {
                    CompositionLocalProvider(
                        LocalPresentationWindow provides true,
                        LocalTextInputService provides textInput,
                    ) { content() }
                }
            }
            val frame = FrameLayout(context).apply {
                addView(compose, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            setContentView(frame)
            window?.decorView?.let(owner::own)
        }
    }

    /** The topmost window on this panel's display under the point, so popups and dialogs get the input. */
    private fun rootAt(x: Float, y: Float): View? {
        val roots = WindowInspector.getGlobalWindowViews().filter { it.isAttachedToWindow && it.display?.displayId == displayId && it.isShown }
        val location = IntArray(2)
        return roots.lastOrNull { root ->
            root.getLocationOnScreen(location)
            x >= location[0] && y >= location[1] && x < location[0] + root.width && y < location[1] + root.height
        } ?: roots.lastOrNull()
    }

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

    fun pointer(event: XrPointerEvent) {
        val now = SystemClock.uptimeMillis()
        when (event) {
            is XrPointerEvent.Down -> {
                downTime = now
                target = rootAt(event.x, event.y)?.also { send(it, MotionEvent.ACTION_DOWN, event.x, event.y, now, generic = false) }
            }
            is XrPointerEvent.Move -> target?.let { send(it, MotionEvent.ACTION_MOVE, event.x, event.y, now, generic = false) }
            is XrPointerEvent.Up -> {
                target?.let { send(it, MotionEvent.ACTION_UP, event.x, event.y, now, generic = false) }
                target = null
            }
            is XrPointerEvent.Cancel -> {
                target?.let { send(it, MotionEvent.ACTION_CANCEL, 0f, 0f, now, generic = false) }
                target = null
            }
            is XrPointerEvent.Scroll -> rootAt(event.x, event.y)?.let {
                send(it, MotionEvent.ACTION_SCROLL, event.x, event.y, now, generic = true, scroll = event.amount)
            }
            else -> Unit
        }
    }
}
