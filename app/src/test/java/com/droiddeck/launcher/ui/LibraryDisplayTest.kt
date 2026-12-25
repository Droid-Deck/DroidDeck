package com.droiddeck.launcher.ui

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryDisplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
        LibraryDisplay.load(context)
    }

    @Test fun storeNamesDefaultOffAndStayPicked() {
        assertFalse(LibraryDisplay.storeNames)
        LibraryDisplay.toggleStoreNames(context)
        LibraryDisplay.load(context)
        assertTrue(LibraryDisplay.storeNames)
        LibraryDisplay.toggleStoreNames(context)
        LibraryDisplay.load(context)
        assertFalse(LibraryDisplay.storeNames)
    }

    @Test fun titleSizeAndRatingsDefaultOff() {
        assertFalse(LibraryDisplay.title)
        assertFalse(LibraryDisplay.size)
        assertFalse(LibraryDisplay.ratings)
    }

    @Test fun savedChoicesStillLoad() {
        LibraryDisplay.toggleTitle(context)
        LibraryDisplay.toggleSize(context)
        LibraryDisplay.toggleRatings(context)
        LibraryDisplay.load(context)
        assertTrue(LibraryDisplay.title)
        assertTrue(LibraryDisplay.size)
        assertTrue(LibraryDisplay.ratings)
    }

    @Test fun soundtracksFallBackFromARatingSortButGamesKeepIt() {
        assertEquals("metacriticDesc", librarySort("metacriticDesc", ratings = true))
        assertEquals("lastPlayed", librarySort("steamRatingDesc", ratings = false))
        assertEquals("titleAsc", librarySort("titleAsc", ratings = false))
    }
}
