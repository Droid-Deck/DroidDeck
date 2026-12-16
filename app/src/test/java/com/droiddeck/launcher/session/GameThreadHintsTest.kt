package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameThreadHintsTest {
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
}
