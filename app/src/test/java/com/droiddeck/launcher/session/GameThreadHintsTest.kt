package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameThreadHintsTest {
    @Test fun `hints support any non-blank SoC and compute dynamic targets`() {
        assertTrue(GameThreadHints.supported("CQ8725S"))
        assertTrue(GameThreadHints.supported("SM8750"))
        assertTrue(GameThreadHints.supported("SM8650"))
        assertFalse(GameThreadHints.supported(""))

        assertEquals(16_666_666L, GameThreadHints.targetDurationNs(60, 120f, 0))
        assertEquals(16_666_666L, GameThreadHints.targetDurationNs(0, 120f, 0))
        assertEquals(8_333_333L, GameThreadHints.targetDurationNs(120, 120f, 0))
        assertEquals(16_666_666L * 11 / 10, GameThreadHints.actualWorkDurationNs(0, 16_666_666L))
        assertEquals(16_666_666L, GameThreadHints.actualWorkDurationNs(60, 16_666_666L))
        assertEquals(16_666_666L * 11 / 10, GameThreadHints.actualWorkDurationNs(20, 16_666_666L))
    }

    @Test fun `a thread joins above 85 percent and leaves under 25`() {
        assertEquals(emptySet<Int>(), GameThreadHints.pick(emptySet(), mapOf(1 to 0.80)))
        assertEquals(setOf(1), GameThreadHints.pick(emptySet(), mapOf(1 to 0.88)))
        assertEquals(setOf(1), GameThreadHints.pick(setOf(1), mapOf(1 to 0.30)))
        assertEquals(emptySet<Int>(), GameThreadHints.pick(setOf(1), mapOf(1 to 0.20)))
    }

    @Test fun `at most three threads, the boosted ones kept before busier newcomers`() {
        val busy = mapOf(1 to 0.3, 2 to 0.9, 3 to 0.88, 4 to 0.86, 5 to 0.95)
        assertEquals(setOf(1, 2, 5), GameThreadHints.pick(setOf(1), busy))
    }

    @Test fun `a thread gone from proc is dropped`() {
        assertEquals(setOf(2), GameThreadHints.pick(setOf(1, 2), mapOf(2 to 0.9)))
    }

    @Test fun `a game at the panel's rate or a fraction of it holds pace`() {
        assertTrue(GameThreadHints.holdsPace(119.0, 120.0))
        assertTrue(GameThreadHints.holdsPace(60.5, 120.0))
        assertTrue(GameThreadHints.holdsPace(30.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(16.0, 48.0))
        assertFalse(GameThreadHints.holdsPace(92.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(105.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(3.0, 120.0))
    }

    @Test fun `measured fps divides frame delta by elapsed seconds and rejects invalid intervals`() {
        assertEquals(25.0, GameThreadHints.measuredFps(100L, 1_000_000_000L, 190L, 4_600_000_000L), 0.01)
        assertEquals(60.0, GameThreadHints.measuredFps(0L, 0L, 180L, 3_000_000_000L), 0.01)
        assertEquals(0.0, GameThreadHints.measuredFps(100L, 1_000L, 130L, 1_000L), 0.0)
        assertEquals(0.0, GameThreadHints.measuredFps(100L, 2_000L, 130L, 1_000L), 0.0)
        assertEquals(0.0, GameThreadHints.measuredFps(100L, 1_000L, 90L, 2_000_000_000L), 0.0)
    }
}
