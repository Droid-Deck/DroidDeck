package com.droiddeck.launcher.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsHudTest {
    @Test fun capsuleGrowsWithHeightUntilReachingTheWidthLimit() {
        assertEquals(120.dp, gameCapsuleWidth(600.dp, 180.dp))
        assertEquals(200.dp, gameCapsuleWidth(600.dp, 300.dp))
        assertEquals(228.dp, gameCapsuleWidth(600.dp, 600.dp))
    }

    @Test fun tallNarrowPanelsLeaveRoomForStats() {
        val width = 340.dp
        val capsule = gameCapsuleWidth(width, 800.dp)
        assertTrue(capsule <= width * 0.40f)
        assertEquals(136.dp, capsule)
    }
}
