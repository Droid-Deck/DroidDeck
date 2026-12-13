package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class XrHostTest {
    private fun buffer(size: Int) = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    @Test
    fun readsHandsAtTheNativeOffsets() {
        val state = buffer(XrHostLayout.STATE_SIZE)
        state.putInt(8, XrHostLayout.FLAG_FOCUSED or XrHostLayout.FLAG_SURFACE_SWAPCHAIN)
        state.putLong(16, 42L)
        XrHost.writePose(state, XrHostLayout.STATE_HEAD, Pose(Quat.IDENTITY, Vec3(0f, 1.6f, 0f)))
        val right = XrHostLayout.STATE_HANDS + XrHostLayout.HAND_SIZE
        XrHost.writePose(state, right + XrHostLayout.HAND_AIM, Pose(Quat.IDENTITY, Vec3(0.2f, 1.2f, -0.3f)))
        state.putFloat(right + XrHostLayout.HAND_TRIGGER, 0.75f)
        state.putFloat(right + XrHostLayout.HAND_STICK + 4, -0.5f)
        state.putInt(right + XrHostLayout.HAND_BUTTONS, XrHostLayout.SECONDARY_CLICK)
        state.putInt(right + XrHostLayout.HAND_ACTIVE, 1)

        val frame = XrHost(state, buffer(XrHostLayout.CONTROL_SIZE)).read()

        assertTrue(frame.focused)
        assertTrue(frame.surfaces)
        assertEquals(42L, frame.frame)
        assertEquals(1.6f, frame.head.position.y, 0f)
        assertFalse(frame.hands[0].active)
        val hand = frame.hands[1]
        assertTrue(hand.active)
        assertTrue(hand.secondary)
        assertEquals(0.75f, hand.trigger, 0f)
        assertEquals(-0.5f, hand.stickY, 0f)
        assertEquals(Vec3(0.2f, 1.2f, -0.3f), hand.aim.position)
    }

    @Test
    fun writesControlAtTheNativeOffsets() {
        val control = buffer(XrHostLayout.CONTROL_SIZE)
        val host = XrHost(buffer(XrHostLayout.STATE_SIZE), control)
        val out = XrControlOut().apply {
            masks[1] = true
            lasers[1] = 0.8f
            haptics[0] = XrHaptic(20, 0.5f)
            orb = XrControlOut.Orb(Vec3(0f, 1f, -0.5f), 0.04f, 0.25f, 0f)
            layers += XrLayerOut(3, Pose(Quat.IDENTITY, Vec3(0f, 1.5f, -1f)), 0.9f, 0.6f, order = 2)
        }
        host.write(out)

        assertEquals(XrHostLayout.VERSION, control.getInt(0))
        val right = XrHostLayout.CONTROL_HANDS + XrHostLayout.HAND_CONTROL_SIZE
        assertEquals(XrHostLayout.MASK_INPUT, control.getInt(right))
        assertEquals(0.8f, control.getFloat(right + XrHostLayout.HAND_CONTROL_LASER), 0f)
        assertEquals(0, control.getInt(XrHostLayout.CONTROL_HANDS))
        val haptic = XrHostLayout.CONTROL_HANDS + XrHostLayout.HAND_CONTROL_HAPTIC
        assertEquals(1L, control.getLong(haptic))
        assertEquals(20_000_000L, control.getLong(haptic + 8))
        assertEquals(1, control.getInt(XrHostLayout.CONTROL_ORB))
        assertEquals(0.25f, control.getFloat(XrHostLayout.CONTROL_ORB + 4), 0f)
        val layer = XrHostLayout.CONTROL_LAYERS
        assertEquals(3, control.getInt(layer))
        assertEquals(1, control.getInt(layer + 4))
        assertEquals(2, control.getInt(layer + 12))
        assertEquals(-1f, control.getFloat(layer + 16 + 24), 0f)
        assertEquals(0.9f, control.getFloat(layer + 48), 0f)
        assertEquals(-1, control.getInt(layer + XrHostLayout.LAYER_SIZE))
    }

    @Test
    fun aHapticIsSentOnceAndTheNextGetsANewId() {
        val control = buffer(XrHostLayout.CONTROL_SIZE)
        val host = XrHost(buffer(XrHostLayout.STATE_SIZE), control)
        val haptic = XrHostLayout.CONTROL_HANDS + XrHostLayout.HAND_CONTROL_HAPTIC
        host.write(XrControlOut().apply { haptics[0] = XrHaptic(10, 0.3f) })
        host.write(XrControlOut())
        assertEquals(1L, control.getLong(haptic))
        host.write(XrControlOut().apply { haptics[0] = XrHaptic(10, 0.3f) })
        assertEquals(2L, control.getLong(haptic))
    }
}
