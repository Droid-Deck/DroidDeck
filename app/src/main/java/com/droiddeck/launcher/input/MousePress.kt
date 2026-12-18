package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent

object MousePress {
    enum class Origin { NONE, SOURCE, TOOL, DEVICE }

    fun origin(event: MotionEvent): Origin {
        val index = event.actionIndex.coerceIn(0, event.pointerCount - 1)
        return origin(event.source, event.getToolType(index)) {
            InputDevice.getDevice(event.deviceId)?.takeUnless { it.isVirtual }?.sources ?: 0
        }
    }

    // A mouse press can reach the touch path without its mouse source bits (#4075); its tool type or device still names the mouse.
    internal fun origin(source: Int, toolType: Int, deviceSources: () -> Int): Origin {
        if (has(source, InputDevice.SOURCE_MOUSE) || has(source, InputDevice.SOURCE_TOUCHPAD)) return Origin.SOURCE
        if (toolType == MotionEvent.TOOL_TYPE_MOUSE) return Origin.TOOL
        if (toolType != MotionEvent.TOOL_TYPE_FINGER && toolType != MotionEvent.TOOL_TYPE_UNKNOWN) return Origin.NONE
        val device = deviceSources()
        return if (has(device, InputDevice.SOURCE_MOUSE) && !has(device, InputDevice.SOURCE_TOUCHSCREEN) &&
            !has(device, InputDevice.SOURCE_STYLUS)) Origin.DEVICE else Origin.NONE
    }

    private fun has(sources: Int, source: Int) = sources and source == source
}
