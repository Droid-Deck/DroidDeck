package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PointerCaptureTest {
    @Test fun aCapturedMouseReportsItsPositionAsMovement() {
        val event = event(MotionEvent.ACTION_MOVE, InputDevice.SOURCE_MOUSE_RELATIVE, x = 12f, y = -7f)
        try {
            assertTrue(PointerCapture.accepts(event))
            assertFalse(PointerCapture.isTouchpad(event))
            assertArrayEquals(floatArrayOf(12f, -7f), PointerCapture.delta(event), 0.001f)
        } finally {
            event.recycle()
        }
    }

    @Test fun batchedMouseSamplesAddUp() {
        val event = event(MotionEvent.ACTION_MOVE, InputDevice.SOURCE_MOUSE_RELATIVE, x = 3f, y = -5f)
        try {
            event.addBatch(1L, arrayOf(MotionEvent.PointerCoords().apply { x = 2f; y = 4f }), 0)
            assertArrayEquals(floatArrayOf(5f, -1f), PointerCapture.delta(event), 0.001f)
        } finally {
            event.recycle()
        }
    }

    @Test fun motionThatCancelsOutWithinABatchStillTravels() {
        val event = event(MotionEvent.ACTION_MOVE, InputDevice.SOURCE_MOUSE_RELATIVE, x = 60f, y = 0f)
        try {
            event.addBatch(1L, arrayOf(MotionEvent.PointerCoords().apply { x = -60f; y = 0f }), 0)
            assertArrayEquals(floatArrayOf(0f, 0f), PointerCapture.delta(event), 0.001f)
            assertEquals(120f, PointerCapture.travel(event), 0.001f)
        } finally {
            event.recycle()
        }
    }

    @Test fun aCapturedTouchpadIsACapturedPointer() {
        val event = event(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_TOUCHPAD, x = 800f, y = 400f)
        try {
            assertTrue(PointerCapture.accepts(event))
            assertTrue(PointerCapture.isTouchpad(event))
        } finally {
            event.recycle()
        }
    }

    @Test fun anUncapturedMouseIsNotACapturedPointer() {
        val event = event(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_MOUSE, x = 12f, y = -7f)
        try {
            assertFalse(PointerCapture.accepts(event))
        } finally {
            event.recycle()
        }
    }

    @Test fun aHoveringMouseOrTouchpadDrivesThePointer() {
        listOf(
            event(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_MOUSE, x = 640f, y = 360f),
            event(MotionEvent.ACTION_BUTTON_PRESS, InputDevice.SOURCE_MOUSE, x = 640f, y = 360f),
            event(MotionEvent.ACTION_SCROLL, InputDevice.SOURCE_MOUSE, x = 640f, y = 360f),
            event(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_TOUCHPAD, x = 640f, y = 360f),
        ).forEach { event ->
            try {
                assertTrue(PointerCapture.isMouse(event))
            } finally {
                event.recycle()
            }
        }
    }

    @Test fun touchesPensControllersAndCapturedMiceAreNotAHoveringMouse() {
        listOf(
            InputDevice.SOURCE_TOUCHSCREEN,
            InputDevice.SOURCE_STYLUS,
            InputDevice.SOURCE_JOYSTICK,
            InputDevice.SOURCE_MOUSE_RELATIVE,
        ).forEach { source ->
            val event = event(MotionEvent.ACTION_MOVE, source, x = 640f, y = 360f)
            try {
                assertFalse(PointerCapture.isMouse(event))
            } finally {
                event.recycle()
            }
        }
    }

    @Test fun touchpadTravelMatchesTheSameDistanceOnScreen() {
        assertEquals(0.5f, PointerCapture.touchpadScale(unitsPerMm = 20f, padWidth = 2000f, pixelsPerMm = 10f, screenWidth = 1920), 0.001f)
    }

    @Test fun aTouchpadWithoutAResolutionSpansTheScreen() {
        assertEquals(1.92f, PointerCapture.touchpadScale(unitsPerMm = 0f, padWidth = 1000f, pixelsPerMm = 10f, screenWidth = 1920), 0.001f)
    }

    @Test fun aTouchpadWithoutARangeKeepsItsUnits() {
        assertEquals(1f, PointerCapture.touchpadScale(unitsPerMm = 0f, padWidth = 0f, pixelsPerMm = 10f, screenWidth = 1920), 0.001f)
    }

    private fun event(action: Int, source: Int, x: Float, y: Float): MotionEvent {
        val properties = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y })
        return MotionEvent.obtain(0L, 0L, action, 1, properties, coords, 0, 0, 1f, 1f, 0, 0, source, 0)
    }
}
