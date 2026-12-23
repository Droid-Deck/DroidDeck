package com.droiddeck.launcher.xr

import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.core.view.doOnPreDraw
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.KeyWindows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AuraXrMenuPresentation private constructor(
    context: Context,
    private val output: VirtualDisplay,
    private val displayCallbacks: MenuDisplayCallbacks,
    private val width: Int,
    private val height: Int,
    private val content: (Context) -> ComposeView,
    private val onKey: (KeyEvent) -> Boolean,
    private val onMotion: (MotionEvent) -> Boolean,
    private val onBack: () -> Unit,
    private val onClosed: () -> Unit,
) : Presentation(context, output.display, R.style.SessionTheme) {
    private val outputLock = Any()
    private var released = false
    @Volatile var detached = false
        private set
    @Volatile var frameReady = false
        private set
    private var closed = false
    private val owner = MenuOwner(onBack)
    private var compose: ComposeView? = null
    private val cursor = MenuCursor()
    private var pointerDownTime = 0L
    private var pointerTarget: View? = null
    private var hoverTarget: View? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.setBackgroundDrawableResource(android.R.color.transparent)
        window?.decorView?.let {
            it.setViewTreeLifecycleOwner(owner)
            it.setViewTreeSavedStateRegistryOwner(owner)
            it.setViewTreeViewModelStoreOwner(owner)
            it.setViewTreeOnBackPressedDispatcherOwner(owner)
        }
        val frame = FrameLayout(context)
        val view = content(context)
        compose = view
        frame.addView(view, FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
        frame.doOnPreDraw {
            if (android.os.Build.VERSION.SDK_INT >= 29 && frame.isHardwareAccelerated) {
                frame.viewTreeObserver.registerFrameCommitCallback { frameReady = true }
            } else {
                frame.post { frameReady = true }
            }
        }
        setCancelable(false)
        setCanceledOnTouchOutside(false)
        setOnDismissListener { close() }
        owner.resume()
        view.requestFocus()
    }

    fun focus(): Boolean = compose?.requestFocus() == true
    fun dispatchKey(event: KeyEvent): Boolean = !closed && onKey(event)
    fun dispatchMotion(event: MotionEvent): Boolean = !closed && onMotion(event)

    internal fun dispatchWindowKey(event: KeyEvent): Boolean =
        !closed && topWindow()?.dispatchKeyEvent(event) == true

    internal fun back() { if (!closed) owner.onBackPressedDispatcher.onBackPressed() }

    private fun topWindow(): View? = KeyWindows.topOn(display.displayId)?.rootView ?: window?.decorView

    fun dispatchPointer(action: Int, x: Float, y: Float): Boolean {
        if (closed || !x.isFinite() || !y.isFinite()) return false
        val px = x.coerceIn(0f, 1f) * (width - 1)
        val py = y.coerceIn(0f, 1f) * (height - 1)
        val now = SystemClock.uptimeMillis()
        val actual = if (action == MotionEvent.ACTION_MOVE && pointerTarget == null) MotionEvent.ACTION_HOVER_MOVE else action
        if (actual == MotionEvent.ACTION_DOWN) {
            pointerDownTime = now
            pointerTarget = topWindow()
        }
        val target = pointerTarget ?: topWindow()
        if (hoverTarget != null && (actual != MotionEvent.ACTION_HOVER_MOVE || target !== hoverTarget)) {
            val previous = hoverTarget!!
            hoverTarget = null
            val location = IntArray(2).also(previous::getLocationOnScreen)
            val exit = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_EXIT,
                px - location[0], py - location[1], 0).apply { source = android.view.InputDevice.SOURCE_MOUSE }
            try { previous.dispatchGenericMotionEvent(exit) } finally { exit.recycle() }
        }
        if (actual == MotionEvent.ACTION_CANCEL && pointerTarget == null) {
            cursor.clear()
            return true
        }
        target ?: return false
        if (actual == MotionEvent.ACTION_HOVER_MOVE) hoverTarget = target
        val location = IntArray(2).also(target::getLocationOnScreen)
        cursor.move(target, px - location[0], py - location[1], action != MotionEvent.ACTION_CANCEL)
        val event = MotionEvent.obtain(pointerDownTime.takeIf { it > 0 } ?: now, now, actual,
            px - location[0], py - location[1], 0).apply {
            source = if (actual == MotionEvent.ACTION_HOVER_MOVE) android.view.InputDevice.SOURCE_MOUSE
                else android.view.InputDevice.SOURCE_TOUCHSCREEN
        }
        return try {
            if (actual == MotionEvent.ACTION_HOVER_MOVE) target.dispatchGenericMotionEvent(event)
            else target.dispatchTouchEvent(event)
        } finally {
            event.recycle()
            if (actual == MotionEvent.ACTION_UP || actual == MotionEvent.ACTION_CANCEL) {
                pointerTarget = null
                pointerDownTime = 0
            }
        }
    }

    fun detachSurface(timeoutMs: Long = 0): Boolean {
        synchronized(outputLock) {
            if (released) return true
            if (!detached) {
                detached = true
                output.surface = null
                // Process any queued resume before accepting a standby pause as acknowledgment.
                displayCallbacks.whenPaused {
                    Handler(Looper.getMainLooper()).post {
                        close()
                        releaseDisplay()
                    }
                }
                callbackHandler.post { displayCallbacks.beginDetach() }
            }
        }
        if (displayCallbacks.awaitPaused(timeoutMs)) return true
        if (timeoutMs == 0L) return false
        // Session teardown cannot leave the virtual display attached to a retiring swapchain.
        releaseDisplay()
        return true
    }

    fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (closed) return
        closed = true
        hoverTarget = null
        pointerTarget = null
        val paused = detachSurface()
        cursor.clear()
        owner.destroy()
        compose?.disposeComposition()
        compose = null
        dismiss()
        if (paused) releaseDisplay()
        onClosed()
    }

    private fun releaseDisplay() {
        synchronized(outputLock) {
            if (!released) { output.release(); released = true }
        }
    }

    companion object {
        private val callbackHandler by lazy {
            Handler(HandlerThread("xr-menu-display").apply { start() }.looper)
        }

        internal fun create(
            context: Context, surface: Surface, width: Int, height: Int,
            content: (Context) -> ComposeView,
            onKey: (KeyEvent) -> Boolean, onMotion: (MotionEvent) -> Boolean,
            onBack: () -> Unit, onClosed: () -> Unit,
        ): AuraXrMenuPresentation {
            check(Looper.myLooper() == Looper.getMainLooper())
            require(width > 0 && height > 0 && surface.isValid)
            val manager = context.getSystemService(DisplayManager::class.java)
            val callbacks = MenuDisplayCallbacks()
            val output = requireNotNull(manager.createVirtualDisplay("DroidDeck XR menu", width, height,
                240, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY, callbacks, callbackHandler))
            return try {
                AuraXrMenuPresentation(context, output, callbacks, width, height, content, onKey, onMotion, onBack, onClosed)
            } catch (error: Throwable) {
                output.release()
                throw error
            }
        }
    }
}

internal class MenuDisplayCallbacks : VirtualDisplay.Callback() {
    private val paused = CountDownLatch(1)
    private var detaching = false
    private var displayPaused = false

    private var completion: (() -> Unit)? = null

    @Synchronized fun whenPaused(action: () -> Unit) {
        if (paused.count == 0L) action() else completion = action
    }

    @Synchronized fun beginDetach() {
        detaching = true
        if (displayPaused) acknowledge()
    }

    private fun acknowledge() {
        paused.countDown()
        val done = completion
        completion = null
        done?.invoke()
    }

    @Synchronized override fun onPaused() {
        displayPaused = true
        if (detaching) acknowledge()
    }

    @Synchronized override fun onResumed() { displayPaused = false }
    @Synchronized override fun onStopped() { acknowledge() }

    fun awaitPaused(timeoutMs: Long): Boolean = try {
        paused.await(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}

internal class MenuOwner(onBack: () -> Unit) : LifecycleOwner, SavedStateRegistryOwner,
    ViewModelStoreOwner, OnBackPressedDispatcherOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
    override val viewModelStore = ViewModelStore()
    override val onBackPressedDispatcher = OnBackPressedDispatcher(onBack)

    init { saved.performRestore(null); registry.currentState = Lifecycle.State.CREATED }
    fun resume() { registry.currentState = Lifecycle.State.RESUMED }
    fun destroy() { registry.currentState = Lifecycle.State.DESTROYED; viewModelStore.clear() }
}

private class MenuCursor : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var root: View? = null
    private var pointerX = 0f
    private var pointerY = 0f
    private var shown = false

    fun move(target: View, x: Float, y: Float, shown: Boolean) {
        if (target !== root) {
            root?.overlay?.remove(this)
            root = target
            target.overlay.add(this)
        }
        setBounds(0, 0, target.width, target.height)
        pointerX = x; pointerY = y; this.shown = shown
        invalidateSelf()
    }

    fun clear() { root?.overlay?.remove(this); root = null }

    override fun draw(canvas: Canvas) {
        if (!shown) return
        val density = root?.resources?.displayMetrics?.density ?: 1f
        paint.color = Color.BLACK
        canvas.drawCircle(pointerX, pointerY, 7f * density, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(pointerX, pointerY, 5f * density, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
