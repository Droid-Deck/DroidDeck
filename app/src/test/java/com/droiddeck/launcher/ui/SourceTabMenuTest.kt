package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreTab
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-port", application = android.app.Application::class)
class SourceTabMenuTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private fun showLibrary(width: Int = 360) {
        compose.setContent {
            DroidDeckTheme {
                var source by remember { mutableStateOf(LIBRARY_ALL) }
                Box(Modifier.width(width.dp)) {
                    LibraryFilters(listOf(Library.SOURCE_STEAM, Store.EPIC.id), source, { source = it }, manage = true)
                }
            }
        }
    }

    @Test fun portraitLibraryPicksASourceAndKeepsManageVisible() {
        showLibrary()
        compose.onNodeWithTag("library-manage-stores").assertIsDisplayed()
        val menu = compose.onNodeWithTag("tab-menu")
        menu.assert(hasText("All")).performClick()
        compose.onNodeWithTag("tab-menu:2").assertIsDisplayed().performClick()
        menu.assert(hasText(Store.EPIC.shortLabel))
    }

    @Test @Config(qualifiers = "w900dp-h500dp-land")
    fun wideLandscapeLibraryKeepsTheChips() {
        showLibrary(width = 740)
        compose.onNodeWithTag("tab-menu").assertDoesNotExist()
        compose.onNodeWithTag("library-source-epic").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w900dp-h500dp-land")
    fun narrowLibraryPaneUsesTheMenuEvenInLandscape() {
        showLibrary(width = 270)
        compose.onNodeWithTag("tab-menu").assertIsDisplayed()
    }

    @Test fun portraitStoreUsesTheMenuEvenWithOnlyTwoVisibleStores() {
        compose.setContent {
            DroidDeckTheme {
                var selected by remember { mutableStateOf(Store.EPIC.id) }
                StoreChips(
                    selected, null, listOf(StoreTab(Store.EPIC, true), StoreTab(Store.GOG, true), StoreTab(Store.EA, false)),
                    onStore = { selected = it.id }, onSettings = {}, onFocusChip = {},
                )
            }
        }
        val menu = compose.onNodeWithTag("tab-menu")
        menu.assert(hasText(Store.EPIC.shortLabel)).performClick()
        compose.onNodeWithTag("tab-menu:2").assertDoesNotExist()
        compose.onNodeWithTag("tab-menu:1").assertIsDisplayed().performClick()
        menu.assert(hasText(Store.GOG.shortLabel))
    }
}
