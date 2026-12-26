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

    @Test fun `hints run on the Snapdragon 8 Elite, 8 Elite Gen 5 and 8 Gen 2`() {
        assertTrue(GameThreadHints.supported("CQ8725S"))
        assertTrue(GameThreadHints.supported("SM8750"))
        assertTrue(GameThreadHints.supported("QTI SM8750"))
        assertTrue(GameThreadHints.supported("QTI SM8750P"))
        assertTrue(GameThreadHints.supported("SM8850"))
        assertTrue(GameThreadHints.supported("QTI SM8850"))
        assertTrue(GameThreadHints.supported("SM8850P"))
        assertTrue(GameThreadHints.supported("QTI SM8850P"))
        assertTrue(GameThreadHints.supported("SM8550"))
        assertTrue(GameThreadHints.supported("QCS8550"))
        assertFalse(GameThreadHints.supported("SM8650"))
        assertFalse(GameThreadHints.supported("SM8845"))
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
}
