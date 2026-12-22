package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibrarySectionsTest {
    // 5 ordinary tiles (0-4), a Non-Steam header, 3 shortcut tiles (5-7), a Not installed header, 2 more tiles (8-9).
    private val bounds = listOf(LibraryBoundary("ns", 5), LibraryBoundary("ni", 8))
    private fun tile(stop: LibraryStop?) = (stop as LibraryStop.Tile).index
    private fun header(stop: LibraryStop?) = (stop as LibraryStop.Header).key

    @Test fun movingDownFromTheLastOrdinaryRowReachesTheNonSteamHeader() {
        assertEquals("ns", header(LibrarySections.fromTile(bounds, 10, 3, 4, 1)))
        assertEquals(3, tile(LibrarySections.fromTile(bounds, 10, 3, 0, 1)))
    }

    @Test fun theNonSteamHeaderLeadsToItsFirstTileAndBackToTheLastOrdinaryRow() {
        assertEquals(5, tile(LibrarySections.fromHeader(bounds, 10, 3, 0, 1)))
        assertEquals(3, tile(LibrarySections.fromHeader(bounds, 10, 3, 0, -1)))
    }

    @Test fun theLastShortcutTileLeadsToNotInstalled() {
        assertEquals("ni", header(LibrarySections.fromTile(bounds, 10, 3, 7, 1)))
        assertEquals(8, tile(LibrarySections.fromHeader(bounds, 10, 3, 1, 1)))
        assertEquals(5, tile(LibrarySections.fromHeader(bounds, 10, 3, 1, -1)))
    }

    @Test fun movingUpFromTheFirstShortcutRowReachesItsHeader() {
        assertEquals("ns", header(LibrarySections.fromTile(bounds, 10, 3, 6, -1)))
        assertNull(LibrarySections.fromTile(bounds, 10, 3, 0, -1))
        assertNull(LibrarySections.fromTile(bounds, 10, 3, 9, 1))
    }

    @Test fun anEmptySectionIsSkippedBetweenHeaders() {
        val collapsed = listOf(LibraryBoundary("ns", 5), LibraryBoundary("ni", 5))
        assertEquals("ni", header(LibrarySections.fromHeader(collapsed, 5, 3, 0, 1)))
        assertEquals(3, tile(LibrarySections.fromHeader(collapsed, 5, 3, 0, -1)))
        assertNull(LibrarySections.fromHeader(collapsed, 5, 3, 1, 1))
        assertEquals("ns", header(LibrarySections.fromHeader(collapsed, 5, 3, 1, -1)))
    }

    @Test fun aHeaderAtTheTopHasNothingAbove() {
        val top = listOf(LibraryBoundary("ns", 0))
        assertNull(LibrarySections.fromHeader(top, 3, 3, 0, -1))
        assertEquals(0, tile(LibrarySections.fromHeader(top, 3, 3, 0, 1)))
    }

    @Test fun aLabelIsCrossedByColumn() {
        val label = listOf(LibraryBoundary("ni", 4, focusable = false))
        assertEquals(5, tile(LibrarySections.fromTile(label, 6, 3, 1, 1)))
        assertEquals(3, tile(LibrarySections.fromTile(label, 6, 3, 4, -1)))
    }

    @Test fun aLabelAfterACollapsedSectionLeadsUpToItsHeader() {
        // The shortcut picker: Non-Steam collapsed, Not installed shown as a label with 3 tiles under it.
        val picker = listOf(LibraryBoundary("ns", 2), LibraryBoundary("ni", 2, focusable = false))
        assertEquals("ns", header(LibrarySections.fromTile(picker, 5, 3, 2, -1)))
        assertEquals("ns", header(LibrarySections.fromTile(picker, 5, 3, 4, -1)))
        assertEquals("ns", header(LibrarySections.fromTile(picker, 5, 3, 1, 1)))
    }

    @Test fun aLabelBeforeAnEmptySectionLeadsDownToTheNextHeader() {
        val bounds = listOf(LibraryBoundary("label", 2, focusable = false), LibraryBoundary("ns", 2))
        assertEquals("ns", header(LibrarySections.fromTile(bounds, 4, 3, 0, 1)))
        assertEquals("ns", header(LibrarySections.fromTile(bounds, 4, 3, 2, -1)))
    }

    @Test fun gridItemsCountEveryHeaderBeforeThem() {
        assertEquals(2 + 0, LibrarySections.itemOf(bounds, 2, 0))
        assertEquals(2 + 5 + 1, LibrarySections.itemOf(bounds, 2, 5))
        assertEquals(2 + 8 + 2, LibrarySections.itemOf(bounds, 2, 8))
        assertEquals(2 + 5 + 0, LibrarySections.headerItem(bounds, 2, 0))
        assertEquals(2 + 8 + 1, LibrarySections.headerItem(bounds, 2, 1))
        assertTrue(LibrarySections.itemOf(bounds, 2, 4) < LibrarySections.headerItem(bounds, 2, 0))
    }
}
