package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class XrPlacementTest {
    @Test
    fun aPanelComesBackAtTheSamePlaceRelativeToWhereTheUserFaces() {
        val head = Pose(Quat.yaw(0.4f), Vec3(0.5f, 1.6f, 0.2f))
        val placed = XrPlacement.place(XrPanelKind.MENU, head, yaw = 0.3f, distance = 1.1f, dy = -0.2f)
        val (yaw, distance, dy) = XrPlacement.relative(head, placed.position)
        assertEquals(0.3f, yaw, 1e-4f)
        assertEquals(1.1f, distance, 1e-4f)
        assertEquals(-0.2f, dy, 1e-4f)

        val turned = Pose(Quat.yaw(1.4f), Vec3(-1f, 1.5f, 3f))
        val again = XrPlacement.place(XrPanelKind.MENU, turned, yaw, distance, dy)
        val (yaw2, distance2, dy2) = XrPlacement.relative(turned, again.position)
        assertEquals(yaw, yaw2, 1e-4f)
        assertEquals(distance, distance2, 1e-4f)
        assertEquals(dy, dy2, 1e-4f)
    }

    @Test
    fun aPlacedPanelFacesTheHead() {
        val head = Pose(Quat.yaw(-0.8f), Vec3(0f, 1.6f, 0f))
        val placed = XrPlacement.place(XrPanelKind.MENU, head, yaw = 0.5f, distance = 0.9f, dy = 0f)
        val front = placed.orientation.rotate(Vec3(0f, 0f, 1f))
        val toHead = (head.position - placed.position).normalized()
        assertEquals(1f, front dot toHead, 1e-4f)
    }

    @Test
    fun straightAheadIsStraightAhead() {
        val placed = XrPlacement.place(XrPanelKind.MENU, Pose(Quat.IDENTITY, Vec3(0f, 1.6f, 0f)), 0f, 1f, 0f)
        assertEquals(0f, placed.position.x, 1e-5f)
        assertEquals(-1f, placed.position.z, 1e-5f)
    }

    @Test
    fun theKeyboardLeansBackLikeOneOnADeskAndStillTakesTheLaser() {
        val head = Pose(Quat.yaw(0.6f), Vec3(0f, 1.6f, 0f))
        val placed = XrPlacement.place(XrPanelKind.KEYBOARD, head, yaw = 0f, distance = 0.5f, dy = -0.5f)
        val front = placed.orientation.rotate(Vec3(0f, 0f, 1f))
        val level = (head.position - placed.position).let { Vec3(it.x, 0f, it.z).normalized() }
        assertEquals(0.7071f, front.y, 1e-3f)
        assertEquals(0.7071f, front dot level, 1e-3f)

        val keyboard = XrPanelState(XrPanelKind.KEYBOARD, placed, 0.8f, 0.36f)
        val hand = placed.position + Vec3(0f, 0.25f, 0f) + level * 0.15f
        val down = (placed.position - hand).normalized()
        val aim = Pose(rotationFromForward(down), hand)
        val hit = keyboard.hit(aim)
        assertNotNull(hit)
        assertEquals(0f, hit!!.x, 1e-3f)
        assertEquals(0f, hit.y, 1e-3f)
    }

    private fun rotationFromForward(direction: Vec3): Quat {
        val axis = Vec3.FORWARD cross direction
        val angle = kotlin.math.acos((Vec3.FORWARD dot direction).coerceIn(-1f, 1f))
        val unit = axis.normalized()
        val s = kotlin.math.sin(angle / 2f)
        return Quat(unit.x * s, unit.y * s, unit.z * s, kotlin.math.cos(angle / 2f))
    }
}
