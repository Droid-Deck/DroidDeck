package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryColumnsTest {
    @Test fun everySizeStepChangesTheColumnCountUntilOne() {
        val phone = (0..4).map { libraryColumns(width = 1080, base = 450, gap = 30, level = it) }
        assertEquals(listOf(4, 3, 2, 1, 1), phone)
        val tablet = (0..4).map { libraryColumns(width = 2400, base = 450, gap = 30, level = it) }
        assertEquals(listOf(7, 6, 5, 4, 3), tablet)
    }

    @Test fun onlySizesThatChangeTheColumnCountAreOffered() {
        for ((width, base) in listOf(1080 to 450, 1080 to 276, 2400 to 450, 400 to 450)) {
            val top = libraryTopLevel(width, base, gap = 30)
            val offered = (0..top).map { libraryColumns(width, base, gap = 30, level = it) }
            assertEquals(offered.distinct(), offered)
            if (top < 4) assertEquals(1, offered.last())
        }
        assertEquals(3, libraryTopLevel(width = 1080, base = 450, gap = 30))
        assertEquals(4, libraryTopLevel(width = 1080, base = 276, gap = 30))
    }
}
