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

    private var activeDeviceId = NO_DEVICE
    private var activeDownTime = NO_DOWN_TIME
    private var retiredDeviceId = NO_DEVICE
    private var retiredDownTime = NO_DOWN_TIME
    private var hasRetiredStream = false
    private var scrolled = false
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private var restX = 0f
    private var restY = 0f

    fun ownsStream(event: MotionEvent): Boolean {
        val deviceId = event.deviceId
        val downTime = event.downTime
        return (active && deviceId == activeDeviceId && downTime == activeDownTime) ||
            (hasRetiredStream && deviceId == retiredDeviceId && downTime == retiredDownTime)
    }

    fun onMotion(event: MotionEvent): Boolean {
        val swipe = isTwoFingerSwipe(event)
        if (!swipe && !active && !hasRetiredStream) return false
        val action = event.actionMasked
        var axisX = 0f
        var axisY = 0f
        if (swipe && action == MotionEvent.ACTION_MOVE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (h in 0 until event.historySize) {
                axisX += event.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0, h)
                axisY += event.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 0, h)
            }
            axisX += event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE)
            axisY += event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE)
        }
        return onSwipeEvent(
            actionMasked = action,
            classification = if (swipe) TWO_FINGER_SWIPE else 0,
            x = event.x,
            y = event.y,
            axisScrollX = axisX,
            axisScrollY = axisY,
            deviceId = event.deviceId,
            downTime = event.downTime,
        )
    }

    internal fun onSwipeEvent(
        actionMasked: Int,
        classification: Int,
        x: Float,
        y: Float,
        axisScrollX: Float = 0f,
        axisScrollY: Float = 0f,
        deviceId: Int = 0,
        downTime: Long = 0L,
    ): Boolean {
        val swipe = classification == TWO_FINGER_SWIPE
        if (hasRetiredStream && deviceId == retiredDeviceId && downTime == retiredDownTime) {
            if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                hasRetiredStream = false
                return true
            }
            if (swipe && actionMasked == MotionEvent.ACTION_MOVE) return true
            if (actionMasked == MotionEvent.ACTION_DOWN) {
                hasRetiredStream = false
            } else {
                if (actionMasked == MotionEvent.ACTION_MOVE) hasRetiredStream = false
                return false
            }
        }
        if (!swipe && !active) return false
        if (!swipe) {
            if (deviceId != activeDeviceId) return false
            when (actionMasked) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (downTime != activeDownTime) return false
                    finish()
                    return true
                }
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    finish()
                    return false
                }
                else -> return false
            }
        }
        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (hasRetiredStream && deviceId == retiredDeviceId) hasRetiredStream = false
                if (active) finish()
                start(deviceId, downTime, x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (active && (deviceId != activeDeviceId || downTime != activeDownTime)) {
                    finish()
                }
                if (!active) {
                    if (hasRetiredStream && deviceId == retiredDeviceId) hasRetiredStream = false
                    start(deviceId, downTime, x, y)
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active && deviceId == activeDeviceId && downTime == activeDownTime) finish()
            }
        }
        return true
    }

    fun cancel() {
        if (active) {
            retiredDeviceId = activeDeviceId
            retiredDownTime = activeDownTime
            hasRetiredStream = true
        }
        finish()
    }

    private fun start(deviceId: Int, downTime: Long, x: Float, y: Float) {
        active = true
        activeDeviceId = deviceId
        activeDownTime = downTime
        scrolled = false
        lastX = x
        lastY = y
        restX = 0f
        restY = 0f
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
        activeDeviceId = NO_DEVICE
        activeDownTime = NO_DOWN_TIME
        scrolled = false
        lastX = Float.NaN
        lastY = Float.NaN
        restX = 0f
        restY = 0f
        if (endDesktop) listener.onScrollEnd()
    }

    companion object {
        internal const val TWO_FINGER_SWIPE = 3
        private const val NO_DEVICE = Int.MIN_VALUE
        private const val NO_DOWN_TIME = Long.MIN_VALUE

        fun isTwoFingerSwipe(event: MotionEvent): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                event.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE
    }
}
