package com.droiddeck.launcher.ui

import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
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
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.OnScreenControls
import com.droiddeck.launcher.input.OnScreenLayout
import com.droiddeck.launcher.session.HingeWatcher
import com.droiddeck.launcher.session.SessionDisplay
import com.droiddeck.launcher.session.SessionPrefs

/** Keeps the launcher above the fold and puts a gamepad that drives it below. */
internal class FoldMenus(private val activity: FrontEndActivity, scroll: (View, Float) -> Unit) {
    var menuHeight by mutableIntStateOf(0)
        private set
    private val handler = Handler(Looper.getMainLooper())
    private val hinge = HingeWatcher(activity) { update() }
    private val decor get() = activity.window.decorView as ViewGroup
    private var pad: PadHost? = null
    private var dismissing = false
    private val keys = PadMenuKeys({ target() }, { root, event ->
        if (root === decor) activity.dispatchKeyEvent(event) else root.isAttachedToWindow && root.dispatchKeyEvent(event)
    }, scroll)
    private val overlays = HashMap<View, Overlay>()

    init {
        activity.window.decorView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) handler.post { update() }
        }
    }

    fun start() { hinge.start(); reloadLayout(); update() }

    fun stop() { hinge.stop(); keys.release() }

    fun reloadLayout() { pad?.reloadLayout() }

    fun update() {
        val split = split()
        if (split == null && pad == null) return
        val height = split?.gameHeight ?: 0
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        val below = if (split == null) 0 else decor.height - split.gameHeight
        if (content.paddingBottom != below) content.setPadding(0, 0, 0, below)
        menuHeight = height
        if (split == null) {
            pad?.let { keys.release(); decor.removeView(it) }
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
        if (!SessionPrefs.menuControls(activity).allows(width, height) ||
            activity.resources.configuration.smallestScreenWidthDp < SessionDisplay.UNFOLDED_MIN_DP) return null
        val top = SessionDisplay.unfoldedGameHeight(width, height)
        return SessionDisplay.HalfFold(top, height - top)
    }

    private inner class PadHost : FrameLayout(activity) {
        private val controls = OnScreenControls(activity, null, OnScreenLayout.Dock(portrait = false, grips = false)).also {
            it.inputSurface.onInput = { element, x, y, cancelled -> keys.input(element, x, y, cancelled); true }
        }

        fun reloadLayout() = controls.updateLayout(InputLibraries.read(activity).activeLayout(false, InputRole.PRIMARY, null))

        init {
            setBackgroundColor(Color.BLACK)
            isFocusable = false
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            reloadLayout()
            addView(controls, LayoutParams(-1, -1))
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) keys.keepFocus()
            super.dispatchTouchEvent(event)
            return true
        }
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
            if (root.height > menuHeight) next.height = menuHeight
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
                keys.tap(overlay, KeyEvent.KEYCODE_BACK)
            }
        }
        return dismissing
    }
}
