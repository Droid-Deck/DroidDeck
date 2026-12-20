package com.droiddeck.launcher.ui

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class PortsViewTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
        PortsView.sort = PortSort.SUGGESTED
    }

    @Test fun sortDefaultsToSuggested() {
        PortsView.sort = PortSort.TITLE_DESC
        PortsView.load(context)
        assertEquals(PortSort.SUGGESTED, PortsView.sort)
    }

    @Test fun everyChosenSortSurvivesARestart() {
        PortSort.entries.forEach { sort ->
            PortsView.sortBy(context, sort)
            PortsView.sort = PortSort.SUGGESTED
            PortsView.load(context)
            assertEquals(sort, PortsView.sort)
        }
    }

    @Test fun anUnknownSavedSortFallsBackToSuggested() {
        SessionPrefs.setPortsSort(context, "removed")
        PortsView.load(context)
        assertEquals(PortSort.SUGGESTED, PortsView.sort)
    }

    @Test fun theRecompsSortLeavesTheLibrarySortAlone() {
        SessionPrefs.setStoresSort(context, "titleDesc")
        PortsView.sortBy(context, PortSort.POPULAR)
        assertEquals("titleDesc", SessionPrefs.storesSort(context))
    }
}
