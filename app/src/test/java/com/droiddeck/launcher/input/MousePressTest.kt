package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.InputDeviceBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class MousePressTest {
    private val mouseSources = InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_KEYBOARD
    private val touchscreenSources = InputDevice.SOURCE_TOUCHSCREEN

    @Test fun aMouseSourceIsTheMouse() {
        assertEquals(MousePress.Origin.SOURCE, MousePress.origin(InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE) { 0 })
        assertEquals(MousePress.Origin.SOURCE, MousePress.origin(InputDevice.SOURCE_TOUCHPAD, MotionEvent.TOOL_TYPE_FINGER) { 0 })
    }

    @Test fun aTouchscreenPressWithTheMouseToolIsTheMouse() {
        assertEquals(MousePress.Origin.TOOL,
            MousePress.origin(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_MOUSE) { touchscreenSources })
    }

    @Test fun aFingerPressFromAMouseDeviceIsTheMouse() {
        assertEquals(MousePress.Origin.DEVICE,
            MousePress.origin(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER) { mouseSources })
    }

    @Test fun aFingerOnTheTouchscreenStaysATouch() {
        assertEquals(MousePress.Origin.NONE,
            MousePress.origin(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER) { touchscreenSources })
        assertEquals(MousePress.Origin.NONE,
            MousePress.origin(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER) { touchscreenSources or InputDevice.SOURCE_MOUSE })
        assertEquals(MousePress.Origin.NONE, MousePress.origin(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER) { 0 })
    }

    @Test fun aPenIsNeverTheMouse() {
        var asked = false
        assertEquals(MousePress.Origin.NONE,
            MousePress.origin(InputDevice.SOURCE_STYLUS, MotionEvent.TOOL_TYPE_STYLUS) { asked = true; mouseSources })
        assertEquals(false, asked)
        assertEquals(MousePress.Origin.NONE,
            MousePress.origin(InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER) { mouseSources or InputDevice.SOURCE_STYLUS })
    }

    @Test fun theEventsDeviceIsLookedUp() {
        val inputManager = ApplicationProvider.getApplicationContext<Context>().getSystemService(InputManager::class.java)
        shadowOf(inputManager).addInputDevice(InputDeviceBuilder.newBuilder().setId(91).setName("USB mouse")
            .setDescriptor("usb-mouse").setSources(mouseSources).build())
        shadowOf(inputManager).addInputDevice(InputDeviceBuilder.newBuilder().setId(4).setName("touchscreen")
            .setDescriptor("touchscreen").setSources(touchscreenSources).build())
        assertEquals(MousePress.Origin.DEVICE, press(91, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER))
        assertEquals(MousePress.Origin.NONE, press(4, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER))
        assertEquals(MousePress.Origin.TOOL, press(4, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_MOUSE))
        assertEquals(MousePress.Origin.NONE, press(77, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER))
    }

    private fun press(deviceId: Int, source: Int, toolType: Int): MousePress.Origin {
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; this.toolType = toolType })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 10f; y = 20f })
        val event = MotionEvent.obtain(1, 1, MotionEvent.ACTION_DOWN, 1, properties, coords, 0,
            MotionEvent.BUTTON_PRIMARY, 1f, 1f, deviceId, 0, source, 0)
        return try { MousePress.origin(event) } finally { event.recycle() }
    }
}
