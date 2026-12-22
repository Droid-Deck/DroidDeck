package com.droiddeck.launcher.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land", application = android.app.Application::class)
class FrontEndScreenFocusDetachTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun removingFocusedPaneItemAndEntryDoesNotCrashOnCustomEnter() {
        val focus = FrontFocus()
        var showModCard by mutableStateOf(true)

        compose.setContent {
            CompositionLocalProvider(LocalFrontFocus provides focus) {
                Column(
                    Modifier
                        .focusProperties { enter = { focus.paneEntry() } }
                        .focusGroup(),
                ) {
                    if (showModCard) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .testTag("nexus-mod")
                                .paneItem("nexus:42")
                                .paneEntry()
                                .focusable(),
                        )
                    } else {
                        Box(
                            Modifier
                                .size(48.dp)
                                .testTag("fallback")
                                .focusable(),
                        )
                    }
                }
            }
        }

        compose.runOnIdle {
            focus.items.getValue("nexus:42").requestFocus()
        }
        compose.onNodeWithTag("nexus-mod").assertIsFocused()

        // Removing the focused node triggers FocusInvalidationManager -> rootViewRequestFocus ->
        // performCustomEnter(paneEntry()) during onEndApplyChanges, before DisposableEffect.onDispose.
        compose.runOnIdle { showModCard = false }
        compose.waitForIdle()

        assertEquals(0, focus.attached["nexus:42"] ?: 0)
        assertEquals(0, focus.primaryAttached)
        assertSame(FocusRequester.Default, focus.paneEntry())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun removingFocusedRailEntryDoesNotCrashOnCustomEnter() {
        val focus = FrontFocus()
        var showRailItem by mutableStateOf(true)

        compose.setContent {
            CompositionLocalProvider(LocalFrontFocus provides focus) {
                Column(
                    Modifier
                        .focusProperties { enter = { focus.railEntry("nexus") } }
                        .focusGroup(),
                ) {
                    if (showRailItem) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .testTag("rail-nexus")
                                .focusRequester(focus.railFor("nexus"))
                                .frontFocusAttach(focus, FrontFocusSlot.RAIL, "nexus")
                                .focusable(),
                        )
                    } else {
                        Box(
                            Modifier
                                .size(48.dp)
                                .testTag("rail-other")
                                .focusable(),
                        )
                    }
                }
            }
        }

        compose.runOnIdle {
            focus.railFor("nexus").requestFocus()
        }
        compose.onNodeWithTag("rail-nexus").assertIsFocused()

        compose.runOnIdle { showRailItem = false }
        compose.waitForIdle()

        assertEquals(0, focus.railAttached["nexus"] ?: 0)
        assertSame(FocusRequester.Default, focus.railEntry("nexus"))
    }

    @Test
    fun rebindingPaneItemAndDetachingFirstTileUpdatesCountsSynchronously() {
        val focus = FrontFocus()
        var itemId by mutableStateOf("nexus:1")
        var showFirstTile by mutableStateOf(true)

        compose.setContent {
            CompositionLocalProvider(LocalFrontFocus provides focus) {
                Column {
                    Box(
                        Modifier
                            .size(48.dp)
                            .paneItem(itemId)
                            .focusable(),
                    )
                    if (showFirstTile) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .firstTile()
                                .focusable(),
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        assertEquals(1, focus.attached["nexus:1"])
        assertEquals(1, focus.firstTileAttached)

        compose.runOnIdle {
            itemId = "nexus:2"
            showFirstTile = false
        }
        compose.waitForIdle()

        assertEquals(0, focus.attached["nexus:1"] ?: 0)
        assertEquals(1, focus.attached["nexus:2"])
        assertEquals(0, focus.firstTileAttached)
    }
}
