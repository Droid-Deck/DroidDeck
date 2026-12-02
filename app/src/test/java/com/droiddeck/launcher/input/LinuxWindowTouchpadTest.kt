package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE)
class LinuxWindowTouchpadTest {
    private val context = RuntimeEnvironment.getApplication()
    private val moves = mutableListOf<Triple<Float, Float, Long>>()
    private val touch = LinuxWindowTouch(context, { _, _, _ -> }, {}, {},
        sendMotion = { x, y, time -> moves += Triple(x, y, time) })

    @Test fun rawContactMovesFromTheCurrentCursorInEverySoftwareTouchMode() {
        for (mode in listOf(SessionPrefs.TOUCH_DIRECT, SessionPrefs.TOUCH_PAD, SessionPrefs.TOUCH_OFF)) {
            SessionPrefs.setTouchMode(context, mode)
            touch.start()
            touch.resize(1000, 600)
            touch.place(500f, 300f)
            moves.clear()
            send(MotionEvent.ACTION_DOWN, 18000f, 8000f)
            assertTrue(moves.isEmpty())
            send(MotionEvent.ACTION_MOVE, 18008f, 7996f)
            send(MotionEvent.ACTION_UP, 19000f, 9000f)
            send(MotionEvent.ACTION_DOWN, 20f, 30f)
            send(MotionEvent.ACTION_MOVE, 22f, 33f)
            assertEquals(listOf(Triple(508f, 296f, 100L), Triple(510f, 299f, 100L)), moves)
            touch.stop()
        }
    }

    @Test fun rawUnitsUseDisplayResolutionAndKeepFractionalSurfaceCoordinates() {
        val metrics = context.resources.displayMetrics
        val oldDpi = metrics.xdpi
        try {
            metrics.xdpi = 254f
            val device = registerRawTouchpadDevice(context)
            touch.start()
            touch.resize(1000, 600)
            touch.place(500f, 300f)
            send(MotionEvent.ACTION_DOWN, 18000f, 8000f, device = device)
            send(MotionEvent.ACTION_MOVE, 18005f, 7997f, device = device)
            assertEquals(listOf(Triple(502.5f, 298.5f, 100L)), moves)
        } finally {
            touch.stop()
            metrics.xdpi = oldDpi
        }
    }

    @Test fun relativeMouseDeltasAndProcessedMouseCoordinatesKeepTheirSemantics() {
        touch.start()
        touch.resize(1000, 600)
        touch.place(500f, 300f)
        try {
            send(MotionEvent.ACTION_MOVE, 4f, -3f, source = InputDevice.SOURCE_MOUSE_RELATIVE)
            send(MotionEvent.ACTION_HOVER_MOVE, 200f, 100f, source = InputDevice.SOURCE_MOUSE)
            assertEquals(listOf(Triple(504f, 297f, 100L), Triple(200f, 100f, 100L)), moves)
        } finally { touch.stop() }
    }

    @Test fun hostCancellationRequiresANewRawDownWithoutReusingTheOldPosition() {
        touch.start()
        touch.resize(1000, 600)
        touch.place(500f, 300f)
        try {
            send(MotionEvent.ACTION_DOWN, 18000f, 8000f)
            touch.cancel()
            send(MotionEvent.ACTION_MOVE, 19000f, 9000f)
            assertTrue(moves.isEmpty())
            send(MotionEvent.ACTION_DOWN, 20f, 30f)
            send(MotionEvent.ACTION_MOVE, 23f, 34f)
            assertEquals(listOf(Triple(503f, 304f, 100L)), moves)
        } finally { touch.stop() }
    }

    private fun send(action: Int, x: Float, y: Float,
                     source: Int = InputDevice.SOURCE_TOUCHPAD, device: InputDevice? = null) {
        val event = MotionEvent.obtain(100, 100, action, 1,
            arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }),
            arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f }),
            0, 0, 1f, 1f, device?.id ?: 1, 0, source, 0)
        shadowOf(event).setDevice(device)
        try {
            if (device != null) {
                assertSame(device, event.device)
                val range = requireNotNull(event.device).getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD)
                assertNotNull(range)
                assertEquals(20f, requireNotNull(range).resolution, 0f)
                assertEquals(2000f, range.range, 0f)
            }
            assertTrue(touch.onPointer(event))
        } finally { event.recycle() }
    }
}
