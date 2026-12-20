package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [TrackpadTwoFingerScrollTest.CompositorShadow::class])
class TrackpadTwoFingerScrollTest {
    private data class Wheel(val steps: Int, val horizontal: Boolean)

    private var previousMode = SessionState.mode
    private var previousSize = SessionState.outputSize

    @Before fun setUp() {
        CompositorShadow.events.clear()
        CompositorShadow.pointers.clear()
        previousMode = SessionState.mode
        previousSize = SessionState.outputSize
    }

    @After fun tearDown() {
        SessionState.mode = previousMode
        SessionState.outputSize = previousSize
    }

    private class Recorder : TrackpadTwoFingerScroll.Listener {
        val scrolls = mutableListOf<Pair<Float, Float>>()
        var scrollEnds = 0
        val wheels = mutableListOf<Wheel>()

        override fun onScroll(dx: Float, dy: Float) {
            scrolls += dx to dy
        }

        override fun onScrollEnd() {
            scrollEnds++
        }

        override fun onWheel(steps: Int, horizontal: Boolean) {
            wheels += Wheel(steps, horizontal)
        }
    }

    @Test fun ignoresNormalMouseMotionEvents() {
        val recorder = Recorder()
        val scroll = TrackpadTwoFingerScroll(recorder)

        val move = motionEvent(
            action = MotionEvent.ACTION_MOVE,
            x = 200f,
            y = 300f,
            classification = MotionEvent.CLASSIFICATION_NONE,
        )
        try {
            assertFalse(scroll.onMotion(move))
            assertFalse(scroll.active)
            assertTrue(recorder.scrolls.isEmpty())
            assertTrue(recorder.wheels.isEmpty())
        } finally {
            move.recycle()
        }
    }

    @Test fun convertsTwoFingerSwipeGestureAxesIntoWheelStepsInSteamMode() {
        val recorder = Recorder()
        val scroll = TrackpadTwoFingerScroll(recorder).apply { desktop = false }

        val down = motionEvent(MotionEvent.ACTION_DOWN, 400f, 300f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        val move1 = motionEvent(
            action = MotionEvent.ACTION_MOVE,
            x = 400f,
            y = 280f,
            classification = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE,
            axisScrollX = 0f,
            axisScrollY = 20f,
        )
        val move2 = motionEvent(
            action = MotionEvent.ACTION_MOVE,
            x = 400f,
            y = 240f,
            classification = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE,
            axisScrollX = 36f,
            axisScrollY = 20f,
        )
        val up = motionEvent(MotionEvent.ACTION_UP, 400f, 240f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        try {
            assertTrue(scroll.onMotion(down))
            assertTrue(scroll.active)
            assertTrue(scroll.onMotion(move1))
            assertTrue(recorder.wheels.isEmpty())
            assertTrue(scroll.onMotion(move2))
            assertEquals(listOf(Wheel(1, horizontal = false), Wheel(1, horizontal = true)), recorder.wheels)
            assertTrue(scroll.onMotion(up))
            assertFalse(scroll.active)
            assertEquals(0, recorder.scrollEnds)
        } finally {
            down.recycle()
            move1.recycle()
            move2.recycle()
            up.recycle()
        }
    }

    @Test fun fallsBackToFakeFingerCoordinateDeltaWhenScrollAxesAreAbsent() {
        val recorder = Recorder()
        val scroll = TrackpadTwoFingerScroll(recorder).apply { desktop = true }

        val down = motionEvent(MotionEvent.ACTION_DOWN, 500f, 500f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        val move = motionEvent(MotionEvent.ACTION_MOVE, 480f, 450f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        val up = motionEvent(MotionEvent.ACTION_UP, 480f, 450f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        try {
            assertTrue(scroll.onMotion(down))
            assertTrue(scroll.onMotion(move))
            assertEquals(listOf(20f to 50f), recorder.scrolls)
            assertTrue(scroll.onMotion(up))
            assertEquals(1, recorder.scrollEnds)
        } finally {
            down.recycle()
            move.recycle()
            up.recycle()
        }
    }

    @Test fun sumsHistoricalGestureScrollSamples() {
        val recorder = Recorder()
        val scroll = TrackpadTwoFingerScroll(recorder).apply { desktop = true }

        val down = motionEvent(MotionEvent.ACTION_DOWN, 300f, 300f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        val move = motionEvent(
            action = MotionEvent.ACTION_MOVE,
            x = 300f,
            y = 285f,
            classification = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE,
            axisScrollX = 4f,
            axisScrollY = 12f,
        )
        val batchCoords = arrayOf(MotionEvent.PointerCoords().apply {
            x = 300f
            y = 270f
            setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, 6f)
            setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, 18f)
        })
        move.addBatch(20L, batchCoords, 0)
        val up = motionEvent(MotionEvent.ACTION_UP, 300f, 270f, MotionEvent.CLASSIFICATION_NONE)
        try {
            assertTrue(scroll.onMotion(down))
            assertTrue(scroll.onMotion(move))
            assertEquals(listOf(10f to 30f), recorder.scrolls)
            assertTrue(scroll.onMotion(up))
            assertFalse(scroll.active)
            assertEquals(1, recorder.scrollEnds)
        } finally {
            down.recycle()
            move.recycle()
            up.recycle()
        }
    }

    @Test fun sessionActivityRoutesTwoFingerSwipeToWheelWithoutMovingPointer() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.outputSize = 1600 to 900
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.setField(activity, "surfaceView", SurfaceView(activity).apply { layout(0, 0, 1000, 600) })
        val tracker = ReflectionHelpers.getField<TrackpadTwoFingerScroll>(activity, "trackpadTwoFingerScroll")

        val down = motionEvent(
            action = MotionEvent.ACTION_DOWN,
            x = 300f,
            y = 400f,
            classification = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE,
            source = InputDevice.SOURCE_MOUSE,
        )
        val move = motionEvent(
            action = MotionEvent.ACTION_MOVE,
            x = 300f,
            y = 350f,
            classification = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE,
            source = InputDevice.SOURCE_MOUSE,
            axisScrollY = 40f,
        )
        val up = motionEvent(
            action = MotionEvent.ACTION_UP,
            x = 300f,
            y = 350f,
            classification = MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE,
            source = InputDevice.SOURCE_MOUSE,
        )
        try {
            assertTrue(handleTouch(activity, down))
            assertTrue(tracker.active)
            assertTrue(handleTouch(activity, move))
            assertTrue(tracker.active)
            assertTrue(handleTouch(activity, up))
            assertFalse(tracker.active)
            assertNull(ReflectionHelpers.getField(activity, "touchRoute"))
            assertTrue("two-finger swipe must not move the pointer", CompositorShadow.pointers.isEmpty())
            assertEquals(listOf(Triple(WaylandCompositor.SCENE_WHEEL, 1, 0)), CompositorShadow.events)
        } finally {
            down.recycle()
            move.recycle()
            up.recycle()
        }
    }

    @Test fun sessionActivityRoutesTwoFingerSwipeToFingerAxisInDesktopMode() {
        SessionState.mode = SessionService.MODE_DESKTOP
        SessionState.outputSize = 1600 to 900
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.setField(activity, "surfaceView", SurfaceView(activity).apply { layout(0, 0, 1000, 600) })

        val down = motionEvent(MotionEvent.ACTION_DOWN, 300f, 400f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        val move = motionEvent(MotionEvent.ACTION_MOVE, 300f, 360f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 20f)
        val up = motionEvent(MotionEvent.ACTION_UP, 300f, 360f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE)
        try {
            assertTrue(handleTouch(activity, down))
            assertTrue(handleTouch(activity, move))
            assertTrue(handleTouch(activity, up))
            assertTrue("two-finger swipe must not move the pointer", CompositorShadow.pointers.isEmpty())
            assertEquals(2, CompositorShadow.events.size)
            assertEquals(WaylandCompositor.SCENE_AXIS_FINGER, CompositorShadow.events[0].first)
            assertTrue(CompositorShadow.events[0].second > 0)
            assertEquals(Triple(WaylandCompositor.SCENE_AXIS_FINGER, 0, 0), CompositorShadow.events[1])
        } finally {
            down.recycle()
            move.recycle()
            up.recycle()
        }
    }

    @Test fun separateMouseWheelEventDoesNotTerminateActiveTrackpadSwipe() {
        SessionState.mode = SessionService.MODE_DESKTOP
        SessionState.outputSize = 1600 to 900
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.setField(activity, "surfaceView", SurfaceView(activity).apply { layout(0, 0, 1000, 600) })
        val tracker = ReflectionHelpers.getField<TrackpadTwoFingerScroll>(activity, "trackpadTwoFingerScroll")

        val down = motionEvent(MotionEvent.ACTION_DOWN, 300f, 400f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, deviceId = 7, downTime = 100L)
        val move1 = motionEvent(MotionEvent.ACTION_MOVE, 300f, 380f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 20f, deviceId = 7, downTime = 100L)
        val mouseWheel = scrollEvent(vScroll = -1f, deviceId = 9, downTime = 0L)
        val move2 = motionEvent(MotionEvent.ACTION_MOVE, 300f, 360f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 20f, deviceId = 7, downTime = 100L)
        val up = motionEvent(MotionEvent.ACTION_UP, 300f, 360f, MotionEvent.CLASSIFICATION_NONE, deviceId = 7, downTime = 100L)
        try {
            assertTrue(handleTouch(activity, down))
            assertTrue(handleTouch(activity, move1))
            assertTrue(onMouse(activity, mouseWheel))
            assertTrue("unrelated mouse scroll must not end the active trackpad swipe", tracker.active)
            assertFalse(CompositorShadow.events.contains(Triple(WaylandCompositor.SCENE_AXIS_FINGER, 0, 0)))
            assertTrue(handleTouch(activity, move2))
            assertTrue(handleTouch(activity, up))
            assertFalse(tracker.active)
            assertEquals(1, CompositorShadow.events.count { it == Triple(WaylandCompositor.SCENE_AXIS_FINGER, 0, 0) })
            assertTrue(CompositorShadow.events.contains(Triple(WaylandCompositor.SCENE_WHEEL, 1, 0)))
        } finally {
            down.recycle()
            move1.recycle()
            mouseWheel.recycle()
            move2.recycle()
            up.recycle()
        }
    }

    @Test fun cancelRetiresInterruptedStreamUntilNextGesture() {
        val recorder = Recorder()
        val scroll = TrackpadTwoFingerScroll(recorder).apply { desktop = true }

        val down = motionEvent(MotionEvent.ACTION_DOWN, 300f, 400f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, deviceId = 7, downTime = 100L)
        val move1 = motionEvent(MotionEvent.ACTION_MOVE, 300f, 380f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 20f, deviceId = 7, downTime = 100L)
        val continuationMove = motionEvent(MotionEvent.ACTION_MOVE, 300f, 350f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 30f, deviceId = 7, downTime = 100L)
        val retiredUp = motionEvent(MotionEvent.ACTION_UP, 300f, 350f, MotionEvent.CLASSIFICATION_NONE, deviceId = 7, downTime = 100L)
        val nextLateMove = motionEvent(MotionEvent.ACTION_MOVE, 300f, 320f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 25f, deviceId = 7, downTime = 200L)
        val nextUp = motionEvent(MotionEvent.ACTION_UP, 300f, 320f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, deviceId = 7, downTime = 200L)
        try {
            assertTrue(scroll.onMotion(down))
            assertTrue(scroll.onMotion(move1))
            scroll.cancel()
            assertFalse(scroll.active)
            assertEquals(1, recorder.scrollEnds)

            assertTrue("continuation move after cancel must be consumed", scroll.onMotion(continuationMove))
            assertFalse("continuation move after cancel must not reactivate scrolling", scroll.active)
            assertEquals(listOf(0f to 20f), recorder.scrolls)

            // Another device starting and also being cancelled must not overwrite device 7's retired stream.
            val otherDown = motionEvent(MotionEvent.ACTION_DOWN, 100f, 100f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, deviceId = 8, downTime = 150L)
            val otherMove = motionEvent(MotionEvent.ACTION_MOVE, 100f, 80f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, axisScrollY = 15f, deviceId = 8, downTime = 150L)
            val otherUp = motionEvent(MotionEvent.ACTION_UP, 100f, 80f, MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE, deviceId = 8, downTime = 150L)
            try {
                assertTrue(scroll.onMotion(otherDown))
                assertTrue(scroll.active)
                scroll.cancel()
                assertFalse(scroll.active)
                assertTrue("retired stream from device 7 stays suppressed after device 8 is also cancelled", scroll.onMotion(continuationMove))
                assertFalse(scroll.active)
                assertTrue("retired stream from device 8 stays suppressed after cancel", scroll.onMotion(otherMove))
                assertFalse(scroll.active)
                assertEquals(listOf(0f to 20f), recorder.scrolls)
                assertTrue(scroll.onMotion(otherUp))
            } finally {
                otherDown.recycle()
                otherMove.recycle()
                otherUp.recycle()
            }

            assertTrue("terminal UP of retired stream must be consumed", scroll.onMotion(retiredUp))

            assertTrue("late-classified move of a new stream must still activate", scroll.onMotion(nextLateMove))
            assertTrue(scroll.active)
            assertEquals(listOf(0f to 20f, 0f to 25f), recorder.scrolls)
            assertTrue(scroll.onMotion(nextUp))
            assertFalse(scroll.active)
            assertEquals(2, recorder.scrollEnds)
        } finally {
            down.recycle()
            move1.recycle()
            continuationMove.recycle()
            retiredUp.recycle()
            nextLateMove.recycle()
            nextUp.recycle()
        }
    }

    @Test fun fractionalHorizontalScrollEventsAccumulateRemainder() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.outputSize = 1600 to 900
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()

        val events = List(4) { scrollEvent(hScroll = 0.25f, deviceId = 9, downTime = 0L) }
        val devAFirst = scrollEvent(hScroll = 0.75f, deviceId = 11, downTime = 0L)
        val devB = scrollEvent(hScroll = 1.0f, deviceId = 12, downTime = 0L)
        val devASecond = scrollEvent(hScroll = 0.25f, deviceId = 11, downTime = 0L)
        try {
            for (i in 0 until 3) {
                assertTrue(onMouse(activity, events[i]))
                assertTrue("sub-step horizontal scroll must not emit zero-step axis event", CompositorShadow.events.isEmpty())
            }
            assertTrue(onMouse(activity, events[3]))
            assertEquals(
                listOf(Triple(WaylandCompositor.SCENE_AXIS, 0, WaylandCompositor.WHEEL_STEP_UNITS)),
                CompositorShadow.events,
            )

            CompositorShadow.events.clear()
            assertTrue(onMouse(activity, devAFirst))
            assertTrue(CompositorShadow.events.isEmpty())
            assertTrue(onMouse(activity, devB))
            assertEquals(1, CompositorShadow.events.size)
            assertTrue(onMouse(activity, devASecond))
            assertEquals(
                listOf(
                    Triple(WaylandCompositor.SCENE_AXIS, 0, WaylandCompositor.WHEEL_STEP_UNITS),
                    Triple(WaylandCompositor.SCENE_AXIS, 0, WaylandCompositor.WHEEL_STEP_UNITS),
                ),
                CompositorShadow.events,
            )
        } finally {
            events.forEach { it.recycle() }
            devAFirst.recycle()
            devB.recycle()
            devASecond.recycle()
        }
    }

    private fun handleTouch(activity: SessionActivity, event: MotionEvent): Boolean =
        ReflectionHelpers.callInstanceMethod(activity, "handleTouch", ClassParameter.from(MotionEvent::class.java, event))

    private fun onMouse(activity: SessionActivity, event: MotionEvent): Boolean =
        ReflectionHelpers.callInstanceMethod(activity, "onMouse", ClassParameter.from(MotionEvent::class.java, event))

    private fun scrollEvent(
        vScroll: Float = 0f,
        hScroll: Float = 0f,
        deviceId: Int = 9,
        downTime: Long = 0L,
    ): MotionEvent {
        val properties = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            x = 200f
            y = 200f
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        })
        return MotionEvent.obtain(downTime, 20L, MotionEvent.ACTION_SCROLL, 1, properties, coords, 0, 0, 1f, 1f, deviceId, 0, InputDevice.SOURCE_MOUSE, 0)!!
    }

    private fun motionEvent(
        action: Int,
        x: Float,
        y: Float,
        classification: Int,
        source: Int = InputDevice.SOURCE_MOUSE,
        axisScrollX: Float = 0f,
        axisScrollY: Float = 0f,
        deviceId: Int = 7,
        downTime: Long = 1L,
    ): MotionEvent {
        val properties = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            if (axisScrollX != 0f) setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE, axisScrollX)
            if (axisScrollY != 0f) setAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE, axisScrollY)
        })
        return MotionEvent.obtain(downTime, 10L, action, 1, properties, coords, 0, 0, 1f, 1f, deviceId, 0, source, 0, 0, classification)!!
    }

    @Implements(WaylandCompositor::class)
    class CompositorShadow {
        companion object {
            val events = mutableListOf<Triple<Int, Int, Int>>()
            val pointers = mutableListOf<Triple<Int, Int, Int>>()

            @Implementation @JvmStatic fun nativeSendSceneInput(kind: Int, a: Int, b: Int) {
                events += Triple(kind, a, b)
            }

            @Implementation @JvmStatic fun nativeSendPointer(action: Int, x: Int, y: Int) {
                pointers += Triple(action, x, y)
            }
        }
    }
}
