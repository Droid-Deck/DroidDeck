package com.droiddeck.launcher.ui

import android.app.Activity
import android.app.Presentation
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout

class BottomGameScreen(
    private val activity: Activity,
    display: Display,
    private val callback: SurfaceHolder.Callback,
    private val onTouch: (MotionEvent) -> Boolean,
    private val onHover: (MotionEvent) -> Boolean,
    private val touchFilter: (MotionEvent) -> Boolean,
) : Presentation(activity, display) {
    val surfaceView = SurfaceView(getContext()).apply { defaultFocusHighlightEnabled = false }
    val holder: SurfaceHolder get() = surfaceView.holder

    val hz: Float get() = display.mode.refreshRate

    init {
        setCancelable(false)
        setCanceledOnTouchOutside(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            defaultFocusHighlightEnabled = false
        }
        root.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        window?.decorView?.defaultFocusHighlightEnabled = false
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        @Suppress("DEPRECATION")
        window?.decorView?.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        surfaceView.setOnTouchListener { _, event -> onTouch(event) }
        surfaceView.holder.addCallback(callback)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = touchFilter(event)

    fun deliverTouch(event: MotionEvent): Boolean = super.dispatchTouchEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        activity.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        onHover(event) || activity.dispatchGenericMotionEvent(event) || super.dispatchGenericMotionEvent(event)
}

object GameScreenSwap {
    fun wanted(
        requested: Boolean,
        activityStarted: Boolean,
        sessionEnded: Boolean,
        inPip: Boolean,
        glassesOutput: Boolean,
        bottomScreenFree: Boolean,
        gameOnMonitor: Boolean = false,
    ): Boolean = requested && (activityStarted || gameOnMonitor) && !sessionEnded && !inPip && !glassesOutput && bottomScreenFree

    /**
     * Whether the panel left on the session's own screen takes the mouse and keyboard shortcuts from the game.
     * A built-in second screen is held in the hands with the panel, so its pointer stays with Android; a monitor is
     * driven only by the mouse, so the game captures it there, unless the panel is a desktop the mouse also works.
     */
    fun panelOwnsInput(gameOnOtherScreen: Boolean, otherScreenBuiltIn: Boolean, panelIsDesktop: Boolean = false): Boolean =
        gameOnOtherScreen && (otherScreenBuiltIn || panelIsDesktop)
}
