package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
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
    @Test fun aFullscreenSessionOrADesktopWindowCapturesTheMouse() {
        assertTrue(PointerCapture.relativeAllowed(multiWindow = false, desktopDisplay = false))
        assertTrue(PointerCapture.relativeAllowed(multiWindow = false, desktopDisplay = true))
        assertTrue(PointerCapture.relativeAllowed(multiWindow = true, desktopDisplay = true))
    }

    @Test fun aSplitScreenWindowOnThePhoneLeavesTheMouseAlone() {
        assertFalse(PointerCapture.relativeAllowed(multiWindow = true, desktopDisplay = false))
    }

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

    @Test fun touchpadTravelMatchesTheSameDistanceOnScreen() {
        assertEquals(0.5f, PointerCapture.touchpadScale(unitsPerMm = 20f, padWidth = 2000f, pixelsPerMm = 10f, screenWidth = 1920), 0.001f)
    }

    @Test fun aTouchpadWithoutAResolutionSpansTheScreen() {
        assertEquals(1.92f, PointerCapture.touchpadScale(unitsPerMm = 0f, padWidth = 1000f, pixelsPerMm = 10f, screenWidth = 1920), 0.001f)
    }

    @Test fun aTouchpadWithoutARangeKeepsItsUnits() {
        assertEquals(1f, PointerCapture.touchpadScale(unitsPerMm = 0f, padWidth = 0f, pixelsPerMm = 10f, screenWidth = 1920), 0.001f)
    }

    @Test fun aTallTouchpadFollowsTheTurnedDisplay() {
        val tall = PointerCapture.Touchpad(1000f, 2000f, 20f, 20f)
        assertEquals(listOf(0, -90, 0, 90), (0..3).map(tall::turn))
        assertArrayEquals(floatArrayOf(10f, 0f), moved(tall, Surface.ROTATION_90, 0f, 10f), 0.001f)
        assertArrayEquals(floatArrayOf(0f, -10f), moved(tall, Surface.ROTATION_90, 10f, 0f), 0.001f)
        assertArrayEquals(floatArrayOf(-10f, 0f), moved(tall, Surface.ROTATION_270, 0f, 10f), 0.001f)
        assertArrayEquals(floatArrayOf(0f, 10f), moved(tall, Surface.ROTATION_270, 10f, 0f), 0.001f)
        assertArrayEquals(floatArrayOf(10f, 0f), moved(tall, Surface.ROTATION_0, 10f, 0f), 0.001f)
        assertArrayEquals(floatArrayOf(10f, 0f), moved(tall, Surface.ROTATION_180, 10f, 0f), 0.001f)
    }

    @Test fun wideSquareAndUnknownTouchpadsStayAsTheyAre() {
        val pads = listOf(
            PointerCapture.Touchpad(2000f, 1000f, 20f, 20f),
            PointerCapture.Touchpad(2000f, 1000f, 0f, 0f),
            PointerCapture.Touchpad(1000f, 1000f, 20f, 20f),
            PointerCapture.Touchpad(1000f, 1000f, 0f, 0f),
            PointerCapture.Touchpad(0f, 0f, 0f, 0f),
            PointerCapture.Touchpad(0f, 2000f, 0f, 20f),
            PointerCapture.touchpad(null),
        )
        for (pad in pads) for (rotation in 0..3) assertEquals("$pad at $rotation", 0, pad.turn(rotation))
    }

    @Test fun aTouchpadsMillimetresDecideOverItsUnits() {
        assertFalse(PointerCapture.Touchpad(1000f, 2000f, 10f, 40f).tall)
        assertTrue(PointerCapture.Touchpad(2000f, 1000f, 40f, 10f).tall)
        assertTrue(PointerCapture.Touchpad(1000f, 2000f, 10f, 0f).tall)
    }

    @Test fun everyFingerOfATurnedTouchpadKeepsItsIdentityAndTurns() {
        val properties = Array(2) { MotionEvent.PointerProperties().apply { id = it * 3 + 1; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(2) { MotionEvent.PointerCoords().apply { x = 100f + it * 200f; y = 200f } }
        val down = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val event = MotionEvent.obtain(5L, 9L, down, 2, properties, coords, 0, MotionEvent.BUTTON_PRIMARY, 1f, 1f, 7, 0,
            InputDevice.SOURCE_TOUCHPAD, 0)
        val turned = PointerCapture.turned(event, -90)
        assertEquals(listOf(200f, 200f), (0..1).map(turned::getX))
        assertEquals(listOf(-100f, -300f), (0..1).map(turned::getY))
        assertEquals(listOf(1, 4), (0..1).map(turned::getPointerId))
        assertEquals(MotionEvent.ACTION_POINTER_DOWN, turned.actionMasked)
        assertEquals(1, turned.actionIndex)
        assertEquals(listOf(5L, 9L), listOf(turned.downTime, turned.eventTime))
        assertEquals(MotionEvent.BUTTON_PRIMARY, turned.buttonState)
        assertTrue(PointerCapture.isTouchpad(turned))
    }

    @Test fun aTurnedTouchpadKeepsEveryBatchedSample() {
        val wide = batched { along, across -> along to across }
        val tall = batched { along, across -> -across to along }
        val turned = PointerCapture.turned(tall, -90)
        assertEquals(2, turned.historySize)
        for (finger in 0..1) {
            for (sample in 0..1) {
                assertEquals(wide.getHistoricalX(finger, sample), turned.getHistoricalX(finger, sample), 0.001f)
                assertEquals(wide.getHistoricalY(finger, sample), turned.getHistoricalY(finger, sample), 0.001f)
            }
            assertEquals(wide.getX(finger), turned.getX(finger), 0.001f)
            assertEquals(wide.getY(finger), turned.getY(finger), 0.001f)
        }
        assertEquals(listOf(10L, 14L), (0..1).map(turned::getHistoricalEventTime))
        assertEquals(18L, turned.eventTime)
    }

    private fun batched(place: (Float, Float) -> Pair<Float, Float>): MotionEvent {
        val properties = Array(2) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun coords(step: Int) = Array(2) { finger ->
            val (px, py) = place(100f + finger * 50f + step * 7f, 300f + finger * 20f - step * 3f)
            MotionEvent.PointerCoords().apply { x = px; y = py }
        }
        return MotionEvent.obtain(5L, 10L, MotionEvent.ACTION_MOVE, 2, properties, coords(0), 0, 0, 1f, 1f, 7, 0,
            InputDevice.SOURCE_TOUCHPAD, 0).apply {
            addBatch(14L, coords(1), 0)
            addBatch(18L, coords(2), 0)
        }
    }

    private fun moved(pad: PointerCapture.Touchpad, rotation: Int, dx: Float, dy: Float): FloatArray {
        val event = event(MotionEvent.ACTION_MOVE, InputDevice.SOURCE_TOUCHPAD, dx, dy)
        val turn = pad.turn(rotation)
        val out = if (turn == 0) event else PointerCapture.turned(event, turn)
        return floatArrayOf(out.x, out.y)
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
