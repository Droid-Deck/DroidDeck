package com.droiddeck.launcher.ui

import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.input.DeckPanel
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputSurfaceElement
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SecondScreenBarTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private var previousMode = ""
    private var previousDeckPad = false

    @Before fun setUp() {
        previousMode = SessionState.mode
        previousDeckPad = SessionState.deckPad
        context.getSharedPreferences("input-profiles", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        SessionPrefs.setDeckPanel(context, DeckPanel.BOTH)
    }

    @After fun tearDown() {
        SessionState.mode = previousMode
        SessionState.deckPad = previousDeckPad
    }

    private fun presentation(
        panel: (SecondScreenMode) -> (@androidx.compose.runtime.Composable () -> Unit)? = { null },
        swap: (() -> Unit)? = {},
    ): SecondScreenPresentation {
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return SecondScreenPresentation(activity, display, {}, {}, {}, onMenu = {}, onSwap = swap, panel = panel)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun rootChildren(panel: SecondScreenPresentation): List<View> {
        val root: ViewGroup = ReflectionHelpers.getField(panel, "root")
        return (0 until root.childCount).map { root.getChildAt(it) }
    }

    @Test fun standaloneStatsPanelStaysAtTheChosenBrightnessWhenIdle() {
        SessionState.mode = SessionService.MODE_STEAM
        val panel = presentation(panel = { { } })
        val originalBrightness = SessionPrefs.bottomBrightness(context)
        try {
            SessionPrefs.setBottomBrightness(context, 60)
            panel.show()
            panel.showMode(SecondScreenMode.IN_GAME_STATS)

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))

            assertEquals(0.6f, panel.window!!.attributes.screenBrightness, 0.001f)
            assertEquals(BottomScreenLight.ON, ReflectionHelpers.getField<BottomScreenLight>(panel, "screen"))
        } finally {
            panel.closeControls()
            SessionPrefs.setBottomBrightness(context, originalBrightness ?: -1)
        }
    }

    @Test fun theTouchThatWakesTheScreenDoesNotReachThePanel() {
        SessionState.mode = SessionService.MODE_STEAM
        val panel = presentation()
        try {
            panel.show()
            panel.showMode(SecondScreenMode.KEYBOARD_TRACKPAD)
            val root: ViewGroup = ReflectionHelpers.getField(panel, "root")
            val seen = mutableListOf<Int>()
            root.setOnTouchListener { _, e -> seen += e.actionMasked; true }
            fun touch(action: Int) = MotionEvent.obtain(0, 0, action, 10f, 10f, 0).also { panel.dispatchTouchEvent(it); it.recycle() }
            panel.screenOff()
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_UP)
            assertTrue(seen.isEmpty())
            assertEquals(BottomScreenLight.ON, ReflectionHelpers.getField<BottomScreenLight>(panel, "screen"))
            assertEquals(false, ReflectionHelpers.getField<Boolean>(panel, "waking"))
        } finally {
            panel.dismiss()
        }
    }

    @Test fun trackpadPanelHasTheBarWithTheKeyboardToggleStateAndSwap() {
        SessionState.mode = SessionService.MODE_STEAM
        var swaps = 0
        val panel = presentation { swaps++ }
        try {
            panel.show()
            panel.showMode(SecondScreenMode.KEYBOARD_TRACKPAD)
            val children = rootChildren(panel)
            assertTrue(children[0] is ComposeView)
            assertTrue(children[1] is InputSurfaceView)
            val bar = panel.barModel(SecondScreenMode.KEYBOARD_TRACKPAD)!!
            assertEquals(context.getString(R.string.second_mode_keyboard_trackpad), bar.title)
            assertNotNull(bar.onClose); assertNotNull(bar.onMenu); assertNotNull(bar.onSteam); assertNotNull(bar.onQam)
            assertNull(bar.tabs)
            assertEquals(listOf("bottom-keyboard", "bottom-swap", "bottom-brightness-toggle", "bottom-bar-hide"), bar.extras.map { it.tag })
            val keyboard = bar.extras.first()
            assertEquals(context.getString(R.string.second_show_keyboard), keyboard.description)
            assertFalse(keyboard.active)
            bar.extras.first { it.tag == "bottom-swap" }.onClick()
            assertEquals(1, swaps)
            assertEquals(listOf("bottom-keyboard", "bottom-swap", "bottom-brightness-toggle", "bottom-bar-hide"), panel.barModel(SecondScreenMode.TERMINAL)!!.extras.map { it.tag })
            ReflectionHelpers.getField<MutableState<Boolean>>(panel, "keyboardShown").value = true
            val shown = panel.barModel(SecondScreenMode.KEYBOARD_TRACKPAD)!!.extras.first()
            assertEquals(context.getString(R.string.second_hide_keyboard), shown.description)
            assertTrue(shown.active)
        } finally { panel.closeControls() }
    }

    @Test fun deckPanelHasTheBarWithSwapAndTabsAndProfileControlsKeepTheBar() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.deckPad = true
        var swaps = 0
        val panel = presentation { swaps++ }
        try {
            panel.show()
            panel.showMode(SecondScreenMode.DECK_CONTROLS)
            assertTrue(rootChildren(panel)[0] is ComposeView)
            val bar = panel.barModel(SecondScreenMode.DECK_CONTROLS)!!
            assertEquals(context.getString(R.string.second_mode_deck_controls), bar.title)
            assertEquals(listOf(context.getString(R.string.swap_screens), context.getString(R.string.bottom_brightness), context.getString(R.string.bottom_bar_hide)), bar.extras.map { it.description })
            bar.extras.first { it.tag == "bottom-swap" }.onClick()
            assertEquals(1, swaps)
            assertEquals(DeckPanel.entries.map { context.getString(it.label) }, bar.tabs!!.labels)
            assertEquals(DeckPanel.BOTH.ordinal, bar.tabs!!.selected)
            panel.showMode(SecondScreenMode.CUSTOM_CONTROLS)
            val profile = panel.barModel(SecondScreenMode.CUSTOM_CONTROLS)!!
            assertEquals(context.getString(R.string.input_profile_controls_mode), profile.title)
            assertEquals(listOf(context.getString(R.string.swap_screens), context.getString(R.string.bottom_brightness), context.getString(R.string.bottom_bar_hide)), profile.extras.map { it.description })
            assertNotNull(profile.onClose); assertNotNull(profile.onMenu)
            profile.extras.first { it.tag == "bottom-swap" }.onClick()
            assertEquals(2, swaps)
            assertTrue(rootChildren(panel)[0] is ComposeView)
            assertTrue(rootChildren(panel)[1] is InputSurfaceView)
        } finally { panel.closeControls() }
        val noSwap = presentation(swap = null)
        try {
            noSwap.show()
            noSwap.showMode(SecondScreenMode.DECK_CONTROLS)
            assertEquals(listOf("bottom-brightness-toggle", "bottom-bar-hide"), noSwap.barModel(SecondScreenMode.DECK_CONTROLS)!!.extras.map { it.tag })
            assertEquals(listOf("bottom-keyboard", "bottom-brightness-toggle", "bottom-bar-hide"), noSwap.barModel(SecondScreenMode.TERMINAL)!!.extras.map { it.tag })
            assertEquals(listOf("bottom-keyboard", "bottom-brightness-toggle", "bottom-bar-hide"), noSwap.barModel(SecondScreenMode.KEYBOARD_TRACKPAD)!!.extras.map { it.tag })
        } finally { noSwap.closeControls() }
    }

    @Test fun nonSteamSessionsHideSteamAndQuickAccess() {
        for (mode in listOf(SessionService.MODE_DESKTOP, SessionService.MODE_RUN)) {
            SessionState.mode = mode
            SessionState.deckPad = true
            val panel = presentation()
            try {
                panel.show()
                for (panelMode in listOf(SecondScreenMode.KEYBOARD_TRACKPAD, SecondScreenMode.DECK_CONTROLS)) {
                    panel.showMode(panelMode)
                    val bar = panel.barModel(panelMode)!!
                    assertNull(bar.onSteam); assertNull(bar.onQam)
                    assertNotNull(bar.onClose); assertNotNull(bar.onMenu)
                }
            } finally { panel.closeControls() }
        }
        val stock = InputLibraries.read(context).layouts.filter { it.id == InputLibraries.DECK || it.id == InputLibraries.TRACKPAD }
        assertTrue(stock.all { layout -> layout.elements.none { it.id.startsWith("command:") } })
    }

    @Test fun deckTabsSwitchTheLayoutAndAreRemembered() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.deckPad = true
        val library = InputLibraries.read(context)
        fun shown(panel: SecondScreenPresentation): List<InputSurfaceElement> {
            val controls = descendants(panel.window!!.decorView).filterIsInstance<InputSurfaceView>().single()
            return descendants(controls).mapNotNull { it.tag as? InputSurfaceElement }.toList()
        }
        val first = presentation()
        try {
            first.show()
            first.showMode(SecondScreenMode.DECK_CONTROLS)
            assertEquals(library.layouts.single { it.id == DeckPanel.BOTH.layout }.elements, shown(first))
            val controls = descendants(first.window!!.decorView).filterIsInstance<InputSurfaceView>().single()
            for (panel in listOf(DeckPanel.GRIPS, DeckPanel.LEFT, DeckPanel.RIGHT, DeckPanel.GAMEPAD)) {
                first.barModel(SecondScreenMode.DECK_CONTROLS)!!.tabs!!.onSelect(panel.ordinal)
                assertEquals(panel, SessionPrefs.deckPanel(context))
                assertEquals(panel.ordinal, first.barModel(SecondScreenMode.DECK_CONTROLS)!!.tabs!!.selected)
                assertSame(controls, descendants(first.window!!.decorView).filterIsInstance<InputSurfaceView>().single())
                assertEquals(library.layouts.single { it.id == panel.layout }.elements, shown(first))
            }
            first.barModel(SecondScreenMode.DECK_CONTROLS)!!.tabs!!.onSelect(DeckPanel.GRIPS.ordinal)
        } finally { first.closeControls() }
        val second = presentation()
        try {
            second.show()
            second.showMode(SecondScreenMode.DECK_CONTROLS)
            assertEquals(DeckPanel.GRIPS.ordinal, second.barModel(SecondScreenMode.DECK_CONTROLS)!!.tabs!!.selected)
            assertEquals(library.layouts.single { it.id == DeckPanel.GRIPS.layout }.elements, shown(second))
            second.showMode(SecondScreenMode.KEYBOARD_TRACKPAD)
            assertEquals(library.layouts.single { it.id == InputLibraries.TRACKPAD }.elements, shown(second))
        } finally { second.closeControls() }
        assertEquals(DeckPanel.GRIPS.bindings, SecondScreenMode.DECK_CONTROLS.panel(context))
        assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD.bindings, SecondScreenMode.KEYBOARD_TRACKPAD.panel(context))
    }

    @Test fun barTabRowSelectsTabs() {
        var picked = -1
        compose.setContent {
            DroidDeckTheme {
                BottomScreenBar(BottomBarModel("Deck", {}, {}, null, null, tabs = deckPanelTabs(context, DeckPanel.BOTH) { picked = it.ordinal }))
            }
        }
        for (panel in DeckPanel.entries) compose.onNodeWithText(context.getString(panel.label)).assertIsDisplayed()
        compose.onNodeWithTag("tab-${DeckPanel.LEFT.ordinal}").performClick()
        compose.runOnIdle { assertEquals(DeckPanel.LEFT.ordinal, picked) }
    }

    @Test fun swappedTopScreenShowsTheTerminalWithItsBar() {
        SessionState.mode = SessionService.MODE_STEAM
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.getField<MutableState<SecondScreenMode>>(activity, "secondScreenMode\$delegate").value = SecondScreenMode.TERMINAL
        val method = SessionActivity::class.java.getDeclaredMethod("SwappedTopPanel", androidx.compose.runtime.Composer::class.java, Int::class.javaPrimitiveType)
        method.isAccessible = true
        compose.setContent { DroidDeckTheme { method.invoke(activity, currentComposer, 0) } }
        compose.onNodeWithText(context.getString(R.string.second_mode_terminal)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.drawer_keyboard)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.swap_screens)).assertIsDisplayed()
        compose.onNodeWithTag("bottom-bar-steam").assertIsDisplayed()
    }

    @Test fun swappedTopScreenDeckPanelHasTabs() {
        SessionState.mode = SessionService.MODE_DESKTOP
        SessionState.deckPad = true
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.getField<MutableState<SecondScreenMode>>(activity, "secondScreenMode\$delegate").value = SecondScreenMode.DECK_CONTROLS
        val method = SessionActivity::class.java.getDeclaredMethod("SwappedTopPanel", androidx.compose.runtime.Composer::class.java, Int::class.javaPrimitiveType)
        method.isAccessible = true
        compose.setContent { DroidDeckTheme { method.invoke(activity, currentComposer, 0) } }
        compose.onNodeWithText(context.getString(R.string.second_mode_deck_controls)).assertIsDisplayed()
        compose.onNodeWithTag("bottom-bar-tabs").assertIsDisplayed()
        compose.onNodeWithTag("bottom-bar-steam").assertDoesNotExist()
        compose.onNodeWithTag("bottom-bar-close").assertIsDisplayed()
    }

    @Test fun swappedTopScreenProfileControlsHaveTheBarWithSwap() {
        SessionState.mode = SessionService.MODE_STEAM
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.getField<MutableState<SecondScreenMode>>(activity, "secondScreenMode\$delegate").value = SecondScreenMode.CUSTOM_CONTROLS
        val method = SessionActivity::class.java.getDeclaredMethod("SwappedTopPanel", androidx.compose.runtime.Composer::class.java, Int::class.javaPrimitiveType)
        method.isAccessible = true
        compose.setContent { DroidDeckTheme { method.invoke(activity, currentComposer, 0) } }
        compose.onNodeWithText(context.getString(R.string.input_profile_controls_mode)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.swap_screens)).assertIsDisplayed()
        compose.onNodeWithTag("bottom-bar-close").assertIsDisplayed()
    }

    @Test fun theBottomPanelWaitsUnderAnOpenInputEditorAndReturnsWhenItCloses() {
        SessionState.mode = SessionService.MODE_STEAM
        val id = org.robolectric.shadows.ShadowDisplayManager.addDisplay("w1280dp-h960dp")
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val displays = activity.getSystemService(DisplayManager::class.java)
        org.robolectric.Shadows.shadowOf(displays.getDisplay(id)).setFlags(Display.FLAG_PRESENTATION)
        ReflectionHelpers.setField(activity, "displayManager", displays)
        ReflectionHelpers.setField(activity, "started", true)
        ReflectionHelpers.getField<MutableState<Int>>(activity, "selectedSecondScreenDisplay\$delegate").value = id
        val mode = ReflectionHelpers.getField<MutableState<SecondScreenMode>>(activity, "secondScreenMode\$delegate")
        mode.value = SecondScreenMode.KEYBOARD_TRACKPAD
        fun panel() = ReflectionHelpers.getField<SecondScreenPresentation?>(activity, "secondScreenPresentation")
        fun show() = ReflectionHelpers.callInstanceMethod<Unit>(activity, "showSecondScreen",
            ReflectionHelpers.ClassParameter.from(SecondScreenMode::class.java, SecondScreenMode.KEYBOARD_TRACKPAD))
        activity.inputWindowShown(Display.DEFAULT_DISPLAY)
        activity.inputWindowShown(id)
        activity.inputWindowShown(id)
        show()
        assertNull(panel())
        assertEquals(SecondScreenMode.KEYBOARD_TRACKPAD, mode.value)
        activity.inputWindowClosed(id)
        assertNull(panel())
        activity.inputWindowClosed(id)
        try {
            assertEquals(id, panel()!!.display.displayId)
            assertTrue(panel()!!.isShowing)
        } finally { panel()?.closeControls() }
    }

    @Test fun unfoldedPadHasSteamQuickAccessAndDrawerWithoutTheSecondScreenBar() {
        val actions = mutableListOf<String>()
        compose.setContent { DroidDeckTheme { PadKeys(true, { actions += "menu" }, { actions += "steam" }, { actions += "qam" }, { actions += "close" }) } }
        compose.onNodeWithTag("bottom-bar-tabs").assertDoesNotExist()
        compose.onNodeWithTag("bottom-bar-close").assertDoesNotExist()
        compose.onNodeWithTag("bottom-bar-steam").assertIsDisplayed().performClick()
        compose.onNodeWithTag("bottom-bar-menu").assertIsDisplayed().performClick()
        compose.onNodeWithTag("bottom-bar-qam").assertIsDisplayed().performClick()
        compose.onNodeWithTag("inline-dock-close").assertIsDisplayed().performClick()
        assertEquals(listOf("steam", "menu", "qam", "close"), actions)
    }

    @Test fun unfoldedPadKeepsTheDrawerReachableOutsideSteam() {
        var drawerOpened = false
        compose.setContent { DroidDeckTheme { PadKeys(false, { drawerOpened = true }, {}, {}, {}) } }
        compose.onNodeWithTag("bottom-bar-steam").assertDoesNotExist()
        compose.onNodeWithTag("bottom-bar-qam").assertDoesNotExist()
        compose.onNodeWithTag("bottom-bar-menu").assertIsDisplayed().performClick()
        assertTrue(drawerOpened)
    }
}
