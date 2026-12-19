package com.droiddeck.launcher.input

import android.os.Build
import android.view.MotionEvent

/**
 * Translates Android 14+ hardware trackpad two-finger swipe streams
 * ([MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE]) into guest scroll/wheel input instead of
 * letting `ACTION_MOVE` fall through as cursor motion.
 */
class TrackpadTwoFingerScroll(private val listener: Listener) {
    interface Listener {
        fun onScroll(dx: Float, dy: Float)
        fun onScrollEnd()
        fun onWheel(steps: Int, horizontal: Boolean)
    }

    var desktop = false
    var active = false
        private set

    private var scrolled = false
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private var restX = 0f
    private var restY = 0f

    fun onMotion(event: MotionEvent): Boolean {
        val swipe = isTwoFingerSwipe(event)
        if (!swipe && !active) return false
        val action = event.actionMasked
        if (!swipe) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                finish()
                return true
            }
            cancel()
            return false
        }
        var axisX = 0f
        var axisY = 0f
        if (action == MotionEvent.ACTION_MOVE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (h in 0 until event.historySize) {
                axisX += event.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, h)
                axisY += event.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, h)
            }
            axisX += event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE)
            axisY += event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE)
        }
        return onSwipeEvent(action, TWO_FINGER_SWIPE, event.x, event.y, axisX, axisY)
    }

    internal fun onSwipeEvent(
        actionMasked: Int,
        classification: Int,
        x: Float,
        y: Float,
        axisScrollX: Float = 0f,
        axisScrollY: Float = 0f,
    ): Boolean {
        val swipe = classification == TWO_FINGER_SWIPE
        if (!swipe && !active) return false
        if (!swipe) {
            if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                finish()
                return true
            }
            cancel()
            return false
        }
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (active) finish()
                active = true
                scrolled = false
                lastX = x
                lastY = y
                restX = 0f
                restY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                if (!active) {
                    active = true
                    scrolled = false
                    lastX = x
                    lastY = y
                    restX = 0f
                    restY = 0f
                }
                val dx: Float
                val dy: Float
                if (axisScrollX != 0f || axisScrollY != 0f) {
                    dx = axisScrollX
                    dy = axisScrollY
                } else if (!lastX.isNaN() && !lastY.isNaN()) {
                    // Android synthesizes a fake single-finger drag for two-finger swipes, so
                    // upward motion (decreasing Y) scrolls down, matching TouchpadGestures.
                    dx = lastX - x
                    dy = lastY - y
                } else {
                    dx = 0f
                    dy = 0f
                }
                lastX = x
                lastY = y
                emit(dx, dy)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finish()
        }
        return true
    }

    fun cancel() {
        finish()
    }

    private fun emit(dx: Float, dy: Float) {
        if (dx == 0f && dy == 0f) return
        scrolled = true
        if (desktop) {
            listener.onScroll(dx, dy)
            return
        }
        restX += dx
        restY += dy
        val stepsY = (restY / TouchTiming.SCROLL_STEP_PX).toInt()
        if (stepsY != 0) {
            restY -= stepsY * TouchTiming.SCROLL_STEP_PX
            listener.onWheel(stepsY, horizontal = false)
        }
        val stepsX = (restX / TouchTiming.SCROLL_STEP_PX).toInt()
        if (stepsX != 0) {
            restX -= stepsX * TouchTiming.SCROLL_STEP_PX
            listener.onWheel(stepsX, horizontal = true)
        }
    }

    private fun finish() {
        val endDesktop = active && desktop && scrolled
        active = false
        scrolled = false
        lastX = Float.NaN
        lastY = Float.NaN
        restX = 0f
        restY = 0f
        if (endDesktop) listener.onScrollEnd()
    }

    companion object {
        internal const val TWO_FINGER_SWIPE = 3

        fun isTwoFingerSwipe(event: MotionEvent): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                event.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE
    }
}
