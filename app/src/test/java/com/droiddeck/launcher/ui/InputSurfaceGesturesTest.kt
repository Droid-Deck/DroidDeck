package com.droiddeck.launcher.ui

import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import com.droiddeck.launcher.input.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [JoyConPadTest.RecordingWriter::class])
class InputSurfaceGesturesTest {
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = controller.get()
    private val events = mutableListOf<String>()
    private val moves = mutableListOf<Pair<Float, Float>>()
    private val bridge = PadBridge(activity.cacheDir)
    private var time = 1000L
    private val router = InputRouter(object : InputOutput {
        override fun key(code: Int, down: Boolean) { events += "key:$code:$down" }
        override fun button(code: Int, down: Boolean) { events += "button:$code:$down" }
        override fun pointer(dx: Float, dy: Float) { moves += dx to dy }
        override fun scroll(steps: Int) { events += "scroll:$steps" }
        override fun command(command: InputCommand) {}
        override fun requestMotion() { error("Unexpected touchpad motion frame") }
    }, clockNanos = { time * 1_000_000L })
    private lateinit var panel: InputSurfaceView
    private lateinit var pad: View
    private val element = InputSurfaceElement(InputControl.RIGHT_PAD, 0f, 0f, 1f, 1f, mouseGestures = true)
    private fun profile(action: InputAction = InputAction.Pointer()) = InputProfile("test",
        elements = mapOf(InputRole.SECONDARY to mapOf(element.id to action)),
        clicks = mapOf(InputRole.SECONDARY to mapOf(element.id to InputAction.MouseButton(272))))

    @Before fun setup() {
        bridge.setInputRouter(router)
        bridge.setInputProfile(profile())
        panel = InputSurfaceView(activity, bridge, listOf(element))
        activity.setContentView(panel)
        panel.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        panel.layout(0, 0, 1000, 600)
        pad = descendants(panel).first { it.javaClass.simpleName == "TrackpadView" }
    }
    @After fun close() { panel.releaseInputs(); bridge.stop(); controller.pause().stop().destroy() }

    @Test fun tapClicksWithoutRepositioningCursorFromAnotherSource() {
        touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertEquals(listOf("button:272:true", "button:272:false"), events)
        assertTrue(moves.isEmpty())
        val other = router.channel(InputRole.PHYSICAL, InputControl.LS, fixedAction = InputAction.Pointer())
        other.update(0f, 0f, true); other.pointerDelta(.1f, .2f); other.update(0f)
        val positionChanges = moves.toList()
        time += 1000
        touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP)
        assertEquals(positionChanges, moves)
        other.close()
    }

    @Test fun tapUsesTheConfiguredElementClick() {
        bridge.setInputProfile(profile().copy(clicks = mapOf(InputRole.SECONDARY to mapOf(element.id to InputAction.Keys(listOf(57))))))
        touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertEquals(listOf("key:57:true", "key:57:false"), events)
    }

    @Test fun motionDeliversImmediatelyAndTwoFingerScrollDoesNotMoveThePointer() {
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_MOVE, y = 230f)
        assertTrue(moves.isNotEmpty())
        touch(MotionEvent.ACTION_UP)
        time += 1000
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), fingers = 2)
        val before = moves.size
        touch(MotionEvent.ACTION_MOVE, y = 270f, fingers = 2)
        assertEquals(before, moves.size)
        assertTrue(events.any { it.startsWith("scroll:") })
    }

    @Test fun profileChangeAndMenuSuspensionSuppressPendingGesturePresses() {
        touch(MotionEvent.ACTION_DOWN)
        bridge.setInputEnabled(false)
        bridge.setInputEnabled(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
        assertTrue(events.isEmpty())
        touch(MotionEvent.ACTION_CANCEL)
        time += 1000
        touch(MotionEvent.ACTION_DOWN)
        bridge.setInputProfile(profile(InputAction.Disabled))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
        assertTrue(events.isEmpty())
        panel.releaseInputs()
        bridge.setInputProfile(profile())
        time += 1000
        touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertEquals(listOf("button:272:true", "button:272:false"), events)
    }

    @Test fun cancelledFingersDoNotClickThroughThePanel() {
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        touch(MotionEvent.ACTION_DOWN, viaPanel = true)
        touch(MotionEvent.ACTION_POINTER_DOWN or second, fingers = 2, viaPanel = true)
        touch(MotionEvent.ACTION_POINTER_UP or second, fingers = 2, flags = MotionEvent.FLAG_CANCELED, viaPanel = true)
        touch(MotionEvent.ACTION_UP, viaPanel = true)
        time += 1000
        touch(MotionEvent.ACTION_DOWN, viaPanel = true)
        touch(MotionEvent.ACTION_UP, flags = MotionEvent.FLAG_CANCELED, viaPanel = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
        assertTrue(events.toString(), events.isEmpty())
    }

    @Test fun diagonalDragUsesUniformSensitivityAcrossAspectRatios() {
        val totals = listOf(2100 to 900, 900 to 2100, 900 to 900).map { (w, h) ->
            panel.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            panel.layout(0, 0, w, h)
            moves.clear()
            touchAt(pad, MotionEvent.ACTION_DOWN, 400f to 400f)
            touchAt(pad, MotionEvent.ACTION_MOVE, 520f to 280f)
            touchAt(pad, MotionEvent.ACTION_UP, 520f to 280f)
            time += 1000
            val dx = moves.fold(0f) { acc, m -> acc + m.first }
            val dy = moves.fold(0f) { acc, m -> acc + m.second }
            assertTrue("expected movement for ${w}x${h}", dx > 0f)
            assertEquals("diagonal swipe on ${w}x${h} should move equally on both axes", dx, -dy, 0.01f)
            dx
        }
        assertEquals(totals[0], totals[1], 0.01f)
        assertEquals(totals[0], totals[2], 0.01f)
    }

    @Test fun nonGesturePointerTrackpadUsesUniformSensitivityAndReanchorsWithoutJumping() {
        val rawElement = InputSurfaceElement(InputControl.RIGHT_PAD, 0f, 0f, 1f, 1f, "raw-pad", mouseGestures = false)
        bridge.setInputProfile(InputProfile("test",
            elements = mapOf(InputRole.SECONDARY to mapOf(rawElement.id to InputAction.Pointer(900f))),
            clicks = mapOf(InputRole.SECONDARY to mapOf(rawElement.id to InputAction.MouseButton(272)))))
        val rawPanel = InputSurfaceView(activity, bridge, listOf(rawElement))
        activity.setContentView(rawPanel)
        rawPanel.measure(View.MeasureSpec.makeMeasureSpec(2100, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY))
        rawPanel.layout(0, 0, 2100, 900)
        val rawPad = descendants(rawPanel).first { it.javaClass.simpleName == "TrackpadView" }
        try {
            touchAt(rawPad, MotionEvent.ACTION_DOWN, 300f to 300f)
            assertTrue(moves.isEmpty())
            touchAt(rawPad, MotionEvent.ACTION_MOVE, 390f to 210f)
            assertEquals(1, moves.size)
            assertEquals(180f, moves[0].first, 0.01f)
            assertEquals(-180f, moves[0].second, 0.01f)
            touchAt(rawPad, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 390f to 210f, 1200f to 700f)
            assertEquals(listOf("button:272:true"), events)
            touchAt(rawPad, MotionEvent.ACTION_POINTER_UP, 390f to 210f, 1200f to 700f)
            assertEquals(1, moves.size)
            touchAt(rawPad, MotionEvent.ACTION_MOVE, 1245f to 745f)
            assertEquals(2, moves.size)
            assertEquals(90f, moves[1].first, 0.01f)
            assertEquals(90f, moves[1].second, 0.01f)
            // End this sensitivity test with a stationary lift, not a trackball fling.
            time += 100
            touchAt(rawPad, MotionEvent.ACTION_UP, 1245f to 745f)
            assertEquals(listOf("button:272:true", "button:272:false"), events)
        } finally {
            rawPanel.releaseInputs()
        }
    }

    @Test fun cancelledTrackpadSwipeDoesNotStartInertiaWhileNormalLiftDoes() {
        for (gestures in listOf(true, false)) {
            var nowNs = 1_000_000_000L
            var motionRequests = 0
            val coastMoves = mutableListOf<Pair<Float, Float>>()
            val localRouter = InputRouter(object : InputOutput {
                override fun key(code: Int, down: Boolean) {}
                override fun button(code: Int, down: Boolean) {}
                override fun pointer(dx: Float, dy: Float) { coastMoves += dx to dy }
                override fun scroll(steps: Int) {}
                override fun command(command: InputCommand) {}
                override fun requestMotion() { motionRequests++ }
            }, clockNanos = { nowNs })
            val localBridge = PadBridge(activity.cacheDir)
            val padElement = InputSurfaceElement(InputControl.RIGHT_PAD, 0f, 0f, 1f, 1f, "inertia-$gestures", mouseGestures = gestures)
            localBridge.setInputRouter(localRouter)
            localBridge.setInputProfile(InputProfile("test",
                elements = mapOf(InputRole.SECONDARY to mapOf(padElement.id to InputAction.Pointer(900f))),
                clicks = mapOf(InputRole.SECONDARY to mapOf(padElement.id to InputAction.MouseButton(272)))))
            val localPanel = InputSurfaceView(activity, localBridge, listOf(padElement))
            activity.setContentView(localPanel)
            localPanel.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            localPanel.layout(0, 0, 1000, 600)
            val trackpad = descendants(localPanel).first { it.javaClass.simpleName == "TrackpadView" }
            try {
                // Fast swipe ending in ACTION_CANCEL must not coast.
                touchAt(trackpad, MotionEvent.ACTION_DOWN, 200f to 300f)
                nowNs += 16_000_000L
                touchAt(trackpad, MotionEvent.ACTION_MOVE, 350f to 300f)
                nowNs += 16_000_000L
                touchAt(trackpad, MotionEvent.ACTION_MOVE, 500f to 300f)
                nowNs += 16_000_000L
                touchAt(trackpad, MotionEvent.ACTION_MOVE, 650f to 300f)
                val beforeCancel = coastMoves.size
                touchAt(trackpad, MotionEvent.ACTION_CANCEL, 650f to 300f)
                assertEquals("ACTION_CANCEL must not request inertia frames (mouseGestures=$gestures)", 0, motionRequests)
                assertFalse("ACTION_CANCEL must not coast (mouseGestures=$gestures)", localRouter.tick(0.016f))
                assertEquals(beforeCancel, coastMoves.size)

                // Same fast swipe ending in ACTION_UP must coast.
                nowNs += 100_000_000L
                touchAt(trackpad, MotionEvent.ACTION_DOWN, 200f to 300f)
                nowNs += 16_000_000L
                touchAt(trackpad, MotionEvent.ACTION_MOVE, 350f to 300f)
                nowNs += 16_000_000L
                touchAt(trackpad, MotionEvent.ACTION_MOVE, 500f to 300f)
                nowNs += 16_000_000L
                touchAt(trackpad, MotionEvent.ACTION_MOVE, 650f to 300f)
                val beforeUp = coastMoves.size
                touchAt(trackpad, MotionEvent.ACTION_UP, 650f to 300f)
                assertTrue("ACTION_UP should request inertia frames (mouseGestures=$gestures)", motionRequests > 0)
                assertTrue("ACTION_UP should coast (mouseGestures=$gestures)", localRouter.tick(0.016f))
                assertTrue(coastMoves.size > beforeUp)
            } finally {
                localPanel.releaseInputs()
                localBridge.stop()
            }
        }
    }

    @Test fun batchedSamplesCountTheFingersTravelOnce() {
        fun coastsAt(dpPerSecond: Float): Boolean {
            var nowMs = 1000L
            var motionRequests = 0
            val localRouter = InputRouter(object : InputOutput {
                override fun key(code: Int, down: Boolean) {}
                override fun button(code: Int, down: Boolean) {}
                override fun pointer(dx: Float, dy: Float) {}
                override fun scroll(steps: Int) {}
                override fun command(command: InputCommand) {}
                override fun requestMotion() { motionRequests++ }
            }, clockNanos = { nowMs * 1_000_000L })
            val localBridge = PadBridge(activity.cacheDir)
            localBridge.setInputRouter(localRouter)
            localBridge.setInputProfile(profile())
            val localPanel = InputSurfaceView(activity, localBridge, listOf(element))
            activity.setContentView(localPanel)
            localPanel.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            localPanel.layout(0, 0, 1000, 600)
            val trackpad = descendants(localPanel).first { it.javaClass.simpleName == "TrackpadView" }
            val step = dpPerSecond * activity.resources.displayMetrics.density * 0.016f
            var x = 100f
            fun send(action: Int, vararg xs: Float) {
                val event = MotionEvent.obtain(1000L, nowMs, action, xs[0], 300f, 0)
                for (sample in xs.drop(1)) event.addBatch(nowMs, sample, 300f, 1f, 1f, 0)
                try { assertTrue(trackpad.onTouchEvent(event)) } finally { event.recycle() }
            }
            try {
                send(MotionEvent.ACTION_DOWN, x)
                repeat(20) {
                    nowMs += 16
                    send(MotionEvent.ACTION_MOVE, x + step / 3, x + step * 2 / 3, x + step)
                    x += step
                }
                send(MotionEvent.ACTION_UP, x)
                return motionRequests > 0
            } finally {
                localPanel.releaseInputs()
                localBridge.stop()
            }
        }
        assertFalse("a steady 500 dp/s swipe must not coast", coastsAt(500f))
        assertTrue("a 1000 dp/s flick must coast", coastsAt(1000f))
    }

    private fun touch(action: Int, y: Float = 200f, fingers: Int = 1, flags: Int = 0, viaPanel: Boolean = false) {
        val points = Array(fingers) { i -> (200f + 100 * i) to y }
        touchAt(if (viaPanel) panel else pad, action, *points, flags = flags, dispatch = viaPanel)
    }

    private fun touchAt(target: View, action: Int, vararg points: Pair<Float, Float>, flags: Int = 0, dispatch: Boolean = false) {
        val properties = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(time - 20, time, action, points.size, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, flags)
        try { assertTrue(if (dispatch) target.dispatchTouchEvent(event) else target.onTouchEvent(event)) } finally { event.recycle(); time += 10 }
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
