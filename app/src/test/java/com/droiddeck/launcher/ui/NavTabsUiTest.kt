package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Only the rendering and controller tests need a host activity.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h752dp-land", application = android.app.Application::class)
class NavTabsUiTest : NavTabsFixture() {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun sideRailShowsTheDownloadCountOnMoreWhenDownloadsIsShelved() {
        place("downloads", TabPlace.MORE)
        val s = state(downloads = 2)
        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus()) {
                    Box(Modifier.height(752.dp)) { SideRail(s, "steam", {}, {}, actions(), Modifier) }
                }
            }
        }
        compose.onNodeWithTag("rail-downloads").assertDoesNotExist()
        compose.onNode(hasTestTag("rail-more")).assertIsDisplayed()
        compose.onNode(hasText("2") and hasParentTag("rail-more"), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun morePageListsShelvedTabsWithTheirCount() {
        place("downloads", TabPlace.MORE)
        place("components", TabPlace.MORE)
        val s = state(downloads = 4)
        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus()) {
                    FocusGlideHost { Box(Modifier.fillMaxSize()) { MorePage(s, actions(), {}, Modifier.fillMaxSize()) } }
                }
            }
        }
        compose.onNodeWithTag("more-downloads").assertIsDisplayed()
        compose.onNodeWithTag("more-components").assertIsDisplayed()
        compose.onNode(hasText("4") and hasParentTag("more-downloads"), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun moreLayoutPersistsAndItsControlsWorkByTouchAndController() {
        place("downloads", TabPlace.MORE)
        place("components", TabPlace.MORE)
        val visible = mutableStateOf(true)
        var opened: String? = null
        val state = state(downloads = 4)
        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus()) {
                    FocusGlideHost {
                        if (visible.value) MorePage(state, actions(), { opened = it }, Modifier.fillMaxSize())
                    }
                }
            }
        }
        val toggle = compose.onNodeWithTag("more-layout")
        val edit = compose.onNodeWithTag("more-edit-tabs")
        val downloads = compose.onNodeWithTag("more-downloads")
        val original = downloads.getUnclippedBoundsInRoot()
        assertFalse(SessionPrefs.moreTabRows(ctx))
        compose.onNode(hasTestTag("more-layout") and hasContentDescription(ctx.getString(R.string.stores_view_list))).assertExists()
        toggle.performClick()
        val row = downloads.getUnclippedBoundsInRoot()
        assertTrue(row.right - row.left > original.right - original.left)
        assertTrue(row.bottom - row.top < original.bottom - original.top)
        compose.onNode(hasText("4") and hasParentTag("more-downloads"), useUnmergedTree = true).assertIsDisplayed()
        downloads.performClick()
        compose.runOnIdle { assertEquals("downloads", opened) }
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(SessionPrefs.moreTabRows(ctx))
            visible.value = true
        }
        assertEquals(row, downloads.getUnclippedBoundsInRoot())
        toggle.requestFocus()
        toggle.assertIsFocused()
        toggle.performKeyPress(pad(android.view.KeyEvent.KEYCODE_BUTTON_A))
        compose.runOnIdle { assertFalse(SessionPrefs.moreTabRows(ctx)) }
        assertEquals(original, downloads.getUnclippedBoundsInRoot())
        compose.onNode(hasTestTag("more-edit-tabs") and hasContentDescription(ctx.getString(R.string.more_edit_tabs))).assertExists()
        try {
            edit.performClick()
            compose.runOnIdle { assertTrue(MoreTabs.editing) }
        } finally {
            compose.runOnIdle { MoreTabs.editing = false }
        }
    }

    @Test fun backFromAShelvedTabReturnsToMore() {
        place("desktop", TabPlace.MORE)
        var back: androidx.activity.OnBackPressedDispatcher? = null
        compose.mainClock.autoAdvance = false
        compose.setContent {
            back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            DroidDeckTheme { FrontEndScreen(state(), actions(), page = null) }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("rail-more").performClick()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("more-desktop").performClick()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("more-desktop").assertDoesNotExist()
        compose.runOnIdle { back!!.onBackPressed() }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithTag("more-desktop").assertIsDisplayed()
    }

    @Test fun startupWithSteamHiddenNeverLandsOnABareComponentsSelection() {
        place("steam", TabPlace.HIDDEN)
        repeat(NavTabs.ALL.size) { moveTab("components", -1) }
        assertEquals("components", navigationKeys(state()).first())
        compose.mainClock.autoAdvance = false
        compose.setContent { DroidDeckTheme { FrontEndScreen(state(), actions(), page = null) } }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNode(hasText(ctx.getString(com.droiddeck.launcher.R.string.content_page_gone))).assertDoesNotExist()
        compose.onNode(hasTestTag("rail-desktop") and androidx.compose.ui.test.isSelected()).assertExists()
    }

    @Test fun aPageRequestedAtStartupIsOpenInTheFirstFrame() {
        var s by mutableStateOf(state(navigate = "downloads"))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DroidDeckTheme { FrontEndScreen(s, actions { s = state() }, page = null) }
        }
        compose.onNode(hasTestTag("rail-downloads") and androidx.compose.ui.test.isSelected()).assertExists()
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNode(hasTestTag("rail-downloads") and androidx.compose.ui.test.isSelected()).assertExists()
    }

    @Test fun aRestartedLauncherReturnsToItsSettingsSection() {
        var s by mutableStateOf(state(navigate = "setup:launcher"))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            DroidDeckTheme { FrontEndScreen(s, actions { s = state() }, page = null) }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.onNode(hasText(ctx.getString(R.string.setup_launcher_orientation))).assertExists()
    }

    @Test fun pageRequestsStartOnTheTabThatHoldsThePage() {
        assertEquals("downloads", tabForRequest("stores:downloads"))
        assertEquals("setup", tabForRequest("setup:launcher"))
        assertEquals("sync", tabForRequest(com.droiddeck.launcher.sync.SyncthingService.NAV))
        assertEquals("updates", tabForRequest("updates"))
        assertEquals(null, tabForRequest("components"))
    }

    @Test fun setupListMovesATabAcrossTheMoreLineWithTheControllerAndHidesWithItsSwitch() {
        compose.setContent {
            DroidDeckTheme {
                CompositionLocalProvider(LocalFrontFocus provides FrontFocus()) {
                    androidx.compose.foundation.layout.Column(Modifier.height(752.dp).verticalScroll(rememberScrollState())) {
                        TabsSettingsGroup(MenuHost(), state(), actions())
                    }
                }
            }
        }
        val last = NavTabs.listed(state()).last { it !in NavTabs.shelved }
        compose.onNodeWithTag("tab-row-$last").requestFocus()
        compose.onNodeWithTag("tab-row-$last").performKeyPress(pad(android.view.KeyEvent.KEYCODE_BUTTON_Y))
        compose.onNodeWithTag("tab-row-$last").performKeyPress(pad(android.view.KeyEvent.KEYCODE_DPAD_DOWN))
        compose.onNodeWithTag("tab-row-$last").performKeyPress(pad(android.view.KeyEvent.KEYCODE_BUTTON_Y))
        compose.runOnIdle { assertTrue(last in NavTabs.shelved) }
        compose.onNodeWithTag("tab-shown-desktop").performClick()
        compose.runOnIdle { assertFalse("desktop" in navigationKeys(state())) }
        compose.onNodeWithTag("tab-shown-setup").performClick()
        compose.runOnIdle { assertTrue("setup" in navigationKeys(state())) }
    }

    private fun pad(code: Int) = androidx.compose.ui.input.key.KeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))

    private fun hasParentTag(tag: String) = androidx.compose.ui.test.hasAnyAncestor(hasTestTag(tag))

    private fun actions(onNavigated: () -> Unit = {}) = FrontEndActions(
        onNavigated = onNavigated,
        onPlay = {}, onPlayDesktopUi = {}, onSteamGame = {}, onDesktop = {}, onEmulator = {}, onRom = {}, onResume = {},
        onSteamSettings = {}, onDesktopSettings = {}, onInstallPackage = {}, onRemovePackage = {},
        onRuntime = {}, onFrameGenPick = {}, onProtons = {}, onComponents = {},
        onPerformance = {}, onRoms = {}, onFiles = {}, onLogs = {},

        onSetPhantomProcessLimit = { _, _ -> }, onRemoveDesktop = {},
    )
}
