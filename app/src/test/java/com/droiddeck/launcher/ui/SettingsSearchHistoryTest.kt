package com.droiddeck.launcher.ui

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SettingsSearchHistoryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() = SettingsSearchHistory.clear(context)

    @Test fun newestComesFirstAndARepeatMovesUp() {
        listOf("font", "cpu", "Font ").forEach { SettingsSearchHistory.add(context, it) }
        assertEquals(listOf("Font", "cpu"), SettingsSearchHistory.items)
    }

    @Test fun blankSearchesAreNotKept() {
        SettingsSearchHistory.add(context, "  ")
        assertEquals(emptyList<String>(), SettingsSearchHistory.items)
    }

    @Test fun onlyTheLatestAreKept() {
        (1..SettingsSearchHistory.MAX + 2).forEach { SettingsSearchHistory.add(context, "search $it") }
        assertEquals(SettingsSearchHistory.MAX, SettingsSearchHistory.items.size)
        assertEquals("search ${SettingsSearchHistory.MAX + 2}", SettingsSearchHistory.items.first())
    }

    @Test fun savedSearchesLoadInOrderUntilCleared() {
        listOf("one", "two, \"three\"").forEach { SettingsSearchHistory.add(context, it) }
        SettingsSearchHistory.load(context)
        assertEquals(listOf("two, \"three\"", "one"), SettingsSearchHistory.items)
        SettingsSearchHistory.clear(context)
        SettingsSearchHistory.load(context)
        assertEquals(emptyList<String>(), SettingsSearchHistory.items)
    }
}
