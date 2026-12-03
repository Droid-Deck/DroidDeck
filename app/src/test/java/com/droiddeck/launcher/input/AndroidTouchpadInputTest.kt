package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE)
class AndroidTouchpadInputTest {
    private data class Move(val x: Float, val y: Float, val relative: Boolean, val time: Long)
    private class Output : AndroidTouchpadInput.Output {
        var time = 0L
        val moves = mutableListOf<Move>()
        val buttons = mutableListOf<Pair<Int, Boolean>>()
        val gestures = mutableListOf<String>()
        override fun eventTime(time: Long) { this.time = time }
        override fun move(x: Float, y: Float, relative: Boolean) { moves += Move(x, y, relative, time) }
        override fun button(code: Int, down: Boolean) { buttons += code to down }
        override fun scroll(dx: Float, dy: Float) { gestures += "scroll:$dx:$dy" }
        override fun scrollEnd(cancelled: Boolean) { gestures += "scrollEnd:$cancelled" }
        override fun pinchBegin(fingers: Int) { gestures += "pinchBegin:$fingers" }
        override fun pinchUpdate(dx: Float, dy: Float, scale: Float) { gestures += "pinch:$dx:$dy:$scale" }
        override fun pinchEnd(cancelled: Boolean) { gestures += "pinchEnd:$cancelled" }
    }
    private val output = Output()
    private val input = AndroidTouchpadInput(output)

    @Test fun rawDownOnlySeedsPositionAndPreservesPhysicalButtons() {
        send(MotionEvent.ACTION_DOWN, buttons = MotionEvent.BUTTON_PRIMARY)
        assertTrue(output.moves.isEmpty())
        assertEquals(listOf(PointerGestures.BTN_LEFT to true), output.buttons)
        send(MotionEvent.ACTION_UP, x = 900f, y = 500f)
        assertTrue(output.moves.isEmpty())
        assertEquals(listOf(PointerGestures.BTN_LEFT to true, PointerGestures.BTN_LEFT to false), output.buttons)
    }

    @Test fun rawHistoryIsDifferencedInOrderWithSampleTimestamps() {
        send(MotionEvent.ACTION_DOWN)
        val event = event(MotionEvent.ACTION_MOVE, 804f, 398f, time = 101)
        try {
            event.addBatch(102, arrayOf(coords(810f, 395f)), 0)
            event.addBatch(103, arrayOf(coords(813f, 393f)), 0)
            assertTrue(input.onEvent(event))
        } finally { event.recycle() }
        assertEquals(listOf(Move(4f, -2f, true, 101), Move(6f, -3f, true, 102),
            Move(3f, -2f, true, 103)), output.moves)
    }

    @Test fun stationaryRawSamplesDoNotMoveThePointer() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE)
        assertTrue(output.moves.isEmpty())
    }

    @Test fun aNewContactNeverUsesThePreviousLiftPosition() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, 810f, 405f)
        send(MotionEvent.ACTION_UP, 1000f, 900f)
        send(MotionEvent.ACTION_DOWN, 20f, 30f)
        send(MotionEvent.ACTION_MOVE, 23f, 28f)
        assertEquals(listOf(Move(10f, 5f, true, 100), Move(3f, -2f, true, 100)), output.moves)
    }

    @Test fun cancelAndConfigurationChangesDiscardLateRawMoves() {
        for (cancel in listOf<() -> Unit>({ input.cancel() }, { input.configure(TouchGestureConfig()) })) {
            send(MotionEvent.ACTION_DOWN)
            cancel()
            send(MotionEvent.ACTION_MOVE, 2000f, 3000f)
            send(MotionEvent.ACTION_UP)
            assertTrue(output.moves.isEmpty())
        }
        send(MotionEvent.ACTION_DOWN, 20f, 30f)
        send(MotionEvent.ACTION_MOVE, 21f, 32f)
        assertEquals(listOf(Move(1f, 2f, true, 100)), output.moves)
    }

    @Test fun androidCancelRequiresAFreshContact() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_CANCEL)
        send(MotionEvent.ACTION_MOVE, 3000f, 4000f)
        assertTrue(output.moves.isEmpty())
        send(MotionEvent.ACTION_DOWN, 100f, 200f)
        send(MotionEvent.ACTION_MOVE, 102f, 203f)
        assertEquals(listOf(Move(2f, 3f, true, 100)), output.moves)
    }

    @Test fun deviceChangesAndRemovalResetTheRawBaseline() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, 5000f, 6000f, device = 2)
        assertTrue(output.moves.isEmpty())
        send(MotionEvent.ACTION_DOWN, 10f, 20f, device = 2)
        input.deviceRemoved(2)
        send(MotionEvent.ACTION_MOVE, 1000f, 2000f, device = 2)
        assertTrue(output.moves.isEmpty())
        send(MotionEvent.ACTION_DOWN, 30f, 40f, device = 2)
        send(MotionEvent.ACTION_MOVE, 32f, 43f, device = 2)
        assertEquals(listOf(Move(2f, 3f, true, 100)), output.moves)
    }

    @Test fun sourceChangesDoNotMixRawPositionsAndRelativeDeltas() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, 4f, -3f, source = InputDevice.SOURCE_MOUSE_RELATIVE)
        send(MotionEvent.ACTION_MOVE, 9000f, 8000f)
        send(MotionEvent.ACTION_DOWN, 10f, 20f)
        send(MotionEvent.ACTION_MOVE, 13f, 22f)
        assertEquals(listOf(Move(4f, -3f, true, 100), Move(3f, 2f, true, 100)), output.moves)
    }

    @Test fun aNonTouchpadSourceReleasesTheOldContact() {
        send(MotionEvent.ACTION_DOWN)
        val mouse = event(MotionEvent.ACTION_HOVER_MOVE, source = InputDevice.SOURCE_MOUSE,
            tool = MotionEvent.TOOL_TYPE_MOUSE)
        try { assertFalse(input.onEvent(mouse)) } finally { mouse.recycle() }
        send(MotionEvent.ACTION_MOVE, 9000f, 8000f)
        assertTrue(output.moves.isEmpty())
    }

    @Test fun pointerIdentityChangesSeedANewBaseline() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, 10f, 20f, pointer = 4)
        send(MotionEvent.ACTION_MOVE, 14f, 18f, pointer = 4)
        assertEquals(listOf(Move(4f, -2f, true, 100)), output.moves)
    }

    @Test fun rawHoverEntersWithoutTeleportingAndResetsOnExit() {
        send(MotionEvent.ACTION_HOVER_ENTER)
        send(MotionEvent.ACTION_HOVER_MOVE, 805f, 397f)
        send(MotionEvent.ACTION_HOVER_EXIT)
        send(MotionEvent.ACTION_HOVER_ENTER, 20f, 30f)
        send(MotionEvent.ACTION_HOVER_MOVE, 23f, 34f)
        assertEquals(listOf(Move(5f, -3f, true, 100), Move(3f, 4f, true, 100)), output.moves)
    }

    @Test fun twoAndThreeFingerOwnershipNeverResumesAnOldSingleContact() {
        for (count in listOf(2, 3)) {
            send(MotionEvent.ACTION_DOWN)
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), count = 2)
            if (count == 3)
                send(MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), count = 3)
            send(MotionEvent.ACTION_MOVE, 900f, 450f, count = count)
            send(MotionEvent.ACTION_POINTER_UP or ((count - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), count = count)
            send(MotionEvent.ACTION_MOVE, 2000f, 3000f)
            send(MotionEvent.ACTION_UP)
            assertTrue(output.moves.isEmpty())
        }
        assertTrue(output.gestures.any { it.startsWith("scroll:") })
        send(MotionEvent.ACTION_DOWN, 10f, 20f)
        send(MotionEvent.ACTION_MOVE, 12f, 23f)
        assertEquals(listOf(Move(2f, 3f, true, 100)), output.moves)
    }

    @Test fun invalidCoordinatesDiscardTheBaselineWithoutPoisoningLaterMoves() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, Float.NaN, 400f)
        send(MotionEvent.ACTION_MOVE, 10f, 20f)
        send(MotionEvent.ACTION_MOVE, 13f, 24f)
        assertEquals(listOf(Move(3f, 4f, true, 100)), output.moves)
    }

    @Test fun rawMotionScaleDoesNotAlterRelativeMouseHistoryOrProcessedMousePositions() {
        val scaled = AndroidTouchpadInput(output, rawMotionScale = { 2f })
        fun deliver(event: MotionEvent) {
            try { assertTrue(scaled.onEvent(event)) } finally { event.recycle() }
        }
        deliver(event(MotionEvent.ACTION_DOWN))
        deliver(event(MotionEvent.ACTION_MOVE, 803f, 398f))
        val relative = event(MotionEvent.ACTION_MOVE, 4f, -3f, source = InputDevice.SOURCE_MOUSE_RELATIVE, time = 101)
        relative.addBatch(102, arrayOf(coords(2f, 1f)), 0)
        deliver(relative)
        deliver(event(MotionEvent.ACTION_DOWN, 200f, 300f, source = InputDevice.SOURCE_MOUSE,
            buttons = MotionEvent.BUTTON_PRIMARY))
        deliver(event(MotionEvent.ACTION_MOVE, 210f, 305f, source = InputDevice.SOURCE_MOUSE))
        assertEquals(listOf(Move(6f, -4f, true, 100), Move(4f, -3f, true, 101),
            Move(2f, 1f, true, 102), Move(200f, 300f, false, 100),
            Move(210f, 305f, false, 100)), output.moves)
    }

    @Test fun classifiedScrollAndPinchKeepTheirProcessedAxes() {
        send(MotionEvent.ACTION_DOWN, source = InputDevice.SOURCE_MOUSE)
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val scroll = MotionEvent.obtain(100, 110, MotionEvent.ACTION_MOVE, 1, properties,
            arrayOf(coords(900f, 800f).apply {
                setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 0.2f)
                setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, -0.4f)
            }), 0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE, 0)
        try {
            assertTrue(input.onEvent(scroll, 3))
        } finally { scroll.recycle() }
        send(MotionEvent.ACTION_UP, source = InputDevice.SOURCE_MOUSE)
        assertEquals(listOf("scroll:0.2:-0.4", "scrollEnd:false"), output.gestures)
        send(MotionEvent.ACTION_DOWN, source = InputDevice.SOURCE_MOUSE)
        val pinch = MotionEvent.obtain(100, 110, MotionEvent.ACTION_MOVE, 1, properties,
            arrayOf(coords(900f, 800f).apply { setAxisValue(MotionEvent.AXIS_GESTURE_PINCH_SCALE_FACTOR, 1.25f) }),
            0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_MOUSE, 0)
        try { assertTrue(input.onEvent(pinch, 5)) } finally { pinch.recycle() }
        send(MotionEvent.ACTION_UP, source = InputDevice.SOURCE_MOUSE)
        assertTrue(output.moves.isEmpty())
        assertTrue(output.gestures.containsAll(listOf("pinchBegin:2", "pinch:0.0:0.0:1.25", "pinchEnd:false")))
    }

    private fun send(action: Int, x: Float = 800f, y: Float = 400f,
                     source: Int = InputDevice.SOURCE_TOUCHPAD, device: Int = 1,
                     buttons: Int = 0, pointer: Int = 0, count: Int = 1) {
        val event = event(action, x, y, source, device, buttons = buttons, pointer = pointer, count = count)
        try { assertTrue(input.onEvent(event)) } finally { event.recycle() }
    }

    private fun event(action: Int, x: Float = 800f, y: Float = 400f,
                      source: Int = InputDevice.SOURCE_TOUCHPAD, device: Int = 1, time: Long = 100,
                      buttons: Int = 0, pointer: Int = 0, count: Int = 1,
                      tool: Int = MotionEvent.TOOL_TYPE_FINGER): MotionEvent =
        MotionEvent.obtain(100, time, action, count,
            Array(count) { i -> MotionEvent.PointerProperties().apply { id = pointer + i; toolType = tool } },
            Array(count) { i -> coords(x + i * 100, y) }, 0, buttons, 1f, 1f, device, 0, source, 0)

    private fun coords(x: Float, y: Float) = MotionEvent.PointerCoords().apply {
        this.x = x
        this.y = y
        pressure = 1f
    }
}
