package com.droiddeck.launcher.input

import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.compose.runtime.MutableState
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.ui.InputSurfaceView
import com.droiddeck.launcher.ui.SecondScreenPresentation
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionTouchRoutingTest {
    private lateinit var activity: SessionActivity
    private lateinit var steam: SteamTouchControls
    private lateinit var touchpad: TouchpadGestures
    private val directory = Files.createTempDirectory("touch-routing").toFile()

    @Before fun setUp() {
        activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        activity.getSharedPreferences("session", 0).edit().clear().commit()
        SessionState.mode = SessionService.MODE_STEAM
        SteamTouchDevice.prepare(directory)
        steam = SteamTouchControls(activity, SteamTouchDevice.current!!, {}, {})
        steam.visibility = View.VISIBLE
        touchpad = TouchpadGestures(8f, object : PointerGestures.Listener {
            override fun onMove(x: Float, y: Float) {}
            override fun onButton(button: Int, pressed: Boolean, x: Float, y: Float) {}
            override fun onWheel(steps: Int) {}
            override fun onLongPress() {}
        })
        field("onScreenControls", OnScreenControls(activity, null).apply { visibility = View.GONE })
        field("steamTouchControls", steam)
        field("steamTouchOptions", SteamTouchConfig.Options(inputMode = SteamTouchConfig.INPUT_MOUSE, mouseMode = SteamTouchConfig.MOUSE_ABSOLUTE, trackpadSensitivity = 2f))
        field("touchpad", touchpad)
        field("routedTouchMode", SessionPrefs.TOUCH_DIRECT)
    }

    @After fun tearDown() {
        SteamTouchDevice.release()
        directory.deleteRecursively()
        SessionState.mode = SessionService.MODE_STEAM
    }

    @Test fun disablingSteamTouchRestoresEverySavedModeEvenWhenRegularControlsAreAlreadyHidden() {
        for (mode in listOf(SessionPrefs.TOUCH_PAD, SessionPrefs.TOUCH_DIRECT, SessionPrefs.TOUCH_AUTO, SessionPrefs.TOUCH_OFF)) {
            SessionPrefs.setTouchMode(activity, mode)
            SessionPrefs.setOscMode(activity, SessionPrefs.OSC_NEVER)
            steam.visibility = View.VISIBLE
            invoke("readPrefs")
            assertEquals(SessionPrefs.TOUCH_DIRECT, ReflectionHelpers.getField<String>(activity, "routedTouchMode"))
            invoke("updateOnScreenControls")
            assertEquals(View.GONE, steam.visibility)
            assertEquals(mode, ReflectionHelpers.getField<String>(activity, "routedTouchMode"))
            assertEquals(1.15f, touchpad.sensitivity, 0f)
        }
    }

    @Test fun pinnedKeysStayVisibleWhenSwitchingToASeparateDockPreset() {
        val controls: OnScreenControls = ReflectionHelpers.getField(activity, "onScreenControls")
        val key = InputSurfaceElement(InputControl.A, .45f, .1f, .1f, .1f, "imported:0", alwaysShown = true)
        val layout = SavedInputLayout("pinned", "Pinned", listOf(key))
        field("primaryInputLayout", layout)
        controls.updateLayout(layout)
        val surface = SurfaceView(activity)
        field("surfaceView", surface)
        field("sessionRoot", FrameLayout(activity).apply {
            addView(surface, FrameLayout.LayoutParams(-1, -1))
            addView(controls)
            layout(0, 0, 800, 1200)
        })
        SessionPrefs.setUnfoldedControls(activity, true)
        SessionPrefs.setUnfoldedControlsWithController(activity, true)
        val deck: MutableState<Boolean> = ReflectionHelpers.getField(activity, "unfoldedDeckAvailable\$delegate")
        deck.value = true
        val followScreen = SessionState.followScreen
        SessionState.followScreen = true
        try {
            invoke("applyUnfoldedControls")
            val dockState: MutableState<OnScreenControls?> = ReflectionHelpers.getField(activity, "unfoldedPanel\$delegate")
            val dock = checkNotNull(dockState.value)
            assertEquals(listOf(key.id), dock.inputSurface.shownElements.map { it.id })
            assertEquals(View.GONE, controls.visibility)

            fun choose(layout: UnfoldedLayout) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "chooseUnfoldedLayout",
                ReflectionHelpers.ClassParameter.from(UnfoldedLayout::class.java, layout))
            chooseSecondScreen(true)
            for (preset in UnfoldedLayout.entries.filter { it.deck != null }) {
                choose(preset)
                assertEquals(preset.name, View.GONE, dock.visibility)
                assertEquals(preset.name, View.VISIBLE, controls.visibility)
                assertTrue(controls.isPinnedOnly)
                assertEquals(listOf(key.id), controls.inputSurface.shownElements.map { it.id })
            }
            chooseSecondScreen(false)
            assertEquals(UnfoldedLayout.BOTH, SessionPrefs.unfoldedLayout(activity))
            assertEquals(View.VISIBLE, dock.visibility)
            assertEquals(View.GONE, controls.visibility)
        } finally {
            SessionState.followScreen = followScreen
        }
    }

    @Test fun connectingAControllerSwitchesToTheSavedSecondaryLayoutWithoutClosingTheDock() {
        SessionState.mode = SessionService.MODE_RUN
        val surface = SurfaceView(activity)
        field("surfaceView", surface)
        field("sessionRoot", FrameLayout(activity).apply {
            addView(surface, FrameLayout.LayoutParams(-1, -1))
            layout(0, 0, 800, 1200)
        })
        SessionPrefs.setUnfoldedControls(activity, true)
        val followScreen = SessionState.followScreen
        val connected = SteamControllerBle.connected
        SessionState.followScreen = true
        try {
            ReflectionHelpers.setStaticField(SteamControllerBle::class.java, "connected", false)
            invoke("applyUnfoldedControls")
            val dockState: MutableState<OnScreenControls?> = ReflectionHelpers.getField(activity, "unfoldedPanel\$delegate")
            val dock = checkNotNull(dockState.value)
            assertEquals(View.VISIBLE, dock.visibility)

            ReflectionHelpers.setStaticField(SteamControllerBle::class.java, "connected", true)
            invoke("refreshControls")
            assertEquals(dock, dockState.value)
            assertEquals(View.GONE, dock.visibility)
            assertTrue(SessionPrefs.unfoldedControls(activity))
            assertEquals(false, SessionPrefs.unfoldedControlsSecondScreen(activity))
            fun chooseKeep(on: Boolean) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "chooseUnfoldedControlsWithController",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, on))
            chooseKeep(true)
            assertEquals(View.VISIBLE, dock.visibility)
            chooseKeep(false)
            assertEquals(View.GONE, dock.visibility)

            ReflectionHelpers.setStaticField(SteamControllerBle::class.java, "connected", false)
            invoke("refreshControls")
            assertEquals(dock, dockState.value)
            assertEquals(View.VISIBLE, dock.visibility)
        } finally {
            ReflectionHelpers.setStaticField(SteamControllerBle::class.java, "connected", connected)
            SessionState.followScreen = followScreen
        }
    }

    @Test fun aPhoneUsesItsPrimaryLayoutOnMainAndKeepsItsIndependentSecondaryLayout() {
        SessionState.mode = SessionService.MODE_RUN
        val key = InputSurfaceElement(InputControl.A, .45f, .1f, .1f, .1f, "primary:0")
        field("primaryInputLayout", SavedInputLayout("phone", "Phone", listOf(key)))
        val surface = SurfaceView(activity)
        field("surfaceView", surface)
        field("sessionRoot", FrameLayout(activity).apply {
            addView(surface, FrameLayout.LayoutParams(-1, -1))
            layout(0, 0, 800, 1200)
        })
        SessionPrefs.setUnfoldedControls(activity, true)
        val followScreen = SessionState.followScreen
        SessionState.followScreen = true
        try {
            invoke("applyUnfoldedControls")
            val dock = checkNotNull(ReflectionHelpers.getField<MutableState<OnScreenControls?>>(activity,
                "unfoldedPanel\$delegate").value)
            fun choose(layout: UnfoldedLayout) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "chooseUnfoldedLayout",
                ReflectionHelpers.ClassParameter.from(UnfoldedLayout::class.java, layout))
            fun secondary() = ReflectionHelpers.getField<InputSurfaceView?>(activity, "unfoldedPresetSurface")

            choose(UnfoldedLayout.KEYBOARD_TRACKPAD)
            assertEquals(View.VISIBLE, dock.visibility)
            assertEquals(listOf(key.id), dock.inputSurface.shownElements.map { it.id })
            assertEquals(null, secondary())
            chooseSecondScreen(true)
            assertEquals(View.GONE, dock.visibility)
            assertEquals(listOf(InputControl.RIGHT_PAD), secondary()?.shownElements?.map { it.control })
            choose(UnfoldedLayout.PROFILE_CONTROLS)
            val saved = InputLibraries.read(activity).activeLayout(false, InputRole.SECONDARY)
            assertTrue(saved?.elements.orEmpty().isNotEmpty())
            assertEquals(saved?.elements?.map { it.id }, secondary()?.shownElements?.map { it.id })
            chooseSecondScreen(false)
            assertEquals(UnfoldedLayout.PROFILE_CONTROLS, SessionPrefs.unfoldedLayout(activity))
            assertEquals(false, SessionPrefs.unfoldedControlsSecondScreen(activity))
            assertEquals(listOf(key.id), dock.inputSurface.shownElements.map { it.id })
        } finally {
            SessionState.followScreen = followScreen
        }
    }

    @Test fun reloadingDockPreferencesAfterEditingTheDeckPanelKeepsMainScreen() {
        fun screen() = ReflectionHelpers.getField<MutableState<Boolean>>(activity, "unfoldedControlsSecondScreen\$delegate").value
        fun layout() = ReflectionHelpers.getField<MutableState<UnfoldedLayout>>(activity, "unfoldedLayout\$delegate").value
        invoke("readPrefs")
        assertEquals(false, screen())
        assertEquals(UnfoldedLayout.GAMEPAD, layout())

        SessionPrefs.setDeckPanel(activity, DeckPanel.GRIPS)
        invoke("readPrefs")
        assertEquals(false, screen())
        assertEquals(UnfoldedLayout.GAMEPAD, layout())
        assertEquals(DeckPanel.GRIPS, SessionPrefs.deckPanel(activity))
    }

    @Test
    @Config(shadows = [JoyConPadTest.RecordingWriter::class])
    fun secondaryBindingsOpenTheKeyboardOnTheDisplayThatOwnsTheControls() {
        val key = InputSurfaceElement(InputControl.A, .1f, .1f, .2f, .2f, "keyboard-command")
        val bindings = InputProfile("keyboard-routing", elements = mapOf(
            InputRole.SECONDARY to mapOf(key.id to InputAction.Command(InputCommand.KEYBOARD)),
        ))
        val bridge = PadBridge(directory).apply {
            setInputRouter(InputRouter(ReflectionHelpers.getField<InputOutput>(activity, "inputOutput")))
            setInputProfile(bindings)
        }
        val display = activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val panel = SecondScreenPresentation(activity, display, {}, {}, {}, pad = bridge)
        val pcKeyboard = ReflectionHelpers.getField<MutableState<Boolean>>(activity, "pcKeyboardOpen\$delegate")
        val suspended = SessionState.suspended
        SessionState.suspended = false
        try {
            InputLibraries.update(activity) { library ->
                val layout = checkNotNull(library.activeLayout(false, InputRole.SECONDARY))
                library.withLayout(layout.copy(elements = listOf(key)))
            }
            panel.show()
            panel.showMode(SecondScreenMode.CUSTOM_CONTROLS)
            val external = checkNotNull(panel.controlsView)
            val externalKeyboard = ReflectionHelpers.getField<KeyboardHost>(panel, "keyboardHost")
            field("secondScreenPresentation", panel)
            field("padBridge", bridge)
            ReflectionHelpers.getField<MutableState<Boolean>>(activity, "resumed\$delegate").value = true
            ReflectionHelpers.getField<MutableState<Boolean>>(activity, "unfoldedControlsSecondScreen\$delegate").value = true
            field("unfoldedPresetLayout", SavedInputLayout("inline", "Inline", listOf(key)))
            field("unfoldedPresetBindings", bindings)
            val main = OnScreenControls(activity, bridge)
            val column = LinearLayout(activity).apply { addView(main); addView(View(activity)) }
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "showUnfoldedControls",
                ReflectionHelpers.ClassParameter.from(LinearLayout::class.java, column),
                ReflectionHelpers.ClassParameter.from(OnScreenControls::class.java, main))
            val inline = ReflectionHelpers.getField<InputSurfaceView>(activity, "unfoldedPresetSurface")

            fun press(surface: InputSurfaceView) {
                assertEquals(InputRole.SECONDARY, surface.inputRole)
                assertTrue(surface.hold(key.id, 0, true))
                assertTrue(surface.hold(key.id, 0, false))
                shadowOf(Looper.getMainLooper()).idle()
            }

            press(external)
            assertFalse(pcKeyboard.value)
            assertTrue(externalKeyboard.shown)
            externalKeyboard.hide()

            press(inline)
            assertTrue(pcKeyboard.value)
            assertFalse(externalKeyboard.shown)
        } finally {
            panel.closeControls()
            bridge.stop()
            SessionState.suspended = suspended
        }
    }

    private fun chooseSecondScreen(second: Boolean) = ReflectionHelpers.callInstanceMethod<Unit>(activity, "chooseUnfoldedControlsSecondScreen",
        ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, second))

    private fun field(name: String, value: Any) = ReflectionHelpers.setField(activity, name, value)
    private fun invoke(name: String) = ReflectionHelpers.callInstanceMethod<Any?>(activity, name)
}
