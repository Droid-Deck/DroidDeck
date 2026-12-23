package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import kotlin.math.abs

object PointerCapture {
    fun accepts(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)

    fun isTouchpad(event: MotionEvent): Boolean = event.isFromSource(InputDevice.SOURCE_TOUCHPAD)

    /**
     * Whether the session may capture the mouse for relative motion. A split-screen window on the phone shares the
     * screen with another app; a window on a desktop display (DeX, Android desktop windowing) is driven by the mouse
     * alone, and uncaptured the pointer reaches the screen edges, where the desktop shows its bars.
     */
    fun relativeAllowed(multiWindow: Boolean, desktopDisplay: Boolean): Boolean = !multiWindow || desktopDisplay

    fun delta(event: MotionEvent): FloatArray {
        var dx = event.x
        var dy = event.y
        for (i in 0 until event.historySize) {
            dx += event.getHistoricalX(i)
            dy += event.getHistoricalY(i)
        }
        return floatArrayOf(dx, dy)
    }

    /** How far a captured mouse moved over all of the event's samples, unlike [delta], which nets them out. */
    fun travel(event: MotionEvent): Float {
        var distance = abs(event.x) + abs(event.y)
        for (i in 0 until event.historySize) distance += abs(event.getHistoricalX(i)) + abs(event.getHistoricalY(i))
        return distance
    }

    fun touchpadScale(unitsPerMm: Float, padWidth: Float, pixelsPerMm: Float, screenWidth: Int): Float = when {
        unitsPerMm > 0f && pixelsPerMm > 0f -> pixelsPerMm / unitsPerMm
        padWidth > 0f && screenWidth > 0 -> screenWidth / padWidth
        else -> 1f
    }

    fun touchpadScale(event: MotionEvent, pixelsPerMm: Float, screenWidth: Int): Float {
        val range = event.device?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD)
        return touchpadScale(range?.resolution ?: 0f, range?.range ?: 0f, pixelsPerMm, screenWidth)
    }

    data class Touchpad(val width: Float, val height: Float, val unitsPerMmX: Float, val unitsPerMmY: Float) {
        val tall: Boolean
            get() = when {
                width <= 0f || height <= 0f -> false
                unitsPerMmX > 0f && unitsPerMmY > 0f -> height / unitsPerMmY > width / unitsPerMmX
                else -> height > width
            }

        fun turn(displayRotation: Int): Int = when {
            !tall -> 0
            displayRotation == Surface.ROTATION_90 -> -90
            displayRotation == Surface.ROTATION_270 -> 90
            else -> 0
        }
    }

    fun touchpad(device: InputDevice?): Touchpad {
        val x = device?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD)
        val y = device?.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD)
        return Touchpad(x?.range ?: 0f, y?.range ?: 0f, x?.resolution ?: 0f, y?.resolution ?: 0f)
    }

    fun turned(event: MotionEvent, turn: Int): MotionEvent {
        val properties = Array(event.pointerCount) { MotionEvent.PointerProperties().also { p -> event.getPointerProperties(it, p) } }
        val samples = event.historySize
        fun coords(sample: Int) = Array(event.pointerCount) { finger ->
            MotionEvent.PointerCoords().also {
                if (sample < samples) event.getHistoricalPointerCoords(finger, sample, it) else event.getPointerCoords(finger, it)
                val x = it.x
                it.x = if (turn < 0) it.y else -it.y
                it.y = if (turn < 0) -x else x
            }
        }
        fun time(sample: Int) = if (sample < samples) event.getHistoricalEventTime(sample) else event.eventTime
        val out = MotionEvent.obtain(event.downTime, time(0), event.action, event.pointerCount, properties, coords(0),
            event.metaState, event.buttonState, event.xPrecision, event.yPrecision, event.deviceId, event.edgeFlags,
            event.source, event.flags)
        for (sample in 1..samples) out.addBatch(time(sample), coords(sample), event.metaState)
        return out
    }
}
