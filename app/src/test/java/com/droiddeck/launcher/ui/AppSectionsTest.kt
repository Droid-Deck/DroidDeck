package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppSectionsTest {
    @Test fun withoutFavoritesItIsOnePlainGrid() {
        val s = AppSections(0, 10)
        for (i in 0 until 10) assertEquals(i, s.gridIndex(i))
        assertEquals(5, s.below(1, 4))
        assertEquals(9, s.below(5, 4))
        assertEquals(9, s.below(7, 4))
        assertNull(s.below(8, 4))
        assertEquals(1, s.above(5, 4))
        assertNull(s.above(3, 4))
        assertEquals(0, s.entryAt(-1))
        assertEquals(6, s.entryAt(6))
        assertEquals(9, s.entryAt(40))
    }

    @Test fun headersShiftTheGridItems() {
        val s = AppSections(3, 8)
        assertEquals(1, s.gridIndex(0))
        assertEquals(3, s.gridIndex(2))
        assertEquals(5, s.gridIndex(3))
        assertEquals(9, s.gridIndex(7))
        for (item in -1..3) assertNull(s.entryAt(item))
        assertEquals(3, s.entryAt(4))
        assertEquals(3, s.entryAt(5))
        assertEquals(7, s.entryAt(9))
    }

    @Test fun movesKeepTheColumnAcrossSectionsOfDifferentLength() {
        // Four columns: favorites 0..5 in rows of 4 and 2, the rest 6..12 in rows of 4 and 3.
        val s = AppSections(6, 13)
        assertEquals(4, s.below(0, 4))
        assertEquals(5, s.below(3, 4))
        assertEquals(6, s.below(4, 4))
        assertEquals(7, s.below(5, 4))
        assertEquals(10, s.below(6, 4))
        assertEquals(12, s.below(9, 4))
        assertNull(s.below(10, 4))
        assertEquals(4, s.above(6, 4))
        assertEquals(5, s.above(7, 4))
        assertEquals(5, s.above(9, 4))
        assertEquals(1, s.above(5, 4))
        assertEquals(6, s.above(10, 4))
        assertNull(s.above(2, 4))
    }

    @Test fun aShortRestTakesTheMoveFromAnyColumn() {
        val s = AppSections(4, 5)
        assertEquals(4, s.below(3, 4))
        assertEquals(0, s.above(4, 4))
    }

    @Test fun allFavoritesHaveNoSecondSection() {
        val s = AppSections(6, 6)
        assertEquals(6, s.gridIndex(5))
        assertEquals(5, s.below(2, 4))
        assertNull(s.below(4, 4))
        assertEquals(1, s.above(5, 4))
        assertNull(s.above(3, 4))
        assertNull(s.entryAt(3))
    }

    @Test fun anEntryBelongsToTheFavoritesOrToTheRest() {
        assertEquals(0..2, AppSections(3, 8).sectionOf(2))
        assertEquals(3..7, AppSections(3, 8).sectionOf(3))
        assertEquals(0..9, AppSections(0, 10).sectionOf(4))
        assertEquals(0..5, AppSections(6, 6).sectionOf(5))
    }

    @Test fun arrangingASectionLeavesTheOtherEntriesInPlace() {
        val all = listOf("a", "FAV1", "b", "FAV2", "c")
        assertEquals(listOf("a", "FAV2", "b", "FAV1", "c"), arrangeSection(all, listOf("FAV2", "FAV1")))
        assertEquals(listOf("c", "FAV1", "a", "FAV2", "b"), arrangeSection(all, listOf("c", "a", "b")))
        assertEquals(listOf("b", "a"), arrangeSection(listOf("a", "b"), listOf("b", "a")))
    }
}
