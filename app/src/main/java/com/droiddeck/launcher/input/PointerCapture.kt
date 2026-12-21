package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import kotlin.math.abs

object PointerCapture {
    fun accepts(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)

    fun isTouchpad(event: MotionEvent): Boolean = event.isFromSource(InputDevice.SOURCE_TOUCHPAD)

    fun isMouse(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_TOUCHPAD)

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
}
