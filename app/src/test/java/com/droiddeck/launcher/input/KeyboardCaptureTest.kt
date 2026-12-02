package com.droiddeck.launcher.input

import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class KeyboardCaptureTest {
    class CapturingParams : WindowManager.LayoutParams() {
        var capture = false
        fun hasKeyboardCapture(): Boolean = capture
        fun setKeyboardCaptureEnabled(enabled: Boolean) { capture = enabled }
    }

    @Test fun theSessionTakesAndReturnsSystemShortcuts() {
        val params = CapturingParams()
        val commits = mutableListOf<Boolean>()
        assertTrue(KeyboardCapture.apply(params, true) { commits += (it as CapturingParams).capture })
        assertTrue(params.capture)
        assertTrue(KeyboardCapture.apply(params, false) { commits += (it as CapturingParams).capture })
        assertFalse(params.capture)
        assertEquals(listOf(true, false), commits)
    }

    @Test fun anUnchangedRequestIsNotSentAgain() {
        val params = CapturingParams().apply { capture = true }
        var commits = 0
        assertFalse(KeyboardCapture.apply(params, true) { commits++ })
        assertEquals(0, commits)
    }

    @Config(sdk = [34])
    @Test fun androidWithoutKeyboardCaptureIsLeftAlone() {
        var commits = 0
        assertFalse(KeyboardCapture.apply(PlainParams(), true) { commits++ })
        assertEquals(0, commits)
    }

    class PlainParams : WindowManager.LayoutParams()
}
