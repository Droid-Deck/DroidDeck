package com.droiddeck.launcher.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FanControlTest {
    private val curve = FanCurve(listOf(40 to 0, 60 to 20, 80 to 100))

    @Test fun interpolatesBetweenPointsAndClampsOutside() {
        assertEquals(0, curve.duty(30.0))
        assertEquals(10, curve.duty(50.0))
        assertEquals(60, curve.duty(70.0))
        assertEquals(100, curve.duty(95.0))
    }

    @Test fun shiftMovesTheWholeCurve() {
        assertEquals(20, curve.duty(65.0, shiftC = 5))
        assertEquals(60, curve.duty(65.0, shiftC = -5))
    }

    @Test fun dutyNeverFallsAsTemperatureRises() {
        val c = FanCurve(listOf(40 to 50, 60 to 10, 80 to 90))
        assertEquals(listOf(50, 50, 90), c.points.map { it.second })
    }

    @Test fun movingAPointStaysBetweenItsNeighbours() {
        assertEquals(100, curve.with(1, 150).points[1].second)
        assertEquals(0, curve.with(1, -5).points[1].second)
        val moved = curve.with(2, 10)
        assertEquals(20, moved.points[2].second)
    }

    @Test fun roundTripsThroughText() {
        assertEquals(curve.points, FanCurve.decode(curve.encode()).points)
        assertEquals(FanCurve.DEFAULT.points, FanCurve.decode("garbage").points)
    }

    @Test fun holdRampsUpWhenHotAndBackOffWhenCool() {
        val hold = FanHold()
        val hot = (1..10).map { hold.tick(85.0, 75) }
        assertTrue(hot.last() > hot.first())
        assertTrue(hot.last() > 60)
        val cool = (1..80).map { hold.tick(60.0, 75) }
        assertTrue(cool.last() < hot.last())
        assertEquals(0, cool.last())
    }

    @Test fun holdStaysWithinItsBounds() {
        val hold = FanHold(minDuty = 15, maxDuty = 90)
        assertTrue((1..50).map { hold.tick(120.0, 70) }.all { it <= 90 })
        assertTrue((1..200).map { hold.tick(20.0, 70) }.all { it >= 15 })
    }

    @Test fun aHotChipIsNeverLeftWithAQuietFan() {
        assertEquals(PowerFan.MIN_PERCENT, PowerFan.safe(0, 60.0))
        assertEquals(30, PowerFan.safe(10, 76.0))
        assertEquals(60, PowerFan.safe(10, 85.0))
        assertEquals(100, PowerFan.safe(10, 91.0))
        assertEquals(80, PowerFan.safe(80, 85.0))
        assertEquals(20, PowerFan.safe(20, null))
        assertEquals(50, PowerFan.safe(20, 60.0, thermalStatus = 3))
    }
}
