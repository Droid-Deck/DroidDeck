package com.droiddeck.launcher.ui

import android.app.Activity
import android.app.Presentation
import android.graphics.Color
import android.os.Build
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
    private val sessionHeight: Int,
) : Presentation(activity, display) {
    val surfaceView = SurfaceView(getContext())
    val holder: SurfaceHolder get() = surfaceView.holder

    val hz: Float get() = display.mode.refreshRate

    init {
        setCancelable(false)
        setCanceledOnTouchOutside(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        root.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        @Suppress("DEPRECATION")
        window?.decorView?.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        if (!com.droiddeck.launcher.input.DualScreen.builtIn(display)) {
            val best = MonitorMode.preferred(display)
            window?.attributes = window?.attributes?.apply { preferredDisplayModeId = best.modeId }
            if (Build.VERSION.SDK_INT >= 30) window?.setPreferMinimalPostProcessing(true)
            MonitorMode.bufferSize(best, sessionHeight)?.let { (w, h) -> surfaceView.holder.setFixedSize(w, h) }
            android.util.Log.i("BottomGameScreen", "monitor ${display.name}: ${MonitorMode.label(display.mode)} -> ${MonitorMode.label(best)}, " +
                "modes ${display.supportedModes.joinToString { MonitorMode.label(it) }}")
        }
        surfaceView.setOnTouchListener { _, event -> onTouch(event) }
        surfaceView.holder.addCallback(callback)
    }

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
    ): Boolean = requested && activityStarted && !sessionEnded && !inPip && !glassesOutput && bottomScreenFree
}

object MonitorMode {
    private const val SMOOTH_HZ = 60f
    private const val MAX_BUFFER_HEIGHT = 1440

    // Monitors often default to 4K@30, or to 60 Hz below their fastest rate: keep the current resolution at its
    // fastest rate, and change resolution only when it cannot reach 60 Hz.
    fun preferred(display: Display): Display.Mode {
        val current = display.mode
        val fastest = display.supportedModes.maxOfOrNull { it.refreshRate } ?: return current
        val smooth = display.supportedModes.filter { it.refreshRate >= minOf(fastest, SMOOTH_HZ) - 1f }
        return smooth.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate }
            ?: smooth.maxWithOrNull(
                compareBy<Display.Mode> { it.physicalWidth.toLong() * it.physicalHeight }.thenBy { Math.round(it.refreshRate) }
            ) ?: current
    }

    // Compositing above 1440 lines costs more GPU than the system scaler; a taller explicit session keeps its size.
    fun bufferSize(mode: Display.Mode, sessionHeight: Int): Pair<Int, Int>? {
        val w = mode.physicalWidth
        val h = mode.physicalHeight
        if (w <= 0 || h <= MAX_BUFFER_HEIGHT) return null
        val height = maxOf(sessionHeight, MAX_BUFFER_HEIGHT).coerceAtMost(h)
        return if (height == h) null else (w.toLong() * height / h).toInt() to height
    }

    fun label(m: Display.Mode): String =
        "${m.physicalWidth}x${m.physicalHeight}@${"%.2f".format(java.util.Locale.ROOT, m.refreshRate)}"
}
