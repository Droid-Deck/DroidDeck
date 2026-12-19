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
    private val router = InputRouter(object : InputOutput {
        override fun key(code: Int, down: Boolean) { events += "key:$code:$down" }
        override fun button(code: Int, down: Boolean) { events += "button:$code:$down" }
        override fun pointer(dx: Float, dy: Float) { moves += dx to dy }
        override fun scroll(steps: Int) { events += "scroll:$steps" }
        override fun command(command: InputCommand) {}
        override fun requestMotion() { error("Touchpad must not schedule stick frames") }
    })
    private lateinit var panel: InputSurfaceView
    private lateinit var pad: View
    private var time = 1000L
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
            touchAt(rawPad, MotionEvent.ACTION_UP, 1245f to 745f)
            assertEquals(listOf("button:272:true", "button:272:false"), events)
        } finally {
            rawPanel.releaseInputs()
        }
    }

    private fun touch(action: Int, y: Float = 200f, fingers: Int = 1) {
        val points = Array(fingers) { i -> (200f + 100 * i) to y }
        touchAt(pad, action, *points)
    }

    private fun touchAt(target: View, action: Int, vararg points: Pair<Float, Float>) {
        val properties = Array(points.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(time - 20, time, action, points.size, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try { assertTrue(target.onTouchEvent(event)) } finally { event.recycle(); time += 10 }
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
