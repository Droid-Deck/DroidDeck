package com.droiddeck.launcher.ui

import android.content.Context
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

    @Test fun titleAndSizeDefaultOff() {
        assertFalse(LibraryDisplay.title)
        assertFalse(LibraryDisplay.size)
    }

    @Test fun listRowsKeepTheirSmallPictureUntilChanged() {
        assertFalse(LibraryDisplay.banner)
        LibraryDisplay.showBanner(context, true)
        LibraryDisplay.load(context)
        assertTrue(LibraryDisplay.banner)
    }

    @Test fun savedChoicesStillLoad() {
        LibraryDisplay.toggleTitle(context)
        LibraryDisplay.toggleSize(context)
        LibraryDisplay.load(context)
        assertTrue(LibraryDisplay.title)
        assertTrue(LibraryDisplay.size)
    }
}
