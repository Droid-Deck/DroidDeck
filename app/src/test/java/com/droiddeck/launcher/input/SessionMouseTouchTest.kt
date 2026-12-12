package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.MotionEvent
import com.droiddeck.launcher.SessionActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SessionMouseTouchTest {
    private val activity = Robolectric.buildActivity(SessionActivity::class.java).get()

    @Test fun aMouseClickThatReachesTheTouchPathIsNotSentAsATouch() {
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            assertEquals(true, touch(action, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_MOUSE))
        }
        assertNull(ReflectionHelpers.getField(activity, "touchRoute"))
        assertEquals(false, ReflectionHelpers.getField<Boolean>(activity, "mouseTouchStream"))
    }

    private fun touch(action: Int, source: Int, toolType: Int): Boolean {
        val properties = arrayOf(MotionEvent.PointerProperties().apply { id = 0; this.toolType = toolType })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = 93f; y = 1726f })
        val buttons = if (action == MotionEvent.ACTION_UP) 0 else MotionEvent.BUTTON_PRIMARY
        val event = MotionEvent.obtain(1, 2, action, 1, properties, coords, 0, buttons, 1f, 1f, 91, 0, source, 0)
        return try {
            ReflectionHelpers.callInstanceMethod(activity, "handleTouch", ClassParameter.from(MotionEvent::class.java, event))
        } finally {
            event.recycle()
        }
    }
}
