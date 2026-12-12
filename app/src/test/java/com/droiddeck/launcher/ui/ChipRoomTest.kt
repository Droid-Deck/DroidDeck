package com.droiddeck.launcher.ui

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

class ChipRoomTest {
    private val chips = (0 until 6).map { Rect(it * 100f, 0f, it * 100f + 90f, 40f) }

    private fun scroll(at: Int, value: Int, viewport: Int = 350) =
        roomyScroll(viewport, 590 - viewport, value, chips.getOrNull(at - 1), chips[at], chips.getOrNull(at + 1))

    @Test fun aChipKeepsItsNeighbourInViewOnBothSides() {
        assertEquals(40, scroll(at = 2, value = 0))
        assertEquals(140, scroll(at = 3, value = 40))
        assertEquals(100, scroll(at = 2, value = 240))
    }

    @Test fun aChipWithRoomDoesNotScroll() = assertEquals(0, scroll(at = 1, value = 0))

    @Test fun theFirstAndLastChipsReachTheEnds() {
        assertEquals(0, scroll(at = 0, value = 120))
        assertEquals(240, scroll(at = 5, value = 120))
    }

    @Test fun aChipIsCentredWhereItsNeighboursDoNotFit() = assertEquals(145, scroll(at = 2, value = 0, viewport = 200))

    @Test fun aSelectionIsKeptInViewWhileTheRingRestsOnAnotherTab() {
        val room = RoomTarget(0, 0)
        assertEquals(3, room.of(3, 0))
        assertEquals(3, room.of(3, 0))
    }

    @Test fun theRingIsKeptInViewOnceItMoves() {
        val room = RoomTarget(3, 0)
        assertEquals(1, room.of(3, 1))
        assertEquals(3, room.of(3, null))
    }
}
