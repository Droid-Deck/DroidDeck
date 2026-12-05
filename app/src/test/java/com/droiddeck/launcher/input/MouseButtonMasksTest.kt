package com.droiddeck.launcher.input

import org.junit.Assert.assertEquals
import org.junit.Test

class MouseButtonMasksTest {
    @Test fun oneMouseCannotReleaseAnotherMousesDrag() {
        val events = mutableListOf<Pair<Int, Int>>()
        val masks = MouseButtonMasks { edges, state -> events.add(edges to state) }
        masks.update(1, 1)
        masks.update(2, 0)
        masks.edge(2, 1, true)
        masks.update(1, 0)
        assertEquals(listOf(1 to 1), events)
        masks.update(2, 0)
        assertEquals(listOf(1 to 1, 1 to 0), events)
    }

    @Test fun globalCleanupDiscardsCachedMasks() {
        val events = mutableListOf<Pair<Int, Int>>()
        val masks = MouseButtonMasks { edges, state -> events.add(edges to state) }
        masks.edge(1, 1, true)
        masks.clear()
        masks.edge(1, 1, true)
        masks.edge(1, 1, false)
        assertEquals(listOf(1 to 1, 1 to 1, 1 to 0), events)
    }
}
