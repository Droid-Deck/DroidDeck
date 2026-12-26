package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameThreadHintsTest {
    private fun stat(user: String, system: String) =
        "87 (Game ) worker (2)) S 1 2 3 4 5 6 7 8 9 10 $user $system 123 456 0".toByteArray()

    @Test fun `reads only user and system ticks despite parentheses in the task name`() {
        val row = stat("4294967301", "17")
        assertEquals(4294967318L, GameThreadHints.parseCpuTicks(row, row.size))
        val idle = stat("0", "0")
        idle.copyInto(row)
        assertEquals(0L, GameThreadHints.parseCpuTicks(row, idle.size))
    }

    @Test fun `a partial read cannot borrow digits from the previous task`() {
        val row = stat("34", "9876")
        val end = String(row).indexOf("9876") + 4
        for (size in -1..end) assertEquals(null, GameThreadHints.parseCpuTicks(row, size))
        assertEquals(9910L, GameThreadHints.parseCpuTicks(row, end + 1))
    }

    @Test fun `unreadable tick counters do not contribute to thread selection`() {
        for (row in listOf(stat("?", "6"), stat("2", "-3"), stat("", "8"), stat("9", ""),
            stat("9223372036854775808", "0"), stat("1", Long.MAX_VALUE.toString()), "missing".toByteArray())) {
            assertEquals(null, GameThreadHints.parseCpuTicks(row, row.size))
        }
    }

    @Test fun `hints run on the Snapdragon 8 Elite and 8 Gen 2`() {
        assertTrue(GameThreadHints.supported("CQ8725S"))
        assertTrue(GameThreadHints.supported("SM8750"))
        assertTrue(GameThreadHints.supported("QTI SM8750"))
        assertTrue(GameThreadHints.supported("QTI SM8750P"))
        assertTrue(GameThreadHints.supported("SM8550"))
        assertTrue(GameThreadHints.supported("QCS8550"))
        assertFalse(GameThreadHints.supported("SM8650"))
        assertFalse(GameThreadHints.supported("SM8850"))
        assertFalse(GameThreadHints.supported(""))
    }

    @Test fun `a thread joins above 60 percent and leaves under 15`() {
        assertEquals(emptySet<Int>(), GameThreadHints.pick(emptySet(), mapOf(1 to 0.55)))
        assertEquals(setOf(1), GameThreadHints.pick(emptySet(), mapOf(1 to 0.68)))
        assertEquals(setOf(1), GameThreadHints.pick(setOf(1), mapOf(1 to 0.25)))
        assertEquals(emptySet<Int>(), GameThreadHints.pick(setOf(1), mapOf(1 to 0.1)))
    }

    @Test fun `at most two threads, the boosted ones kept before busier newcomers`() {
        val busy = mapOf(1 to 0.2, 2 to 0.9, 3 to 0.8, 4 to 0.7, 5 to 0.95)
        assertEquals(setOf(1, 5), GameThreadHints.pick(setOf(1), busy))
    }

    @Test fun `a thread gone from proc is dropped`() {
        assertEquals(setOf(2), GameThreadHints.pick(setOf(1, 2), mapOf(2 to 0.7)))
    }

    @Test fun `a game at the panel's rate or a fraction of at least 60 holds pace`() {
        assertTrue(GameThreadHints.holdsPace(119.0, 120.0))
        assertTrue(GameThreadHints.holdsPace(60.5, 120.0))
        assertTrue(GameThreadHints.holdsPace(59.5, 60.0))
        assertFalse(GameThreadHints.holdsPace(92.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(105.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(3.0, 120.0))
    }

    @Test fun `a game held by vsync at 40 or 30 on a 120 Hz panel does not hold pace`() {
        assertFalse(GameThreadHints.holdsPace(40.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(30.0, 120.0))
        assertFalse(GameThreadHints.holdsPace(30.0, 60.0))
    }

    @Test fun `a game at its frame limit holds pace, and below it does not`() {
        assertTrue(GameThreadHints.holdsPace(40.0, 120.0, limit = 40))
        assertTrue(GameThreadHints.holdsPace(30.0, 60.0, limit = 30))
        assertFalse(GameThreadHints.holdsPace(40.0, 120.0, limit = 60))
        assertTrue(GameThreadHints.holdsPace(119.0, 120.0, limit = 120))
        assertTrue(GameThreadHints.holdsPace(30.0, 30.0, limit = 30))
    }

    @Test fun `a game below 59 fps without a limit does not hold pace`() {
        assertFalse(GameThreadHints.holdsPace(56.0, 60.0))
        assertFalse(GameThreadHints.holdsPace(56.0, 120.0))
    }

    @Test fun `threads are rarely scanned while a game holds pace and nothing is boosted`() {
        assertTrue((0..9).all { GameThreadHints.scanDue(it, emptySet()) })
        assertEquals(listOf(10, 20, 30), (10..35).filter { GameThreadHints.scanDue(it, emptySet()) })
        assertTrue(GameThreadHints.scanDue(13, setOf(42)))
    }

    private fun frameNs(rate: Double) = (1_000_000_000L / rate).toLong()

    @Test fun `a game on its target never reports an overrun`() {
        for ((rate, limit) in listOf(30 to 30, 40 to 40, 60 to 0, 60 to 60, 120 to 0, 120 to 120)) {
            for (jitter in listOf(0.99, 1.0, 1.01)) {
                val measured = rate * jitter
                assertTrue(GameThreadHints.holdsPace(measured, 120.0, limit))
                val timing = GameThreadHints.timing(measured, 120.0, limit)
                assertEquals(frameNs(rate.toDouble()), timing.targetNs)
                assertTrue("$measured fps, limit $limit", timing.actualNs <= timing.targetNs)
            }
        }
    }

    @Test fun `a game short of its limit reports its real frame time`() {
        val slow = GameThreadHints.timing(48.0, 120.0, limit = 120)
        assertEquals(frameNs(120.0), slow.targetNs)
        assertEquals(frameNs(48.0), slow.actualNs)
        val half = GameThreadHints.timing(20.0, 120.0, limit = 40)
        assertEquals(frameNs(40.0), half.targetNs)
        assertEquals(frameNs(20.0), half.actualNs)
    }

    @Test fun `a game below 59 fps without a limit reports an overrun`() {
        for ((rate, refresh) in listOf(56.0 to 60.0, 40.0 to 120.0, 30.0 to 60.0, 58.0 to 120.0)) {
            val timing = GameThreadHints.timing(rate, refresh)
            assertEquals(frameNs(60.0), timing.targetNs)
            assertEquals(frameNs(rate), timing.actualNs)
            assertTrue(timing.actualNs > timing.targetNs)
        }
    }

    @Test fun `the target is the limit, or the next rate the panel can hold`() {
        fun target(rate: Double, refresh: Double, limit: Int = 0) = GameThreadHints.timing(rate, refresh, limit).targetNs
        assertEquals(frameNs(45.0), target(30.0, 120.0, 45))
        assertEquals(frameNs(60.0), target(45.0, 120.0))
        assertEquals(frameNs(120.0), target(92.0, 120.0))
        assertEquals(frameNs(72.0), target(60.0, 144.0))
        assertEquals(frameNs(60.0), target(45.0, 60.0, 90))
        assertEquals(frameNs(48.0), target(40.0, 48.0))
    }

    @Test fun `a game faster than its limit reports its real frame time`() {
        val timing = GameThreadHints.timing(90.0, 120.0, limit = 60)
        assertEquals(frameNs(60.0), timing.targetNs)
        assertEquals(frameNs(90.0), timing.actualNs)
    }

    @Test fun `without usable frame times the fixed overrun stays`() {
        for (timing in listOf(GameThreadHints.timing(0.0, 120.0), GameThreadHints.timing(9.9, 120.0, limit = 30),
            GameThreadHints.timing(Double.NaN, 120.0), GameThreadHints.timing(60.0, 0.0))) {
            assertEquals(10_000_000L, timing.targetNs)
            assertEquals(15_000_000L, timing.actualNs)
        }
    }

    @Test fun `the frame rate uses the time that really passed`() {
        val second = 1_000_000_000L
        assertEquals(60.0, GameThreadHints.measuredFps(100, 5 * second, 289, 5 * second + 3_150_000_000L), 0.001)
        assertEquals(0.0, GameThreadHints.measuredFps(100, second, 100, second), 0.0)
        assertEquals(0.0, GameThreadHints.measuredFps(100, second, 160, second), 0.0)
        assertEquals(0.0, GameThreadHints.measuredFps(100, second, 40, 2 * second), 0.0)
    }
}
