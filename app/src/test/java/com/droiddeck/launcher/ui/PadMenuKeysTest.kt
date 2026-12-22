package com.droiddeck.launcher.ui

import android.view.KeyEvent
import android.view.View
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputSurfaceElement
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PadMenuKeysTest {
    private val root = View(RuntimeEnvironment.getApplication())
    private val sent = ArrayList<Triple<Int, Int, Boolean>>()
    private val keys = PadMenuKeys({ root }, { _, event -> sent += Triple(event.action, event.keyCode, event.isCanceled); true })

    private fun element(control: InputControl) = InputSurfaceElement(control, 0f, 0f, .1f, .1f)

    @Test fun aKeyHeldByTwoControlsEndsWithTheLastOne() {
        val up = element(InputControl.UP)
        val stick = element(InputControl.LS)
        keys.input(up, 1f, 0f)
        keys.input(stick, 0f, -1f)
        keys.input(stick, 0f, 0f)
        assertEquals(listOf(Triple(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP, false)), sent)
        keys.input(up, 0f, 0f)
        assertEquals(Triple(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP, false), sent.last())
    }

    @Test fun aCancelledTouchCancelsItsKey() {
        val a = element(InputControl.A)
        keys.input(a, 1f, 0f)
        keys.input(a, 0f, 0f, cancelled = true)
        assertEquals(Triple(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A, true), sent.last())
    }
}
