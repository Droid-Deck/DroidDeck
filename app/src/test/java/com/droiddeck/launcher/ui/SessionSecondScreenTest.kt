package com.droiddeck.launcher.ui

import com.droiddeck.launcher.session.SessionDisplay

import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties.StateDescription
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.Lossless
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.input.SecondScreenDisplay
import com.droiddeck.launcher.input.SecondScreenMode
import com.droiddeck.launcher.input.PadBridgeRoutingTest
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.junit.After
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputProfile
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.InputElementKind
import com.droiddeck.launcher.input.InputSurfaceElement
import com.droiddeck.launcher.input.InputControl
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionSecondScreenTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val context get() = RuntimeEnvironment.getApplication()
    private var previousMode = ""
    private var previousDeckPad = false

    @Before fun setUp() {
        previousMode = SessionState.mode
        previousDeckPad = SessionState.deckPad
        SessionState.deckPad = false
    }

    @After fun tearDown() {
        SessionState.mode = previousMode
        SessionState.deckPad = previousDeckPad
    }

    @Test fun desktopMenuOffersTheExistingTrackpadAndTerminal() = checkModes(steam = false)

    @Test fun steamMenuKeepsTheExistingTrackpadAndTerminal() = checkModes(steam = true)

    @Test fun desktopQuickMenuChangesTheRunningDesktopLayout() = checkQuickSelection(steam = false, desktop = true, direct = true)

    @Test fun steamQuickMenuLeavesTheDesktopSelectionAlone() = checkQuickSelection(steam = true, desktop = false, direct = false)

    @Test fun directGameQuickMenuLeavesTheDesktopSelectionAlone() = checkQuickSelection(steam = false, desktop = false, direct = true)

    @Test fun closingTheDockedDrawerKeepsTheSelectedControlsPanel() {
        SessionState.mode = SessionService.MODE_STEAM
        var closes = 0
        var selected = SecondScreenMode.CUSTOM_CONTROLS
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.CONTROLLER, false, {},
                    actions(true, listOf(SecondScreenDisplay(1, "Bottom screen")),
                        onClose = { closes++ }, select = { selected = it }), docked = true)
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.common_close)).performClick()
        assertEquals(1, closes)
        assertEquals(SecondScreenMode.CUSTOM_CONTROLS, selected)
    }

    @Test fun onScreenOpacitySliderExposesTheRangeAndUpdatesTheLiveSetting() {
        val changed = mutableListOf<Int>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.CONTROLLER, false, {},
                    actions(true, emptyList(), controller = ControllerPrefs.read(context), onOpacity = { changed += it }))
            }
        }
        val open = compose.runOnIdle { DrawerSectionState.isOpen("controller-osc") }
        if (!open) compose.onNodeWithTag("drawer-section-controller-osc").performScrollTo().performClick()
        val slider = compose.onNodeWithTag("controller-opacity").performScrollTo()
        slider.assertIsDisplayed().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(0f) }
        slider.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(45f) }
        assertEquals(listOf(10, 45), changed)
    }

    @Test fun desktopWithoutASecondDisplayHasNoScreenPicker() {
        SessionState.mode = SessionService.MODE_DESKTOP
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.CONTROLLER, false, {}, actions(false, emptyList()))
            }
        }
        compose.onNodeWithTag("drawer-screen-picker").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.second_mode_keyboard_trackpad)).assertDoesNotExist()
    }

    @Test fun dockedMenuPickerReturnsToThePanelAndHasNoMenuButton() {
        SessionState.mode = SessionService.MODE_STEAM
        val selected = mutableListOf<SecondScreenMode>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.CONTROLLER, false, {},
                    actions(true, listOf(SecondScreenDisplay(1, "Bottom screen")), mode = SecondScreenMode.TERMINAL) { selected += it },
                    docked = true)
            }
        }
        compose.onNodeWithTag("bottom-bar-menu").assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.screen_picker_description,
            context.getString(R.string.touch_droiddeck_menu))).performClick()
        compose.onNodeWithTag("screen-picker-menu").assertExists()
        compose.onNodeWithTag("screen-picker:${SecondScreenMode.TERMINAL.id}").performClick()
        assertEquals(listOf(SecondScreenMode.TERMINAL), selected)
    }

    @Test fun displayPageCarriesTheGameScreenAndDisplayChoices() {
        SessionState.mode = SessionService.MODE_STEAM
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(1, "Bottom screen"), SecondScreenDisplay(2, "Monitor")), gameSwap = true))
            }
        }
        compose.onNodeWithText(context.getString(R.string.swap_game_screen)).assertDoesNotExist()
        compose.openSection("display-second")
        compose.onNodeWithText(context.getString(R.string.swap_game_screen)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Bottom screen").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.monitor_resolution)).assertDoesNotExist()
    }

    @Test fun anExternalMonitorChoosesItsOwnResolution() {
        SessionState.mode = SessionService.MODE_STEAM
        val picked = mutableListOf<String>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(2, "Monitor")), gameSwap = true,
                        monitorSize = 3440 to 1440, onMonitorResolution = { picked += it }))
            }
        }
        compose.openSection("display-second")
        compose.onNodeWithText(context.getString(R.string.monitor_resolution)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("setting-monitor-resolution").assert(hasText("1720×720")).performClick()
        compose.onNodeWithText("2580×1080").performClick()
        assertEquals(listOf("1080p"), picked)
    }

    @Test fun aMonitorShowsTheInheritedResolutionItDoesNotList() {
        SessionState.mode = SessionService.MODE_STEAM
        var resolution by mutableStateOf("720p")
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(2, "Monitor")), gameSwap = true,
                        monitorSize = 1280 to 720, monitorResolution = resolution))
            }
        }
        compose.openSection("display-second")
        compose.onNodeWithTag("setting-monitor-resolution").performScrollTo()
            .assert(hasText(context.getString(R.string.display_match_screen, 1280, 720)))
        resolution = "1000x500"
        compose.onNodeWithTag("setting-monitor-resolution").assert(hasText("1000×500"))
    }

    @Test fun inheritedOversizedCustomResolutionIsNotSavedAsAMonitorOverride() {
        SessionState.mode = SessionService.MODE_STEAM
        val picked = mutableListOf<String>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(2, "Monitor")), gameSwap = true,
                        monitorSize = 1280 to 720, monitorResolution = "1920x1080",
                        onMonitorResolution = { picked += it }))
            }
        }
        compose.openSection("display-second")
        compose.onNodeWithTag("setting-monitor-resolution").performScrollTo().assert(hasText("1920×1080")).performClick()
        compose.onAllNodesWithText("1920×1080").onLast().performClick()
        assertEquals(emptyList<String>(), picked)
        compose.onNodeWithTag("setting-monitor-resolution").performClick()
        compose.onNodeWithText(context.getString(R.string.display_match_screen, 1280, 720)).performClick()
        assertEquals(listOf("screen"), picked)
    }

    @Test fun monitorInheritsFollowSurfaceUntilAnExplicitChoiceAndCanRestoreIt() {
        SessionState.mode = SessionService.MODE_STEAM
        var resolution by mutableStateOf("follow/2")
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(2, "Monitor")), gameSwap = true,
                        monitorSize = 3440 to 1440, monitorResolution = resolution,
                        monitorUsesDefault = resolution == "follow/2", monitorDefaultSize = 860 to 360,
                        onMonitorResolution = { resolution = if (it == SessionDisplay.MONITOR_DEFAULT) "follow/2" else it }))
            }
        }
        compose.openSection("display-second")
        val inherited = context.getString(R.string.game_settings_default) + " (860×360)"
        compose.onNodeWithTag("setting-monitor-resolution").performScrollTo().assert(hasText(inherited)).performClick()
        compose.onNodeWithText("2580×1080").performClick()
        compose.onNodeWithTag("setting-monitor-resolution").assert(hasText("2580×1080")).performClick()
        compose.onNodeWithText(inherited).performClick()
        compose.onNodeWithTag("setting-monitor-resolution").assert(hasText(inherited))
    }

    @Test fun fixedMonitorDefaultClearsTheOverrideRatherThanPinningTheInheritedPreset() {
        SessionState.mode = SessionService.MODE_STEAM
        var override by mutableStateOf<String?>("1080p")
        var inherited by mutableStateOf("720p")
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(2, "Monitor")), gameSwap = true,
                        monitorSize = 3440 to 1440, monitorResolution = override ?: inherited,
                        monitorUsesDefault = override == null,
                        monitorDefaultSize = SessionDisplay.resolveChoice(3440 to 1440, inherited,
                            shape = com.droiddeck.launcher.session.SessionPrefs.SHAPE_EXACT),
                        onMonitorResolution = { override = it.takeUnless { it == SessionDisplay.MONITOR_DEFAULT } }))
            }
        }
        compose.openSection("display-second")
        val label = context.getString(R.string.game_settings_default)
        compose.onNodeWithTag("setting-monitor-resolution").performScrollTo().assert(hasText("2580×1080")).performClick()
        compose.onNodeWithText("$label (1720×720)").performClick()
        assertEquals(null, override)
        inherited = "900p"
        compose.onNodeWithTag("setting-monitor-resolution").assert(hasText("$label (2150×900)"))
    }

    @Test fun monitorCannotClearOverrideWhenFollowSurfaceIsTooSmall() {
        SessionState.mode = SessionService.MODE_STEAM
        val picks = mutableListOf<String>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {},
                    actions(true, listOf(SecondScreenDisplay(2, "Monitor")), gameSwap = true,
                        monitorSize = 3440 to 1440, monitorResolution = "1080p",
                        monitorDefaultSize = null, onMonitorResolution = { picks += it }))
            }
        }
        compose.openSection("display-second")
        compose.onNodeWithTag("setting-monitor-resolution").performScrollTo().assert(hasText("2580×1080")).performClick()
        compose.onNodeWithText(context.getString(R.string.game_settings_default)).assertDoesNotExist()
        assertEquals(emptyList<String>(), picks)
    }

    @Test fun steamDisplayCanChooseTopAndBottomLive() {
        SessionState.mode = SessionService.MODE_STEAM
        val position = mutableStateOf("center")
        val choices = mutableListOf<String>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {}, actions(
                    true, emptyList(), picturePosition = position.value,
                    onPicturePosition = { choices += it; position.value = it },
                ))
            }
        }
        compose.openSection("display")
        val picker = compose.onNodeWithTag("setting-picture-position")
        picker.performScrollTo().assert(hasText(context.getString(R.string.display_position_center))).performClick()
        compose.onNodeWithText(context.getString(R.string.display_position_top)).performClick()
        picker.assert(hasText(context.getString(R.string.display_position_top))).performClick()
        compose.onNodeWithText(context.getString(R.string.display_position_bottom)).performClick()
        picker.assert(hasText(context.getString(R.string.display_position_bottom)))
        assertEquals(listOf("top", "bottom"), choices)
    }

    @Test fun desktopDisplayDoesNotOfferSteamPicturePosition() {
        SessionState.mode = SessionService.MODE_DESKTOP
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.DISPLAY, false, {}, actions(false, emptyList()))
            }
        }
        compose.openSection("display")
        compose.onNodeWithTag("setting-picture-position").assertDoesNotExist()
    }

    @Test fun provisionalBottomScreenPanelSettlesOnlyOnceTheSessionIsInFront() {
        SessionState.mode = SessionService.MODE_STEAM
        val previousMode = SessionState.secondScreenMode
        val previousProvisional = SessionState.secondScreenProvisional
        SessionState.secondScreenMode = SecondScreenMode.NONE
        try {
            val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
            val pip: MutableState<Boolean> = ReflectionHelpers.getField(activity, "pipUi\$delegate")
            fun settle() = ReflectionHelpers.callInstanceMethod<Unit>(activity, "settleDualScreenControls")
            SessionState.secondScreenProvisional = true
            ReflectionHelpers.setField(activity, "started", true)
            pip.value = true
            settle()
            assertTrue(SessionState.secondScreenProvisional)
            pip.value = false
            ReflectionHelpers.setField(activity, "started", false)
            settle()
            assertTrue(SessionState.secondScreenProvisional)
            ReflectionHelpers.setField(activity, "started", true)
            settle()
            assertFalse(SessionState.secondScreenProvisional)
        } finally {
            SessionState.secondScreenMode = previousMode
            SessionState.secondScreenProvisional = previousProvisional
        }
    }

    @Test fun bottomScreenOffOverlayStaysAboveTheDockedMenu() {
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val panel = SecondScreenPresentation(activity, display, {}, {}, {}, menu = {})
        try {
            panel.show()
            panel.showMenu(true)
            panel.screenOff()
            val overlay: View = ReflectionHelpers.getField(panel, "sleepView")
            val menu: View = ReflectionHelpers.getField(panel, "menuView")
            val frame = overlay.parent as ViewGroup
            assertSame(frame, menu.parent)
            assertEquals(View.VISIBLE, overlay.visibility)
            assertEquals(1f, overlay.alpha, 0f)
            assertTrue(frame.indexOfChild(menu) < frame.indexOfChild(overlay))
        } finally {
            panel.closeControls()
        }
    }

    @Test fun terminalOpenedBeforeItWasReadyIsRetriedButOtherPanelsAreLeftAlone() {
        SessionState.mode = SessionService.MODE_STEAM
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val panel = SecondScreenPresentation(activity, display, {}, {}, {})
        try {
            panel.show()
            panel.showMode(SecondScreenMode.KEYBOARD_TRACKPAD)
            val root = panel.window!!.decorView
            val trackpad = descendants(root).toList()
            panel.retryTerminal()
            assertEquals(trackpad, descendants(root).toList())
            panel.showMode(SecondScreenMode.TERMINAL)
            val notReady = context.getString(R.string.second_terminal_not_ready)
            val before = descendants(root).filter { (it as? TextView)?.text == notReady }.single()
            panel.retryTerminal()
            val after = descendants(root).filter { (it as? TextView)?.text == notReady }.single()
            assertTrue(before !== after)
        } finally {
            panel.closeControls()
        }
    }

    @Test fun theBottomScreenPickerListsEachFormerDashboardPage() {
        val modes = secondScreenModes(none = false, deckPad = false, sessionPanels = true, desktop = false, steam = true)
        assertEquals(SecondScreenMode.dashboardPanels, modes.filter { it.dashboardPanel })
        assertEquals(modes.size, modes.distinct().size)
        assertTrue(modes.none { it.id == "dashboard" })
    }

    @Test fun profileRefreshLeavesTerminalAndStandalonePanelsIntact() {
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val panel = SecondScreenPresentation(activity, display, {}, {}, {}, panel = { { androidx.compose.material3.Text("Panel") } })
        try {
            panel.show()
            for (mode in listOf(SecondScreenMode.TERMINAL) + SecondScreenMode.dashboardPanels) {
                panel.showMode(mode)
                val root = panel.window!!.decorView
                val before = descendants(root).toList()
                val terminal: Any? = ReflectionHelpers.getField(panel, "terminalPanel")
                panel.refreshControls()
                assertEquals(before, descendants(root).toList())
                assertSame(terminal, ReflectionHelpers.getField<Any?>(panel, "terminalPanel"))
            }
        } finally { panel.closeControls() }
    }

    @Test fun profileRefreshUpdatesControlsWithoutClosingTheFieldKeyboard() {
        SessionState.mode = SessionService.MODE_STEAM
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        var closed = 0
        val panel = SecondScreenPresentation(activity, display, {}, {}, {}, onKeyboardClosed = { closed++ })
        try {
            panel.show()
            panel.showMode(SecondScreenMode.CUSTOM_CONTROLS)
            panel.requestKeyboard(forField = true)
            val host: Any = ReflectionHelpers.getField(panel, "keyboardHost")
            val shown: MutableState<Boolean> = ReflectionHelpers.getField(panel, "keyboardShown")
            shown.value = true
            ReflectionHelpers.setField(panel, "imeSeen", true)
            val controls = descendants(panel.window!!.decorView).filterIsInstance<InputSurfaceView>().single()
            val element = InputSurfaceElement(InputControl.A, .3f, .2f, .2f, .2f, "updated", opacity = .35f)
            InputLibraries.update(activity) { library ->
                val layout = library.activeLayout(false, InputRole.SECONDARY)!!
                library.withLayout(layout.copy(elements = listOf(element)))
            }
            panel.refreshControls()
            assertSame(controls, descendants(panel.window!!.decorView).filterIsInstance<InputSurfaceView>().single())
            val child = descendants(controls).single { it.tag == element }
            assertEquals(.35f, child.alpha, .001f)
            assertSame(host, ReflectionHelpers.getField<Any>(panel, "keyboardHost"))
            assertTrue(panel.fieldKeyboardOpen)
            assertTrue(shown.value)
            assertTrue(ReflectionHelpers.getField<Boolean>(panel, "imeSeen"))
            assertEquals(0, closed)
        } finally { panel.closeControls() }
    }

    @Test fun profileRefreshPreservesTheLowerScreenChatPanel() {
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        var lost = 0
        val panel = SecondScreenPresentation(activity, display, {}, {}, {})
        try {
            panel.show()
            panel.showMode(SecondScreenMode.CUSTOM_CONTROLS)
            panel.showChat(onLost = { lost++ }) { androidx.compose.material3.Text("Chat draft") }
            val chat: View? = ReflectionHelpers.getField(panel, "chatView")
            assertNotNull(chat)
            panel.refreshControls()
            assertSame(chat, ReflectionHelpers.getField<View?>(panel, "chatView"))
            assertTrue(descendants(panel.window!!.decorView).any { it === chat })
            assertEquals(0, lost)
        } finally { panel.closeControls() }
    }

    @Test
    @Config(sdk = [34], shadows = [PadBridgeRoutingTest.RegisteredKeyEvent::class])
    fun controllerBumpersReachTheSecondScreenInBothSessionModes() {
        val device = InputDeviceBuilder.newBuilder().setId(42).setName("Second screen test pad")
            .setDescriptor("second-screen-pad").setExternal(true).setSources(InputDevice.SOURCE_GAMEPAD).build()
        shadowOf(context.getSystemService(InputManager::class.java)).addInputDevice(device)
        for (mode in listOf(SessionService.MODE_DESKTOP, SessionService.MODE_STEAM)) {
            SessionState.mode = mode
            val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
            fun <T> state(name: String): MutableState<T> = ReflectionHelpers.getField(activity, "$name\$delegate")
            state<Boolean>("drawerOpenState").value = true
            state<Boolean>("drawerControllerActive").value = true
            state<List<SecondScreenDisplay>>("secondScreenDisplays").value = listOf(SecondScreenDisplay(1, "Bottom screen"))
            for ((button, page) in listOf(KeyEvent.KEYCODE_BUTTON_R1 to SessionDrawerPage.HUD,
                KeyEvent.KEYCODE_BUTTON_L1 to SessionDrawerPage.CONTROLLER)) {
                assertTrue(activity.dispatchKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, button, 0, 0,
                    device.id, 0, 0, InputDevice.SOURCE_GAMEPAD)))
                assertEquals(page, state<SessionDrawerPage>("drawerPage").value)
            }
        }
    }

    @Test
    @Config(sdk = [34], shadows = [PadBridgeRoutingTest.RegisteredKeyEvent::class])
    fun drawerShortcutsConsumeRepeatsAndReleasesAfterClosing() {
        val device = InputDeviceBuilder.newBuilder().setId(43).setName("Drawer shortcut test pad")
            .setDescriptor("drawer-shortcut-pad").setExternal(true).setSources(InputDevice.SOURCE_GAMEPAD).build()
        shadowOf(context.getSystemService(InputManager::class.java)).addInputDevice(device)
        SessionState.mode = SessionService.MODE_STEAM
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val open: MutableState<Boolean> = ReflectionHelpers.getField(activity, "drawerOpenState\$delegate")
        val controller: MutableState<Boolean> = ReflectionHelpers.getField(activity, "drawerControllerActive\$delegate")
        controller.value = true
        for (button in listOf(KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START)) {
            fun event(action: Int, repeat: Int = 0) = KeyEvent(0L, 0L, action, button, repeat, 0,
                device.id, 0, 0, InputDevice.SOURCE_GAMEPAD)
            open.value = true
            assertTrue(activity.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN)))
            assertEquals(false, open.value)
            open.value = true
            assertTrue(activity.dispatchKeyEvent(event(KeyEvent.ACTION_DOWN, 1)))
            assertEquals(true, open.value)
            open.value = false
            assertTrue(activity.dispatchKeyEvent(event(KeyEvent.ACTION_UP)))
            val held: Set<Pair<Int, Int>> = ReflectionHelpers.getField(activity, "drawerShortcutKeysDown")
            assertTrue(held.isEmpty())
        }
    }

    @Test fun sessionMicrophoneCanBeTurnedOff() {
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.SESSION, false, {},
                    actions(true, emptyList(), micAvailable = true, micEnabled = true, onMic = changes::add))
            }
        }
        compose.openSection("session-behavior")
        compose.onNodeWithTag("setting-microphone").assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(StateDescription, context.getString(R.string.widgets_on))).performClick()
        assertEquals(listOf(false), changes)
    }

    @Test fun sessionMicrophoneCanBeTurnedBackOn() {
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.SESSION, false, {},
                    actions(true, emptyList(), micAvailable = true, onMic = changes::add))
            }
        }
        compose.openSection("session-behavior")
        compose.onNodeWithTag("setting-microphone").assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(StateDescription, context.getString(R.string.widgets_off))).performClick()
        assertEquals(listOf(true), changes)
    }

    @Test fun sessionWithoutMicrophoneOmitsCaptureControl() {
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.SESSION, false, {}, actions(false, emptyList()))
            }
        }
        compose.openSection("session-behavior")
        compose.onNodeWithTag("setting-microphone").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.mode_mic)).assertDoesNotExist()
    }

    private fun checkQuickSelection(steam: Boolean, desktop: Boolean, direct: Boolean) {
        SessionState.mode = if (desktop) SessionService.MODE_DESKTOP else if (steam) SessionService.MODE_STEAM else SessionService.MODE_RUN
        SessionState.inputGame = null
        val original = InputLibraries.read(context)
        val target = if (desktop) InputProfile.GAME else InputProfile.DESKTOP
        val expected = if (desktop) InputLibraries.DECK else InputLibraries.TRACKPAD
        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val panel = SecondScreenPresentation(activity, display, {}, {}, {})
        val open = androidx.compose.runtime.mutableStateOf(true)
        try {
            panel.show()
            panel.showMode(SecondScreenMode.CUSTOM_CONTROLS)
            compose.setContent {
                DroidDeckTheme {
                    SessionDrawer(open.value, SessionDrawerPage.CONTROLLER, false, {},
                        actions(steam, emptyList(), desktop = desktop, direct = direct,
                            onInputSelection = { panel.refreshControls() }, onClose = { open.value = false }))
                }
            }
            compose.openSection("controller-input")
            compose.onNodeWithTag("setting-input-profile").performScrollTo().performClick()
            compose.onNodeWithText(profileLabel(context, original.profile(target))).performScrollTo().performClick()
            compose.onNode(hasContentDescription(context.getString(R.string.common_close)) and
                SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button)).performClick()
            compose.runOnIdle {
                val updated = InputLibraries.read(context)
                assertEquals(target, updated.selection(desktop).profile)
                assertEquals(expected, updated.activeLayout(desktop, InputRole.SECONDARY)?.id)
                assertEquals(original.selection(!desktop), updated.selection(!desktop))
                assertEquals(original.profiles, updated.profiles)
                val controls = descendants(panel.window!!.decorView).filterIsInstance<InputSurfaceView>().single()
                val pads = descendants(controls).mapNotNull { it.tag as? InputSurfaceElement }.filter { it.kind == InputElementKind.TRACKPAD }.toList()
                assertEquals(if (desktop) 2 else 1, pads.size)
            }
        } finally { panel.closeControls() }
    }

    private fun checkModes(steam: Boolean) {
        SessionState.mode = if (steam) SessionService.MODE_STEAM else SessionService.MODE_DESKTOP
        val selected = mutableListOf<SecondScreenMode>()
        val displays = listOf(SecondScreenDisplay(1, "Bottom screen"))
        compose.setContent {
            DroidDeckTheme {
                SessionDrawer(true, SessionDrawerPage.CONTROLLER, false, {}, actions(steam, displays) { selected += it })
            }
        }
        val modes = listOf(SecondScreenMode.KEYBOARD_TRACKPAD, SecondScreenMode.TERMINAL, SecondScreenMode.CUSTOM_CONTROLS)
        for (mode in modes) {
            compose.onNodeWithTag("drawer-screen-picker").performClick()
            compose.onNodeWithTag("screen-picker-menu").assertDoesNotExist()
            compose.onNodeWithTag("screen-picker:${SecondScreenMode.DECK_CONTROLS.id}").assertDoesNotExist()
            compose.onNodeWithTag("screen-picker:${mode.id}").assertIsDisplayed().performClick()
        }
        assertEquals(modes, selected)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun actions(steam: Boolean, displays: List<SecondScreenDisplay>,
        micAvailable: Boolean = false, micEnabled: Boolean = false, onMic: (Boolean) -> Unit = {},
        desktop: Boolean = !steam, direct: Boolean = false, onInputSelection: (InputRole?) -> Unit = {},
        onClose: () -> Unit = {}, mode: SecondScreenMode = SecondScreenMode.NONE, gameSwap: Boolean = false,
        picturePosition: String = "center", onPicturePosition: (String) -> Unit = {},
        controller: ControllerPrefs.Settings? = null, onOpacity: (Int) -> Unit = {},
        monitorSize: Pair<Int, Int>? = null, monitorResolution: String = "720p",
        monitorUsesDefault: Boolean = false, monitorDefaultSize: Pair<Int, Int>? = null, onMonitorResolution: (String) -> Unit = {},
        select: (SecondScreenMode) -> Unit = {}) =
        DrawerActions(steam = steam, desktop = desktop, direct = direct, onInputSelection = onInputSelection,
            picturePosition = picturePosition, onPicturePosition = onPicturePosition,
            isHomeApp = false, androidApps = emptyList(), hudOn = false,
            controller = controller, onControllerOpacity = onOpacity,
            micAvailable = micAvailable, micEnabled = micEnabled, onMicEnabled = onMic,
            frameGen = FrameGen.Mode.OFF, lossless = Lossless.State.NONE, oscMode = "never",
            suspendPolicy = "auto", backActionsInverted = false,
            touchMode = "auto", touchAuto = "trackpad", fexPreset = "default",
            secondScreenMode = mode, secondScreenDisplays = displays, selectedSecondScreenDisplay = 1, gameSwapAvailable = gameSwap,
            monitorSize = monitorSize, monitorResolution = monitorResolution, monitorUsesDefault = monitorUsesDefault,
            monitorDefaultSize = monitorDefaultSize, onMonitorResolution = onMonitorResolution,
            onHud = {}, onFrameGenPick = {}, onKeyboard = {}, onHardwareKeyboard = {},
            onSteamMenu = null, onQam = null, onOsc = {}, onSuspendPolicy = {}, onBackActionsInverted = {},
            onTouch = {}, onFexPreset = {}, onSecondScreenMode = select, onSecondScreenDisplay = {},
            onLaunchAndroidApp = { _, _ -> }, onBackground = {}, onShareLogs = {}, onStop = {}, onClose = onClose)
}
