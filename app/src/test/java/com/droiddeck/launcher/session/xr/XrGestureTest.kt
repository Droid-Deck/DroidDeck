package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrGestureTest {
    private fun hand(x: Float, active: Boolean = true) =
        XrHand(Pose(), Pose(Quat.IDENTITY, Vec3(x, 1.2f, -0.3f)), 0f, 0f, 0f, 0f, 0, active)

    @Test
    fun holdingTheControllersTogetherFiresAfterTheHold() {
        val gesture = XrGesture()
        assertFalse(gesture.update(hand(-0.03f), hand(0.03f), 0))
        assertEquals(XrGesture.Phase.ARMING, gesture.phase)
        assertFalse(gesture.update(hand(-0.03f), hand(0.03f), XrGesture.HOLD_MS / 2))
        assertEquals(0.5f, gesture.progress, 0.01f)
        assertEquals(0f, gesture.midpoint.x, 1e-6f)
        assertTrue(gesture.update(hand(-0.03f), hand(0.03f), XrGesture.HOLD_MS))
    }

    @Test
    fun pullingApartCancels() {
        val gesture = XrGesture()
        gesture.update(hand(-0.03f), hand(0.03f), 0)
        gesture.update(hand(-0.06f), hand(0.06f), 500)
        assertEquals(XrGesture.Phase.ARMING, gesture.phase)
        gesture.update(hand(-0.08f), hand(0.08f), 600)
        assertEquals(XrGesture.Phase.IDLE, gesture.phase)
        assertFalse(gesture.update(hand(-0.03f), hand(0.03f), XrGesture.HOLD_MS + 600))
        assertEquals(0f, gesture.progress, 0f)
    }

    @Test
    fun itDoesNotFireAgainUntilTheControllersPart() {
        val gesture = XrGesture()
        gesture.update(hand(-0.03f), hand(0.03f), 0)
        assertTrue(gesture.update(hand(-0.03f), hand(0.03f), XrGesture.HOLD_MS))
        for (t in 1..5) assertFalse(gesture.update(hand(-0.03f), hand(0.03f), XrGesture.HOLD_MS * (t + 1)))
        gesture.update(hand(-0.2f), hand(0.2f), 20_000)
        gesture.update(hand(-0.03f), hand(0.03f), 21_000)
        assertTrue(gesture.update(hand(-0.03f), hand(0.03f), 21_000 + XrGesture.HOLD_MS))
    }

    @Test
    fun aLostControllerStopsIt() {
        val gesture = XrGesture()
        gesture.update(hand(-0.03f), hand(0.03f), 0)
        assertFalse(gesture.update(hand(-0.03f), hand(0.03f, active = false), XrGesture.HOLD_MS))
        assertEquals(XrGesture.Phase.IDLE, gesture.phase)
    }
}
