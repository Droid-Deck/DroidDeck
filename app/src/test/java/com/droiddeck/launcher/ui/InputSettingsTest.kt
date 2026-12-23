package com.droiddeck.launcher.ui

import android.content.Context
import android.app.Presentation
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import com.droiddeck.launcher.input.*
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SessionService
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w1000dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InputSettingsTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun reset() {
        context.getSharedPreferences("input-profiles", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("input-surfaces", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("controller", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test @Config(sdk = [28, 34]) fun inputSettingsUseThePresentationPopup() {
        var closed = false
        compose.setContent { DroidDeckTheme {
            androidx.compose.runtime.CompositionLocalProvider(LocalPresentationWindow provides true) {
                InputSettingsDialog(onBack = { closed = true }, onChanged = {})
            }
        } }
        compose.onNode(isPopup()).assertExists()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        fun back() = compose.runOnIdle {
            val popup = checkNotNull(KeyWindows.topOn(Display.DEFAULT_DISPLAY)).rootView
            for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP))
                popup.dispatchKeyEvent(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_BACK))
        }
        back()
        compose.onNodeWithTag("input-profile-game").assertExists()
        assertFalse(closed)
        back()
        assertTrue(closed)
    }

    @Test @Config(sdk = [28, 34]) fun presentationWithoutAnActivityContextOpensSettingsAndEditsOnItsOwnDisplay() {
        val editing = mutableStateOf(false)
        compose.setContent { DroidDeckTheme {
            val registry = checkNotNull(androidx.activity.compose.LocalActivityResultRegistryOwner.current)
            androidx.compose.runtime.CompositionLocalProvider(
                LocalPresentationWindow provides true,
                androidx.compose.ui.platform.LocalContext provides context,
                androidx.activity.compose.LocalActivityResultRegistryOwner provides registry,
            ) {
                if (editing.value) InputSurfaceDialog(InputProfile.GAME, {}, {}, role = InputRole.PRIMARY)
                else InputSettingsDialog(onBack = {}, onChanged = {})
            }
        } }
        compose.onNodeWithTag("input-profile-game").assertExists()
        compose.runOnIdle { editing.value = true }
        compose.onNodeWithText(context.getString(R.string.input_display_unavailable)).assertDoesNotExist()
        compose.onNodeWithTag("input-layout-canvas").assertExists()
    }

    @Test @Config(sdk = [28, 34]) fun nativePresentationBackReachesTheInnermostEditorFirst() {
        val calls = mutableListOf<String>()
        val menu = com.droiddeck.launcher.xr.MenuOwner { calls += "menu" }.apply { resume() }
        val settings = mutableStateOf(true)
        val editing = mutableStateOf(true)
        val properties = androidx.compose.ui.window.DialogProperties()
        compose.setContent { DroidDeckTheme {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalPresentationWindow provides true,
                androidx.activity.compose.LocalOnBackPressedDispatcherOwner provides menu,
            ) {
                if (settings.value) InputEditorDialog({ calls += "dismiss" }, properties) {
                    androidx.activity.compose.BackHandler { calls += "settings"; settings.value = false }
                    if (editing.value) InputEditorDialog({ calls += "discard" }, properties) {
                        androidx.activity.compose.BackHandler { calls += "confirm"; editing.value = false }
                    }
                }
            }
        } }
        repeat(3) { compose.runOnIdle { menu.onBackPressedDispatcher.onBackPressed() } }
        assertEquals(listOf("confirm", "settings", "menu"), calls)
        menu.destroy()
    }

    @Test @Config(sdk = [28, 34]) fun nativePresentationBackHonorsTheAlertBeforeTheEditor() {
        val calls = mutableListOf<String>()
        val menu = com.droiddeck.launcher.xr.MenuOwner { calls += "menu" }.apply { resume() }
        val alert = mutableStateOf(true)
        val dismissible = mutableStateOf(false)
        compose.setContent { DroidDeckTheme {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalPresentationWindow provides true,
                androidx.activity.compose.LocalOnBackPressedDispatcherOwner provides menu,
            ) {
                InputEditorDialog({ calls += "dismiss" }, androidx.compose.ui.window.DialogProperties()) {
                    androidx.activity.compose.BackHandler { calls += "editor" }
                    if (alert.value) GlideAlertDialog(
                        onDismissRequest = { calls += "alert"; alert.value = false },
                        confirmButton = {},
                        properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = dismissible.value),
                    )
                }
            }
        } }
        fun back() = compose.runOnIdle { menu.onBackPressedDispatcher.onBackPressed() }
        back()
        assertTrue(calls.isEmpty())
        dismissible.value = true
        back()
        assertEquals(listOf("alert"), calls)
        back()
        assertEquals(listOf("alert", "editor"), calls)
        menu.destroy()
    }

    @Test fun inputCaptureCanOpenWithoutADialogWindow() {
        compose.setContent { DroidDeckTheme {
            androidx.compose.runtime.CompositionLocalProvider(LocalPresentationWindow provides true) {
                InputCaptureDialog(onDismiss = {}, onPick = {})
            }
        } }
        compose.onNode(isPopup()).assertExists()
        compose.onNodeWithText(context.getString(R.string.input_capture_hint)).assertExists()
    }

    @Test fun cornerTapSharesTheInGamePreferenceWhileSettingsAreOpen() {
        SessionPrefs.setDrawerCornerTap(context, false)
        var changes = 0
        compose.setContent { DroidDeckTheme {
            InputSettingsPage(onBack = {}, onChanged = { changes++ }, embedded = true)
        } }
        val toggle = compose.onNodeWithTag("setting-corner-tap")
        val off = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.widgets_off))
        val on = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.widgets_on))
        toggle.performScrollTo().assert(off).performClick()
        compose.runOnIdle {
            assertTrue(SessionPrefs.drawerCornerTap(context))
            assertEquals(1, changes)
        }
        toggle.assert(on)
        compose.runOnIdle { SessionPrefs.setDrawerCornerTap(context, false) }
        toggle.assert(off)
        compose.runOnIdle { assertEquals(1, changes) }
    }

    @Test fun cornerTapSearchOpensTheControllerRow() {
        val result = SettingsIndex.search(context, "corner tap").single { it.title == R.string.input_corner_tap }
        assertEquals(SettingsSection.CONTROLLER, result.section)
        val label = context.getString(result.title)
        SettingsJump.to(label)
        compose.setContent { DroidDeckTheme { InputSettingsPage(onBack = {}, embedded = true) } }
        compose.onNodeWithText(label).assertIsDisplayed()
        compose.runOnIdle { assertNull(SettingsJump.target) }
    }

    @Test fun controllerSearchResultsOpenTheirRows() {
        val queries = mapOf(
            "rumble" to R.string.ctrl_rumble,
            "dead zone" to R.string.ctrl_dead_zone,
            "joycon" to R.string.ctrl_joycon_vr,
            "guide button" to R.string.drawer_steam_menu,
            "qam" to R.string.drawer_open_qam,
            "droiddeck menu" to R.string.shortcuts_dd_menu,
            "input lag" to R.string.input_measure,
        )
        compose.setContent { DroidDeckTheme { InputSettingsPage(onBack = {}, embedded = true) } }
        for ((query, title) in queries) {
            val result = SettingsIndex.search(context, query).single { it.title == title }
            assertEquals(SettingsSection.CONTROLLER, result.section)
            val label = context.getString(result.title)
            compose.runOnIdle { SettingsJump.to(label) }
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.runOnIdle { assertNull(SettingsJump.target) }
        }
    }

    @Test @Config(qualifiers = "nb-rNO-w1000dp-h900dp")
    fun cornerTapIsSearchableByNorwegianCorner() {
        val result = SettingsIndex.search(context, "hjørne").single { it.title == R.string.input_corner_tap }
        assertEquals(SettingsSection.CONTROLLER, result.section)
    }

    @Test fun commandSymbolsAreSelectableForAnyCustomButton() {
        val element = mutableStateOf(InputSurfaceElement(InputControl.A, .1f, .1f, .2f, .2f, name = "Custom button"))
        compose.setContent { DroidDeckTheme {
            androidx.compose.foundation.layout.Column { InputElementProperties(element.value) { element.value = it } }
        } }
        var current = context.getString(R.string.input_button_text)
        for (code in listOf(InputButtonIcons.MENU, InputButtonIcons.KEYBOARD, InputButtonIcons.STEAM, InputButtonIcons.QUICK_ACCESS)) {
            compose.onNodeWithText(current).performClick()
            current = InputButtonIcons.label(context, code)
            compose.onNodeWithText(current).performScrollTo().performClick()
            compose.runOnIdle { assertEquals(code, element.value.icon) }
        }
    }

    @Test fun steamAndDesktopQuickSettingsOpenTheSameInputLibrary() {
        val mode = mutableStateOf(SessionService.MODE_STEAM)
        var opened = 0
        compose.setContent { DroidDeckTheme {
            ModeSheetRows(ModeSettings(mode = mode.value, resolution = "auto", hdr = false, hdrReason = null,
                touchMode = "auto", suspendPolicy = "auto", oscMode = "auto", directAudio = null, mic = null),
                ModeSettingsActions(onResolution = {}, onHdr = {}, onTouch = {}, onSuspendPolicy = {}, onOsc = {},
                    onInputSettings = { opened++ }, onDirectAudio = {}, onMic = {}, onDismiss = {}), SheetTab.CONTROLS)
        } }
        compose.onNodeWithText(context.getString(R.string.ctrl_edit)).performClick()
        compose.runOnIdle { assertEquals(1, opened); mode.value = SessionService.MODE_DESKTOP }
        compose.onNodeWithText(context.getString(R.string.ctrl_edit)).performClick()
        compose.runOnIdle { assertEquals(2, opened) }
    }

    @Test fun quickMenuOnlyPicksAProfileForTheMode() {
        val original = InputLibraries.read(context)
        compose.setContent { DroidDeckTheme {
            androidx.compose.foundation.layout.Column { InputQuickSettings(rememberMenuHost(), desktop = true) }
        } }
        compose.onNodeWithTag("setting-input-part-PHYSICAL").assertDoesNotExist()
        compose.onNodeWithTag("setting-input-profile").performClick()
        compose.onNodeWithText(context.getString(R.string.flow_profile_game), substring = false).performClick()
        compose.runOnIdle {
            val changed = InputLibraries.read(context)
            assertEquals(InputProfile.GAME, changed.activeId(true))
            assertEquals(original.profiles, changed.profiles)
            assertEquals(original.compileActive(false), changed.compileActive(false))
        }
        compose.onNodeWithTag("setting-input-profile").performClick()
        compose.onNodeWithText(context.getString(R.string.flow_default_profile, context.getString(R.string.flow_profile_desktop)), substring = false).performClick()
        compose.runOnIdle {
            val changed = InputLibraries.read(context)
            assertEquals(InputProfiles.AUTO, changed.selection(true).profile)
            assertEquals(InputProfile.DESKTOP, changed.activeId(true))
        }
    }

    @Test fun actionDraftSurvivesRouteAndTypeChanges() {
        var saved: InputAction? = null
        compose.setContent { DroidDeckTheme { InputActionEditor(InputControl.RS, InputAction.Scroll(27f, true), "Right stick", {}, { saved = it }) } }
        compose.onNodeWithText(context.getString(R.string.flow_route_pad), substring = false).performClick()
        compose.onNodeWithText(context.getString(R.string.flow_route_none), substring = false).performClick()
        compose.onNodeWithText(context.getString(R.string.flow_route_keys), substring = false).performClick()
        compose.onNodeWithText(context.getString(R.string.input_scroll_speed, 27)).assertExists()
        compose.onNodeWithTag("setting-action-type").performClick()
        compose.onNodeWithText(context.getString(R.string.input_mouse_click)).performClick()
        compose.onNodeWithTag("setting-action-type").performClick()
        compose.onNodeWithText(context.getString(R.string.input_scroll)).performClick()
        compose.onNodeWithTag("input-action-save").performClick()
        compose.runOnIdle { assertEquals(InputAction.Scroll(27f, true), saved) }
    }

    @Test fun bindingEditorPersistsDisabledWithoutChangingTouchControls() {
        var changed = false
        compose.setContent { DroidDeckTheme { InputSettingsPage({}, { changed = true }) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-physical").performScrollTo().performClick()
        compose.onNodeWithTag("input-buttons-pad").assertExists()
        compose.onNodeWithText(context.getString(R.string.flow_route_none), substring = false).performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(changed)
            val profile = InputProfiles.read(context, InputProfile.GAME)
            assertEquals(InputAction.Disabled, profile.action(InputRole.PHYSICAL, InputControl.A))
            assertEquals(InputAction.Native(), profile.action(InputRole.SECONDARY, InputControl.A))
        }
    }

    @Test fun addingCreatesAnUnassignedElementAtTheCanvasCenterWithoutAnotherTouch() {
        var changed = false
        val library = InputLibraries.read(context)
        val layout = library.layout(InputProfile.GAME, InputRole.SECONDARY)!!
        compose.setContent { DroidDeckTheme { InputSurfaceDialog(InputProfile.GAME, {}, { changed = true },
            role = InputRole.PRIMARY, layoutId = layout.id, bindingsId = library.profile(InputProfile.GAME).binding(InputRole.SECONDARY)) } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).performClick()
        compose.onNodeWithText(context.getString(R.string.input_element_button), substring = false).performClick()
        compose.onNodeWithTag("input-editor-panel").assertExists()
        compose.onNodeWithTag("input-editor-done").performClick()
        compose.runOnIdle {
            assertTrue(changed)
            val updated = InputLibraries.read(context)
            val added = updated.layout(InputProfile.GAME, InputRole.SECONDARY)!!.elements.single { e -> layout.elements.none { it.id == e.id } }
            assertEquals(InputAction.Disabled, updated.compile(InputProfile.GAME).elementAction(InputRole.SECONDARY, added.id, added.control))
            assertEquals(.5f, added.x + added.width / 2, .01f)
        }
    }

    @Test fun aNewProfileIsIndependentAndDoesNotBecomeActive() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithText(context.getString(R.string.input_new_profile)).performScrollTo().performClick()
        compose.onNodeWithTag("input-name").performTextInput("Minecraft")
        compose.onNodeWithText(context.getString(R.string.gesture_save_changes)).performClick()
        compose.runOnIdle {
            val library = InputLibraries.read(context)
            val created = library.profiles.single { it.name == "Minecraft" }
            for (role in InputRole.entries) assertNotEquals(library.profile(InputProfile.GAME).binding(role), created.binding(role))
            assertNotEquals(library.layout(InputProfile.GAME, InputRole.SECONDARY)!!.id, library.layout(created.id, InputRole.SECONDARY)!!.id)
            assertEquals(InputProfiles.AUTO, library.selected)
        }
    }

    @Test fun theProfileListSaysWhichProfileIsInUse() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo()
            .assert(hasText(context.getString(R.string.flow_in_use_game), substring = true))
        compose.onNodeWithTag("input-profile-desktop").performScrollTo()
            .assert(hasText(context.getString(R.string.flow_in_use_desktop), substring = true))
    }

    @Test fun openingAProfileDoesNotActivateItAndBackKeepsItsContext() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-desktop").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-physical").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.flow_route_none), substring = false).performScrollTo().performClick()
        compose.onNodeWithTag("input-buttons-pad").assertExists()
        compose.onNodeWithTag("input-buttons-done").performClick()
        compose.onNodeWithTag("input-part-secondary").assertExists()
        compose.runOnIdle { assertEquals(InputProfiles.AUTO, InputLibraries.read(context).selected) }
    }

    @Test fun profileCreationCanExplicitlyShareOnlyPhysicalControls() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithText(context.getString(R.string.input_new_profile)).performScrollTo().performClick()
        compose.onNodeWithTag("input-name").performTextInput("Shared controls")
        compose.onNodeWithTag("input-share-physical").performClick()
        compose.onNodeWithText(context.getString(R.string.gesture_save_changes)).performClick()
        compose.runOnIdle {
            val library = InputLibraries.read(context)
            val created = library.profiles.single { it.name == "Shared controls" }
            assertEquals(library.profile("game").binding(InputRole.PHYSICAL), created.binding(InputRole.PHYSICAL))
            assertNotEquals(library.profile("game").binding(InputRole.SECONDARY), created.binding(InputRole.SECONDARY))
        }
    }

    @Test fun hidingEditorToolsPreservesPlacedElements() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.SECONDARY)!!
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.SECONDARY)) } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).performClick()
        compose.onNodeWithText(context.getString(R.string.input_element_button)).performClick()
        compose.onNodeWithTag("input-layout-canvas").performTouchInput { click(center) }
        compose.onNodeWithText(context.getString(R.string.common_close)).performClick()
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_hide_tools)).performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).assertDoesNotExist()
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performClick()
        compose.runOnIdle { assertEquals(layout.elements.size + 1, InputLibraries.read(context).layout("game", InputRole.SECONDARY)!!.elements.size) }
    }

    @Test fun localToolsCanMoveAndExpandWithoutMovingTheCanvas() {
        val library = InputLibraries.read(context)
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = library.layout("game", InputRole.SECONDARY)!!.id, bindingsId = library.profile("game").binding(InputRole.SECONDARY)) } }
        compose.runOnIdle {
            val window = ShadowDialog.getLatestDialog().window!!
            assertEquals(android.view.WindowManager.LayoutParams.MATCH_PARENT, window.attributes.width)
            assertEquals(android.view.WindowManager.LayoutParams.MATCH_PARENT, window.attributes.height)
        }
        val canvas = compose.onNodeWithTag("input-layout-canvas").fetchSemanticsNode().boundsInRoot
        val before = compose.onNodeWithTag("input-editor-tools").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("input-editor-tools").performTouchInput { swipe(center, center + androidx.compose.ui.geometry.Offset(250f, 150f), 500) }
        val after = compose.onNodeWithTag("input-editor-tools").fetchSemanticsNode().boundsInRoot
        assertTrue(after.left > before.left + 100f)
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).assertIsDisplayed()
        assertEquals(canvas, compose.onNodeWithTag("input-layout-canvas").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).assertDoesNotExist()
    }

    @Test fun deckPresetOffersItsRealElementsAndTheCommonEditor() {
        InputLibraries.update(context) { it.useLayout("game", InputRole.SECONDARY, InputLibraries.DECK, shared = true) }
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-secondary").performScrollTo().performClick()
        compose.onNodeWithTag("input-element-legacy:l4").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("input-binding-a").assertDoesNotExist()
    }

    @Test fun mouseTrackpadPresetIsEditableLikeAnyOtherLayout() {
        InputLibraries.update(context) { it.useLayout("game", InputRole.SECONDARY, InputLibraries.TRACKPAD, shared = true) }
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-secondary").performScrollTo().performClick()
        compose.onNodeWithTag("input-element-legacy:right-pad").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("input-surface-secondary").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("input-binding-a").assertDoesNotExist()
    }

    @Test fun primaryScreenOffersItsActualElementsAndTheCommonEditor() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-primary").performScrollTo().performClick()
        compose.onNodeWithTag("input-element-legacy:a").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("input-binding-a").assertDoesNotExist()
        compose.onNodeWithTag("input-surface-primary").performScrollTo().performClick()
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).assertIsDisplayed()
        compose.onNodeWithTag("input-layout-canvas").assertExists()
    }

    @Test fun everyScreenOpensWithItsEditorFirst() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        val tops = listOf("primary", "secondary").map { screen ->
            compose.onNodeWithTag("input-part-$screen").performScrollTo().performClick()
            val top = compose.onNodeWithTag("input-surface-$screen").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
            compose.onNodeWithText(context.getString(R.string.mode_back)).performClick()
            top
        }
        assertEquals(tops[1], tops[0])
    }

    @Test fun deviceSettingsAreInlineBelowProfiles() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-more").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.ctrl_dead_zone)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("input-profile-game").performScrollTo().assertIsDisplayed()
    }

    @Test fun migratedPadClicksRemainEditableWithoutChangingMovement() {
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-desktop").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-secondary").performScrollTo().performClick()
        compose.onNodeWithTag("input-click-legacy:right-pad").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.flow_route_none), substring = false).performScrollTo().performClick()
        compose.onNodeWithTag("input-action-save").performClick()
        compose.runOnIdle {
            val library = InputLibraries.read(context)
            val pad = library.layout("desktop", InputRole.SECONDARY)!!.elements.first { it.control == InputControl.RIGHT_PAD }
            val profile = library.compile("desktop")
            assertEquals(InputAction.Disabled, profile.elementClickAction(InputRole.SECONDARY, pad))
            assertEquals(InputAction.Pointer(), profile.elementAction(InputRole.SECONDARY, pad.id, pad.control))
        }
    }

    @Test @Config(sdk = [34]) fun secondarySettingsCanOpenAnActivityDialogAndCloseCleanly() {
        val displayId = ShadowDisplayManager.addDisplay("w640dp-h480dp", ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_EXTERNAL"))
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        val open = mutableStateOf(true)
        try {
            compose.setContent { DroidDeckTheme {
                val host = androidx.compose.ui.platform.LocalContext.current.findActivity() as androidx.activity.ComponentActivity
                if (open.value) InputDisplayContent(host, display, { open.value = false }) { InputSettingsPage({ open.value = false }) }
            } }
            compose.onNodeWithText(context.getString(R.string.input_new_profile)).performScrollTo().performClick()
            compose.onNodeWithTag("input-name").assertExists()
            compose.runOnIdle {
                assertTrue(ShadowDialog.getShownDialogs().filterIsInstance<Presentation>().any { it.isShowing && it.display.displayId == displayId })
                val dialog = ShadowDialog.getShownDialogs().last { it !is Presentation && it.isShowing }
                assertEquals(Display.DEFAULT_DISPLAY, dialog.window?.decorView?.display?.displayId)
                open.value = false
            }
            compose.runOnIdle { assertTrue(ShadowDialog.getShownDialogs().none { it.isShowing }) }
        } finally { ShadowDisplayManager.removeDisplay(displayId) }
    }

    @Test @Config(sdk = [34]) fun unavailableDisplayDismissesSettingsWithoutCrashing() {
        val displayId = ShadowDisplayManager.addDisplay("w640dp-h480dp", ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_EXTERNAL"))
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        ShadowDisplayManager.removeDisplay(displayId)
        val open = mutableStateOf(true)
        compose.setContent { DroidDeckTheme {
            val host = androidx.compose.ui.platform.LocalContext.current.findActivity() as androidx.activity.ComponentActivity
            if (open.value) InputDisplayContent(host, display, { open.value = false }) { InputSettingsPage({}) }
        } }
        compose.runOnIdle {
            assertFalse(open.value)
            assertTrue(ShadowDialog.getShownDialogs().none { it.isShowing })
        }
    }

    @Test @Config(sdk = [34]) fun mainEditorOpenedFromSecondarySettingsUsesAnActivityWindow() {
        val displayId = ShadowDisplayManager.addDisplay("w640dp-h480dp", ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_EXTERNAL"))
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        val open = mutableStateOf(true)
        try {
            compose.setContent { DroidDeckTheme {
                val host = androidx.compose.ui.platform.LocalContext.current.findActivity() as androidx.activity.ComponentActivity
                if (open.value) InputDisplayContent(host, display, { open.value = false }) {
                    InputSurfaceDialog("game", { open.value = false }, {}, role = InputRole.PRIMARY)
                }
            } }
            compose.onNodeWithTag("input-layout-canvas").assertExists()
            compose.runOnIdle {
                assertTrue(ShadowDialog.getShownDialogs().none { it is Presentation && it.display.displayId == Display.DEFAULT_DISPLAY })
                val editor = ShadowDialog.getShownDialogs().last { it !is Presentation && it.isShowing }
                assertEquals(Display.DEFAULT_DISPLAY, editor.window?.decorView?.display?.displayId)
                open.value = false
            }
            compose.runOnIdle { assertTrue(ShadowDialog.getShownDialogs().none { it.isShowing }) }
        } finally { ShadowDisplayManager.removeDisplay(displayId) }
    }

    @Test @Config(sdk = [34]) fun auxiliaryEditorUsesThatDisplayAndSurvivesItsRemoval() {
        val displayId = ShadowDisplayManager.addDisplay("w640dp-h480dp", ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_EXTERNAL"))
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        assertTrue(SecondScreenDisplays.available(context.getSystemService(DisplayManager::class.java)).any { it.id == displayId })
        val previous = SessionState.secondScreenDisplay
        SessionState.secondScreenDisplay = displayId
        val open = mutableStateOf(true)
        try {
            compose.setContent { DroidDeckTheme { if (open.value) InputSurfaceDialog("game", { open.value = false }, {}) } }
            compose.onNodeWithText(context.getString(R.string.input_editor_remote)).assertExists()
            compose.onAllNodesWithText(context.getString(R.string.input_editor_add)).assertCountEquals(1)
            compose.onNodeWithText(context.getString(R.string.input_hide_tools)).assertDoesNotExist()
            assertEquals(0f, compose.onNodeWithTag("input-layout-canvas").fetchSemanticsNode().boundsInRoot.top, 1f)
            compose.runOnIdle {
                assertTrue(ShadowDialog.getShownDialogs().filterIsInstance<Presentation>().any { it.isShowing && it.display.displayId == displayId })
            }
            compose.onNodeWithTag("input-layout-canvas").performTouchInput { click(percentOffset(.25f, .25f)) }
            compose.onAllNodesWithText(context.getString(R.string.input_properties)).onFirst().performClick()
            compose.onNodeWithTag("input-action-save").assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.flow_route_none), substring = false).performScrollTo().performClick()
            compose.runOnIdle {
                assertTrue(ShadowDialog.getShownDialogs().any { it !is Presentation && it.isShowing && it.window?.decorView?.display?.displayId == Display.DEFAULT_DISPLAY })
                ShadowDisplayManager.removeDisplay(displayId)
            }
            compose.onNodeWithTag("input-action-save").assertIsDisplayed()
            compose.onNodeWithTag("input-action-save").performClick()
            compose.onNodeWithText(context.getString(R.string.input_display_unavailable)).assertExists()
            compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
            compose.runOnIdle {
                assertFalse(open.value)
                assertEquals(InputAction.Disabled, InputProfiles.read(context, "game").elementAction(InputRole.SECONDARY, "legacy:left-pad", InputControl.LEFT_PAD))
            }
        } finally {
            SessionState.secondScreenDisplay = previous
            if (display.isValid) ShadowDisplayManager.removeDisplay(displayId)
        }
    }

    @Test fun elementPropertiesEditOpacityLabelsAndOfferImages() {
        val element = mutableStateOf(InputSurfaceElement(InputControl.A, .1f, .1f, .2f, .2f, "custom", name = "Custom button"))
        val action = mutableStateOf<InputAction?>(null)
        compose.setContent { DroidDeckTheme {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                InputElementProperties(element.value, action.value) { element.value = it }
            }
        } }
        compose.onNodeWithTag("setting-element-opacity").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(60f) }
        compose.runOnIdle { assertEquals(.6f, element.value.opacity, .001f) }
        compose.onNodeWithTag("setting-element-label").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(element.value.showLabel) }
        compose.onNodeWithText(context.getString(R.string.input_button_text)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.screen_key_image)).assertExists()
        compose.runOnIdle { element.value = element.value.copy(icon = InputButtonIcons.MENU) }
        compose.onNodeWithTag("setting-element-label").assertDoesNotExist()
        compose.runOnIdle { element.value = InputSurfaceElement(InputControl.LEFT_PAD, .1f, .1f, .4f, .4f, "pad", InputElementKind.TRACKPAD, "Pad") }
        compose.onNodeWithTag("setting-element-label").assertDoesNotExist()
        compose.onNodeWithTag("setting-element-opacity").assertExists()
        for (kind in listOf(InputElementKind.DPAD, InputElementKind.STICK)) {
            compose.runOnIdle { element.value = InputSurfaceElement(kind.control, .1f, .1f, .4f, .4f, "imported:0", kind, "WASD"); action.value = InputAction.Directions(17, 32, 31, 30) }
            compose.onNodeWithTag("setting-element-label").performScrollTo().performClick()
            compose.runOnIdle { assertFalse(element.value.showLabel); action.value = InputAction.Native() }
            compose.onNodeWithTag("setting-element-label").assertDoesNotExist()
            compose.runOnIdle { action.value = InputAction.Directions(0, 0, 0, 0, listOf(16, 18, 44, 46)) }
            if (kind == InputElementKind.STICK) compose.onNodeWithTag("setting-element-label").assertExists()
            else compose.onNodeWithTag("setting-element-label").assertDoesNotExist()
        }
        compose.runOnIdle { element.value = InputSurfaceElement(InputControl.LS, .1f, .1f, .4f, .4f, "legacy:left-stick", InputElementKind.STICK, "Move") }
        compose.onNodeWithTag("setting-element-label").assertExists()
    }

    @Test fun editorScalesEveryControlAndRestoresStockPositions() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.SECONDARY)!!
        assertEquals(InputLibraries.DECK, layout.id)
        val round = mutableStateOf(0)
        compose.setContent { DroidDeckTheme { androidx.compose.runtime.key(round.value) { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.SECONDARY)) } } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_reset_positions)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("input-editor-scale").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(80f) }
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        val scaled = InputLibraries.read(context).layouts.first { it.id == layout.id }
        assertEquals(layout.elements.scaled(.8f), scaled.elements)
        compose.runOnIdle { round.value = 1 }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_reset_positions)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(layout.elements, InputLibraries.read(context).layouts.first { it.id == layout.id }.elements) }
    }

    @Test fun editorSnapChoiceIsRemembered() {
        com.droiddeck.launcher.input.ControllerPrefs.setSnap(context, true)
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.SECONDARY)!!
        val round = mutableStateOf(0)
        compose.setContent { DroidDeckTheme { androidx.compose.runtime.key(round.value) { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.SECONDARY)) } } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("setting-editor-snap").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.widgets_off), substring = false).performClick()
        compose.runOnIdle { assertFalse(com.droiddeck.launcher.input.ControllerPrefs.snap(context)) }
        compose.runOnIdle { round.value = 1 }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("setting-editor-snap").performScrollTo().assert(hasText(context.getString(R.string.widgets_off), substring = true))
        com.droiddeck.launcher.input.ControllerPrefs.setSnap(context, true)
    }

    @Test fun clearingAControlsNameStillSaves() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.PRIMARY)!!
        val target = layout.elements.first { !it.dpadPiece }
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY, layoutId = layout.id,
            bindingsId = library.profile("game").binding(InputRole.PRIMARY), initialSelection = target.id) } }
        compose.onNodeWithTag("input-editor-appearance").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextClearance()
        compose.onNodeWithTag("input-editor-done").performClick()
        compose.onNodeWithText(context.getString(R.string.input_save_failed)).assertDoesNotExist()
        compose.runOnIdle {
            val saved = InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!.elements.first { it.id == target.id }
            assertEquals(target.name, saved.name)
        }
    }

    @Test fun undoRestoresAHiddenQuickButton() {
        val library = InputLibraries.read(context)
        val before = library.layout("game", InputRole.PRIMARY)!!
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = before.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("setting-editor-quick-keyboard").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_undo)).performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(before.style.hidden, InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!.style.hidden) }
    }

    @Test fun quickButtonTogglesInTheEditorHideBuiltInButtonsWithoutDeletingThem() {
        val library = InputLibraries.read(context)
        val before = library.layout("game", InputRole.PRIMARY)!!
        val round = mutableStateOf(0)
        compose.setContent { DroidDeckTheme { androidx.compose.runtime.key(round.value) { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = before.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("setting-editor-quick-keyboard").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle {
            val after = InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!
            assertEquals(before.elements.map { it.id }, after.elements.map { it.id })
            assertEquals(setOf(InputCommand.KEYBOARD), after.style.hidden)
            round.value = 1
        }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("setting-editor-quick-keyboard").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle { assertTrue(InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!.style.hidden.isEmpty()) }
    }

    @Test fun duplicatingACustomButtonCopiesWhatItDoes() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.SECONDARY)!!
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.SECONDARY)) } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithText(context.getString(R.string.input_editor_add)).performClick()
        compose.onNodeWithText(context.getString(R.string.input_element_button), substring = false).performClick()
        compose.onNodeWithText(context.getString(R.string.flow_route_keys), substring = false).performScrollTo().performClick()
        compose.onNodeWithTag("input-editor-duplicate").performClick()
        compose.onNodeWithTag("input-editor-done").performClick()
        compose.runOnIdle {
            val updated = InputLibraries.read(context)
            val added = updated.layout("game", InputRole.SECONDARY)!!.elements.filter { e -> layout.elements.none { it.id == e.id } }
            assertEquals(2, added.size)
            val profile = updated.compile("game")
            assertEquals(InputAction.Keys(listOf(28)), profile.elementAction(InputRole.SECONDARY, added[0].id, added[0].control))
            assertEquals(InputAction.Keys(listOf(28)), profile.elementAction(InputRole.SECONDARY, added[1].id, added[1].control))
            assertEquals(added[0].x + .03f, added[1].x, .001f)
        }
    }

    @Test @Config(qualifiers = "w960dp-h400dp-land")
    fun aShortWideBinderKeepsItsDrawingAndEveryControlReachable() {
        InputLibraries.update(context) { l ->
            val id = l.profile(InputProfile.GAME).binding(InputRole.PHYSICAL)
            l.withPreset(l.preset(id).let { p -> p.copy(controls = p.controls + listOf(InputControl.A, InputControl.B, InputControl.X, InputControl.Y,
                InputControl.LB, InputControl.RB).associateWith { InputAction.Keys(listOf(57)) }) })
        }
        var root: android.view.View? = null
        compose.setContent { root = androidx.compose.ui.platform.LocalView.current; DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-physical").performScrollTo().performClick()
        compose.onNodeWithTag("input-buttons-changed").assertExists()
        val pad = compose.onNodeWithTag("input-buttons-pad").fetchSemanticsNode().boundsInRoot
        assertTrue("drawing height ${pad.height}", pad.height >= 180f * context.resources.displayMetrics.density - 1f)
        val drawing = compose.runOnIdle { generateSequence(listOf(root!!)) { views ->
            views.filterIsInstance<android.view.ViewGroup>().flatMap { g -> (0 until g.childCount).map(g::getChildAt) }.ifEmpty { null }
        }.flatten().filterIsInstance<InputSurfaceEditorView>().first() }
        val y = compose.runOnIdle { drawing.elements.first { it.id == "legacy:y" } }
        compose.onNodeWithTag("input-buttons-pad").performTouchInput {
            click(androidx.compose.ui.geometry.Offset((y.x + y.width / 2) * width, (y.y + y.height / 2) * height))
        }
        compose.runOnIdle { assertEquals("legacy:y", drawing.selected) }
        compose.onNodeWithTag("input-other-right-click").performScrollTo().performClick()
        compose.onAllNodesWithText(InputControl.RIGHT_CLICK.label, substring = false).assertCountEquals(2)
    }

    @Test fun theGameBinderGoesBackToTheSharedActionByDroppingTheOverride() {
        val library = InputLibraries.update(context) { it.withGameControl(false, "620", "Portal 2", InputControl.A, InputAction.Disabled) }
        val target = InputEditorTarget(InputRole.PHYSICAL, InputProfile.GAME, library.activePart(false, InputRole.PHYSICAL, "620").bindings, null,
            scope = "Portal 2", gameEdit = GameInputEdit(false, "620", "Portal 2", InputRole.PHYSICAL))
        compose.setContent { DroidDeckTheme { InputEditorWindow(target, {}, {}) } }
        compose.onNodeWithText(context.getString(R.string.flow_editing, "Portal 2")).assertExists()
        compose.onNodeWithTag("input-buttons-changed").assertExists()
        compose.onNodeWithTag("input-buttons-reset").performScrollTo().performClick()
        compose.runOnIdle {
            val updated = InputLibraries.read(context)
            assertTrue(updated.games.isEmpty())
            assertEquals(library.bindings, updated.bindings)
        }
        compose.onNodeWithTag("input-buttons-changed").assertDoesNotExist()
    }

    @Test fun theProfilePageSetsWhatItIsTheDefaultFor() {
        InputLibraries.update(context) { it.duplicateProfile(InputProfile.GAME, "Racing", "racing") }
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-profile-racing").performScrollTo().performClick()
        compose.onNodeWithTag("setting-profile-default").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.flow_both_modes)).performClick()
        compose.runOnIdle {
            val library = InputLibraries.read(context)
            assertEquals("racing", library.steam); assertEquals("racing", library.desktop)
        }
        compose.onNodeWithTag("setting-profile-default").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.flow_no_mode)).performClick()
        compose.runOnIdle {
            val library = InputLibraries.read(context)
            assertEquals(InputProfile.GAME, library.steam); assertEquals(InputProfile.DESKTOP, library.desktop)
        }
    }

    @Test fun gamesWithTheirOwnControlsAreListedAndCanBeReset() {
        InputLibraries.update(context) { it.withGameControl(false, "620", "Portal 2", InputControl.A, InputAction.Disabled) }
        compose.setContent { DroidDeckTheme { InputSettingsPage({}) } }
        compose.onNodeWithTag("input-game-620").performScrollTo().assertExists()
        compose.onAllNodesWithText("Portal 2", substring = true).onFirst().assertExists()
        compose.onNodeWithText(context.getString(R.string.flow_clear)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.flow_clear_title, "Portal 2")).assertExists()
        compose.runOnIdle { assertTrue(InputLibraries.read(context).games.isNotEmpty()) }
        compose.onNodeWithText(context.getString(R.string.common_ok)).performClick()
        compose.runOnIdle { assertTrue(InputLibraries.read(context).games.isEmpty()) }
    }

    @Test fun layoutsCanBeImportedAndExported() {
        val source = java.io.File(context.cacheDir, "jump.icp").apply {
            writeText("""{"name":"Jump keys","elements":[{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_SPACE"],"scale":1.0,"x":0.8,"y":0.7,"text":"Jump"}]}""")
        }
        val target = java.io.File(context.cacheDir, "out.icp").apply { delete() }
        val registry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>, input: I,
                options: androidx.core.app.ActivityOptionsCompat?) {
                dispatchResult(requestCode, android.net.Uri.fromFile(if (input is String) target else source))
            }
        }
        val owner = object : androidx.activity.result.ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        compose.setContent { androidx.compose.runtime.CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides owner) {
            DroidDeckTheme { InputSettingsPage({}) }
        } }
        compose.onNodeWithTag("input-profile-game").performScrollTo().performClick()
        compose.onNodeWithTag("input-part-primary").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.input_saved_layouts)).performScrollTo().performClick()
        compose.onNodeWithTag("layout-manage-${InputLibraries.OVERLAY}").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.screen_key_layout_export)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.common_close)).performClick()
        compose.onNodeWithTag("input-layout-import").performScrollTo().performClick()
        compose.waitUntil(5_000) { InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!.name == "Jump keys" }
        val imported = InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!
        assertEquals(InputLayoutScreen.MAIN, imported.screen)
        assertEquals(InputAction.Keys(listOf(57)), InputLibraries.read(context).compile("game").elementAction(InputRole.PRIMARY, imported.elements.single().id, InputControl.A))
        compose.onNodeWithText(context.getString(R.string.input_saved_layouts)).performScrollTo().performClick()
        compose.onNodeWithTag("layout-manage-${imported.id}").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.screen_key_layout_export)).performClick()
        compose.waitUntil(5_000) { target.isFile && target.length() > 0 }
        assertEquals(source.readText().let { org.json.JSONObject(it).getString("name") }, org.json.JSONObject(target.readText()).getString("name"))
        assertEquals("KEY_SPACE", org.json.JSONObject(target.readText()).getJSONArray("elements").getJSONObject(0).getJSONArray("bindings").getString(0))
    }

    @Test fun buttonSizeRegeneratesTheGamepadAndUndoesAsOneStep() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.PRIMARY)!!
        val (_, metrics) = InputLibraries.primaryDisplay(context)
        assertNotNull(OnScreenLayout.generatedSize(context, layout, metrics.widthPixels, metrics.heightPixels))
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        val slider = compose.onNodeWithTag("input-editor-scale").performScrollTo()
        slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "100%"))
        for (value in listOf(110f, 125f)) slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(value) }
        compose.onNodeWithText(context.getString(R.string.input_editor_undo)).performScrollTo().performClick()
        slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "100%"))
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(125f) }
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle {
            val saved = InputLibraries.read(context).layouts.first { it.id == layout.id }
            assertEquals(1.25f, saved.scale)
            assertNotNull(OnScreenLayout.generatedSize(context, saved, metrics.widthPixels, metrics.heightPixels))
            assertNotEquals(layout.elements.first { it.id == "legacy:a" }.y, saved.elements.first { it.id == "legacy:a" }.y)
        }
    }

    @Test fun buttonSizeResizesOnlyTheSelectedControlAndEverythingWithoutASelection() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.PRIMARY)!!
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } }
        fun editor() = generateSequence(listOf<android.view.View>(ShadowDialog.getLatestDialog().window!!.decorView)) { views ->
            views.filterIsInstance<android.view.ViewGroup>().flatMap { g -> (0 until g.childCount).map(g::getChildAt) }.ifEmpty { null }
        }.flatten().filterIsInstance<InputSurfaceEditorView>().first()
        val stock = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.runOnIdle { editor().onSelect("legacy:a") }
        val slider = compose.onNodeWithTag("input-editor-scale").performScrollTo()
        slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "100%"))
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(150f) }
        val one = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        assertEquals(stock.getValue("legacy:a").width * 1.5f, one.getValue("legacy:a").width, .002f)
        for (id in listOf("legacy:b", "legacy:x", "legacy:ls")) stock.getValue(id).let { e -> one.getValue(id).let { o ->
            assertEquals(id, e.x, o.x, .0001f); assertEquals(id, e.y, o.y, .0001f); assertEquals(id, e.width, o.width, .0001f) } }
        compose.runOnIdle { editor().onSelect("legacy:up") }
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(150f) }
        val pad = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        for (id in listOf("legacy:up", "legacy:down", "legacy:left", "legacy:right")) assertEquals(id, stock.getValue(id).height * 1.5f, pad.getValue(id).height, .002f)
        compose.runOnIdle { assertEquals(4, editor().artworkDpad().size) }
        compose.runOnIdle { editor().onSelect(null) }
        slider.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "100%"))
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(110f) }
        val all = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        assertEquals(stock.getValue("legacy:ls").width * 1.1f, all.getValue("legacy:ls").width, .003f)
        assertEquals(stock.getValue("legacy:a").width * 1.65f, all.getValue("legacy:a").width, .004f)
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1.1f, InputLibraries.read(context).layouts.first { it.id == layout.id }.scale) }
    }

    @Test fun undoAfterResizingAControlAgainKeepsAnotherControlsMove() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.PRIMARY)!!
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } }
        fun editor() = generateSequence(listOf<android.view.View>(ShadowDialog.getLatestDialog().window!!.decorView)) { views ->
            views.filterIsInstance<android.view.ViewGroup>().flatMap { g -> (0 until g.childCount).map(g::getChildAt) }.ifEmpty { null }
        }.flatten().filterIsInstance<InputSurfaceEditorView>().first()
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.runOnIdle { editor().onSelect("legacy:a") }
        fun slider() = compose.onNodeWithTag("input-editor-scale").performScrollTo()
        slider().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(150f) }
        val resized = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        compose.runOnIdle {
            val view = editor()
            view.onBeginEdit(view.rendered(), view.width, view.height)
            view.onChange(listOf(view.rendered().first { it.id == "legacy:b" }.let { it.copy(x = it.x - .1f) }))
        }
        val moved = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        assertEquals(resized.getValue("legacy:b").x - .1f, moved.getValue("legacy:b").x, .002f)
        compose.runOnIdle { editor().onSelect("legacy:a") }
        slider().assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "100%"))
        slider().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(120f) }
        compose.onNodeWithText(context.getString(R.string.input_editor_undo)).performClick()
        val undone = compose.runOnIdle { editor().rendered().associateBy { it.id } }
        assertEquals(moved.getValue("legacy:b").x, undone.getValue("legacy:b").x, .0001f)
        assertEquals(resized.getValue("legacy:a").width, undone.getValue("legacy:a").width, .0001f)
    }

    @Test fun buttonSizeShowsTheGamepadWhereItWillBeSaved() {
        val library = InputLibraries.read(context)
        val layout = library.layout("game", InputRole.PRIMARY)!!
        assertEquals(InputLibraries.OVERLAY, layout.id)
        val round = mutableStateOf(0)
        compose.setContent { DroidDeckTheme { androidx.compose.runtime.key(round.value) { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = layout.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } } }
        fun editor() = generateSequence(listOf<android.view.View>(ShadowDialog.getLatestDialog().window!!.decorView)) { views ->
            views.filterIsInstance<android.view.ViewGroup>().flatMap { g -> (0 until g.childCount).map(g::getChildAt) }.ifEmpty { null }
        }.flatten().filterIsInstance<InputSurfaceEditorView>().first()
        val stock = compose.runOnIdle { editor().rendered() }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("input-editor-scale").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(95f) }
        val scaled = compose.runOnIdle { editor().rendered() }
        assertNotEquals(stock, scaled)
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(.95f, InputLibraries.read(context).layouts.first { it.id == layout.id }.scale) }
        compose.runOnIdle { round.value = 1 }
        compose.runOnIdle { assertEquals(scaled, editor().rendered()) }
    }

    @Test @Config(qualifiers = "w468dp-h833dp-port-369dpi")
    fun buttonSizeInPortraitKeepsLandscapeEditsWithoutARotatedFrame() {
        val face = setOf("legacy:a", "legacy:b", "legacy:x", "legacy:y")
        val gamepad = InputLibraries.read(context).layout("game", InputRole.PRIMARY)!!
        val landscape = gamepad.copy(elements = gamepad.elements.map { if (it.id in face) it.copy(x = it.x + .012f, y = it.y + .017f) else it },
            aspect = 1600f / 900f, rotated = emptyList(), rotatedAspect = 0f)
        InputLibraries.update(context) { it.withLayout(landscape) }
        val library = InputLibraries.read(context)
        val round = mutableStateOf(0)
        compose.setContent { DroidDeckTheme { androidx.compose.runtime.key(round.value) { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = landscape.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("input-editor-scale").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(90f) }
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle {
            val saved = InputLibraries.read(context).layouts.first { it.id == landscape.id }
            assertEquals(landscape.aspect, saved.aspect)
            for (id in face) assertEquals(landscape.elements.first { it.id == id }.let { it.x to it.y }, saved.elements.first { it.id == id }.let { it.x to it.y })
            assertTrue(saved.rotated.isNotEmpty() && saved.rotatedAspect < 1f)
            assertEquals(landscape.scale, saved.scale)
            assertEquals(.9f, saved.rotatedScale)
            assertEquals(.9f, OnScreenLayout.oriented(saved, 900, 1600).scale)
            assertEquals(landscape.scale, OnScreenLayout.oriented(saved, 1600, 900).scale)
        }
        compose.runOnIdle { round.value = 1 }
        compose.onNodeWithTag("input-editor-tools").performClick()
        val slider = compose.onNodeWithTag("input-editor-scale").performScrollTo()
        assertEquals(90f, slider.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current, .5f)
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(80f) }
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle {
            val saved = InputLibraries.read(context).layouts.first { it.id == landscape.id }
            assertEquals(landscape.scale, saved.scale)
            assertEquals(.8f, saved.rotatedScale)
        }
    }

    @Test @Config(qualifiers = "w833dp-h468dp-land-369dpi")
    fun buttonSizeKeepsMovedGamepadGroupsInShape() {
        val face = setOf("legacy:a", "legacy:b", "legacy:x", "legacy:y")
        val original = InputLibraries.read(context)
        val gamepad = original.layout("game", InputRole.PRIMARY)!!
        val moved = gamepad.copy(elements = gamepad.elements.map { if (it.id in face) it.copy(x = it.x + .012f, y = it.y + .017f) else it })
        InputLibraries.update(context) { it.withLayout(moved) }
        val (_, metrics) = InputLibraries.primaryDisplay(context)
        assertNull(OnScreenLayout.generatedSize(context, moved, metrics.widthPixels, metrics.heightPixels))
        val library = InputLibraries.read(context)
        compose.setContent { DroidDeckTheme { InputSurfaceDialog("game", {}, {}, role = InputRole.PRIMARY,
            layoutId = moved.id, bindingsId = library.profile("game").binding(InputRole.PRIMARY)) } }
        compose.onNodeWithTag("input-editor-tools").performClick()
        compose.onNodeWithTag("input-editor-scale").performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(125f) }
        compose.onNodeWithText(context.getString(R.string.input_editor_done)).performScrollTo().performClick()
        compose.runOnIdle {
            val saved = InputLibraries.read(context).layouts.first { it.id == moved.id }
            assertEquals(1.25f, saved.scale)
            val w = metrics.widthPixels; val h = metrics.heightPixels
            fun centre(id: String) = saved.elements.first { it.id == id }.let { (it.x + it.width / 2) * w to (it.y + it.height / 2) * h }
            assertEquals(centre("legacy:y").first, centre("legacy:a").first, 1f)
            assertEquals(centre("legacy:x").second, centre("legacy:b").second, 1f)
            assertTrue(centre("legacy:y").second < centre("legacy:x").second && centre("legacy:x").second < centre("legacy:a").second)
            assertEquals(centre("legacy:a").second - centre("legacy:y").second, centre("legacy:b").first - centre("legacy:x").first, 1f)
            assertEquals(centre("legacy:up").first, centre("legacy:down").first, 1f)
            assertEquals(centre("legacy:left").second, centre("legacy:right").second, 1f)
            val before = moved.elements.first { it.id == "legacy:a" }
            assertTrue(saved.elements.first { it.id == "legacy:a" }.width > before.width * 1.2f)
        }
    }
}
