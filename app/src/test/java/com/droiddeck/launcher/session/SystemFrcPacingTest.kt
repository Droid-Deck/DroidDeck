package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemFrcPacingTest {
    private val refresh = 1e9 / 120

    private fun refreshes(vararg n: Int): List<Long> = n.map { (it * refresh).toLong() }

    private fun check(pattern: List<Long>, repeats: Int): Boolean {
        val intervals = (0 until repeats).flatMap { pattern }.toLongArray()
        return SystemFrcPacing.isUneven(intervals, intervals.size, intervals.sum())
    }

    @Test
    fun `a wobbly 30 like Persona 3 Reload's own limiter is uneven`() {
        // Measured on a 120 Hz Honor: half on time, the rest one or two refreshes early or late in pairs.
        val wobble = refreshes(4, 4, 3, 5, 4, 4, 2, 6, 4, 3, 5, 4)
        assertTrue(check(wobble, 30))
    }

    @Test
    fun `a steady 30 with a little jitter is even`() {
        val steady = listOf(33_000_000L, 34_000_000L, 33_300_000L, 33_600_000L)
        assertFalse(check(steady, 100))
    }

    @Test
    fun `a steady 60 is even`() {
        assertFalse(check(refreshes(2), 400))
    }

    @Test
    fun `a rate the interpolation does not take is left alone`() {
        // About 45 fps: neither 30 nor 60, so no tip about evening it out.
        assertFalse(check(refreshes(2, 3, 3), 150))
    }

    @Test
    fun `too few frames decide nothing`() {
        assertFalse(check(refreshes(4, 4, 3, 5, 4, 4, 2, 6), 5))
    }

    private var now = 1_000_000_000L

    /** Feeds a wobbly 30 for [seconds]; returns how many times the listener fired. */
    private fun feedWobble(seconds: Double): Int {
        var calls = 0
        SystemFrcPacing.listener = { calls++ }
        val wobble = refreshes(4, 4, 3, 5, 4, 4, 2, 6, 4, 3, 5, 4)
        val end = now + (seconds * 1e9).toLong()
        var i = 0
        while (now < end) {
            SystemFrcPacing.onGameFrame(now)
            now += wobble[i++ % wobble.size]
        }
        SystemFrcPacing.listener = null
        return calls
    }

    @Test
    fun `two uneven windows in a row show the tip`() {
        SystemFrcPacing.reset()
        assertEquals(1, feedWobble(20.5))
    }

    @Test
    fun `a pause between uneven windows starts the count over`() {
        SystemFrcPacing.reset()
        assertEquals(0, feedWobble(10.5))
        now += 2_000_000_000L
        assertEquals(0, feedWobble(10.5))
    }
}
