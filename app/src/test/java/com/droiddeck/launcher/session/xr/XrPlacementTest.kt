package com.droiddeck.launcher.session.xr

import org.junit.Assert.assertEquals
import org.junit.Test

class XrPlacementTest {
    @Test
    fun aPanelComesBackAtTheSamePlaceRelativeToWhereTheUserFaces() {
        val head = Pose(Quat.yaw(0.4f), Vec3(0.5f, 1.6f, 0.2f))
        val placed = XrPlacement.place(head, yaw = 0.3f, distance = 1.1f, dy = -0.2f)
        val (yaw, distance, dy) = XrPlacement.relative(head, placed.position)
        assertEquals(0.3f, yaw, 1e-4f)
        assertEquals(1.1f, distance, 1e-4f)
        assertEquals(-0.2f, dy, 1e-4f)

        val turned = Pose(Quat.yaw(1.4f), Vec3(-1f, 1.5f, 3f))
        val again = XrPlacement.place(turned, yaw, distance, dy)
        val (yaw2, distance2, dy2) = XrPlacement.relative(turned, again.position)
        assertEquals(yaw, yaw2, 1e-4f)
        assertEquals(distance, distance2, 1e-4f)
        assertEquals(dy, dy2, 1e-4f)
    }

    @Test
    fun aPlacedPanelFacesTheHead() {
        val head = Pose(Quat.yaw(-0.8f), Vec3(0f, 1.6f, 0f))
        val placed = XrPlacement.place(head, yaw = 0.5f, distance = 0.9f, dy = 0f)
        val front = placed.orientation.rotate(Vec3(0f, 0f, 1f))
        val toHead = (head.position - placed.position).normalized()
        assertEquals(1f, front dot toHead, 1e-4f)
    }

    @Test
    fun straightAheadIsStraightAhead() {
        val placed = XrPlacement.place(Pose(Quat.IDENTITY, Vec3(0f, 1.6f, 0f)), 0f, 1f, 0f)
        assertEquals(0f, placed.position.x, 1e-5f)
        assertEquals(-1f, placed.position.z, 1e-5f)
    }
}
