package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleFramesTest {
    private val start = 5_000_000_000L

    @Test
    fun idleLoopsDrawAtSixtyOrThePanelRateIfLower() {
        for (hz in listOf(30, 60, 90, 120, 144)) {
            val gate = IdleFrameGate()
            val drawn = (0 until 10 * hz).count { gate.due(start + it * 1_000_000_000L / hz) }
            assertEquals("panel at $hz Hz", 10 * minOf(hz, 60), drawn)
        }
    }

    @Test
    fun idleLoopsShareTheDecisionForEachVsync() {
        val gate = IdleFrameGate()
        assertEquals(List(3) { true }, List(3) { gate.due(start) })
        assertEquals(List(2) { false }, List(2) { gate.due(start + 8_333_333) })
        assertEquals(List(2) { true }, List(2) { gate.due(start + 16_666_666) })
    }

    @Test
    fun aLongPauseDoesNotCauseCatchUpDraws() {
        val gate = IdleFrameGate()
        assertTrue(gate.due(start))
        val resumed = start + 1_000_000_000L
        assertTrue(gate.due(resumed))
        assertFalse(gate.due(resumed + 8_333_333))
        assertTrue(gate.due(resumed + 16_666_666))
    }
}
