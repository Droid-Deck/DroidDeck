package com.droiddeck.launcher.input

import android.hardware.input.InputManager
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import androidx.compose.runtime.MutableState
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.glasses.TrackingRecovery
import com.droiddeck.launcher.ui.TrackingRecoveryView
import com.droiddeck.launcher.session.LoadingState
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [JoyConPadTest.RecordingWriter::class,
    PadBridgeRoutingTest.RegisteredKeyEvent::class])
class SessionBackBindingTest {
    private val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
    private val bridge = PadBridge(File(activity.cacheDir, "back-binding"))
    private val events = mutableListOf<Pair<Int, Boolean>>()
    private val router = InputRouter(object : InputOutput {
        override fun key(code: Int, down: Boolean) { events += code to down }
        override fun button(code: Int, down: Boolean) {}
        override fun pointer(dx: Float, dy: Float) {}
        override fun scroll(steps: Int) {}
        override fun command(command: InputCommand) {}
        override fun requestMotion() {}
    })
    private val bindings = PhysicalInputBindings(router)
    private val previousMode = SessionState.mode
    private val previousRunning = SessionState.running
    private val previousFrame = SessionState.firstFrameSeen
    private val previousDeck = SessionState.deckPad
    private val previousSuspended = SessionState.suspended

    @Before fun setUp() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.running = true
        SessionState.firstFrameSeen = true
        SessionState.deckPad = true
        SessionState.suspended = false
        ReflectionHelpers.setStaticField(FakeInputWriter::class.java, "padType", FakeInputWriter.PAD_TYPE_DECK)
        ReflectionHelpers.setField(activity, "padBridge", bridge)
        ReflectionHelpers.setField(activity, "physicalInputBindings", bindings)
        ReflectionHelpers.setField(activity, "loading", LoadingState(activity).apply { visible = false })
        ReflectionHelpers.getField<MutableState<Boolean>>(activity, "resumed\$delegate").value = true
        val device = InputDeviceBuilder.newBuilder().setId(42).setName("Back key").setDescriptor("back-key")
            .setSources(InputDevice.SOURCE_KEYBOARD).setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC).build()
        shadowOf(activity.getSystemService(InputManager::class.java)).addInputDevice(device)
        bridge.setInputRouter(router)
        bridge.start()
    }

    @After fun close() {
        ReflectionHelpers.getField<BackQamInput>(activity, "backQamInput").cancel()
        ReflectionHelpers.getField<BackTaps>(activity, "backTaps").cancel()
        bindings.close()
        bridge.stop()
        SessionState.mode = previousMode
        SessionState.running = previousRunning
        SessionState.firstFrameSeen = previousFrame
        SessionState.deckPad = previousDeck
        SessionState.suspended = previousSuspended
    }

    @Test fun recoveryBlocksHomeRelayUntilBothOverlaysClearAndCancelsHeldGuide() {
        val problem = ReflectionHelpers.getField<MutableState<TrackingRecovery?>>(activity, "trackingRecovery\$delegate")
        fun enabled() = ReflectionHelpers.callInstanceMethod<Boolean>(activity, "canRelayHome")
        fun route(view: TrackingRecoveryView?) = ReflectionHelpers.callInstanceMethod<Unit>(activity,
            "routeRecoveryInput", ReflectionHelpers.ClassParameter.from(TrackingRecoveryView::class.java, view))
        val pressed = mutableListOf<Boolean>()
        var cancelled = false
        HomeButtonShortcuts.attach(activity, ::enabled, { pressed.add(it) }, { cancelled = true })
        try {
            assertTrue(enabled())
            val input = ReflectionHelpers.getField<HomeGuideInput>(HomeButtonShortcuts, "input")
            assertTrue(input.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME), enabled()))
            route(TrackingRecoveryView(activity, onSettings = {}))
            assertEquals(listOf(true, false), pressed)
            assertTrue(cancelled)
            assertFalse(enabled())
            problem.value = TrackingRecovery.READ_ERROR
            route(null)
            assertFalse(enabled())
            problem.value = TrackingRecovery.RETRYING
            assertFalse(enabled())
            problem.value = null
            assertTrue(enabled())
        } finally {
            HomeButtonShortcuts.detach(activity)
        }
    }

    @Test fun passiveRecoveryBlocksBothSteamShortcutsButKeepsTheLocalDrawer() {
        val recovery = ReflectionHelpers.getField<MutableState<TrackingRecovery?>>(activity, "trackingRecovery\$delegate")
        val shortcuts = ReflectionHelpers.getField<PhysicalShortcutRouter>(activity, "physicalShortcuts")
        fun key(code: Int, down: Boolean) = KeyEvent(0, 0, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            code, 0, 0, 42, code, 0, InputDevice.SOURCE_GAMEPAD)
        val bindings = mapOf(KeyEvent.KEYCODE_BUTTON_X to PhysicalShortcuts.Action.STEAM,
            KeyEvent.KEYCODE_BUTTON_Y to PhysicalShortcuts.Action.QAM,
            KeyEvent.KEYCODE_BUTTON_Z to PhysicalShortcuts.Action.DROIDDECK)
        shortcuts.bindings = bindings.map { (code, action) ->
            PhysicalShortcuts.Binding(PhysicalShortcuts.button(key(code, true))!!, action)
        }
        for ((code, button) in listOf(KeyEvent.KEYCODE_BUTTON_X to PadState.GUIDE, KeyEvent.KEYCODE_BUTTON_Y to PadState.QAM)) {
            for (problem in listOf(TrackingRecovery.LOST, TrackingRecovery.STABILIZING)) {
                recovery.value = problem
                assertTrue(activity.dispatchKeyEvent(key(code, true)))
                assertFalse(JoyConPadTest.RecordingWriter.pads[0]?.isDown(button) == true)
                assertTrue(activity.dispatchKeyEvent(key(code, false)))
            }
            recovery.value = null
            assertTrue(activity.dispatchKeyEvent(key(code, true)))
            assertTrue(JoyConPadTest.RecordingWriter.pads[0]!!.isDown(button))
            recovery.value = TrackingRecovery.LOST
            assertTrue(activity.dispatchKeyEvent(key(code, false)))
            advance(500)
        }
        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_Z, true)))
        assertTrue(drawerOpen())
        assertTrue(activity.dispatchKeyEvent(key(KeyEvent.KEYCODE_BUTTON_Z, false)))
    }

    @Test fun recoveryReleasesHeldMappingsAndShortcutsWithoutRunningThem() {
        fun key(code: Int, down: Boolean) = KeyEvent(0, 0, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            code, 0, 0, 42, code, 0, InputDevice.SOURCE_KEYBOARD)
        fun route(view: TrackingRecoveryView?) = ReflectionHelpers.callInstanceMethod<Unit>(activity,
            "routeRecoveryInput", ReflectionHelpers.ClassParameter.from(TrackingRecoveryView::class.java, view))
        val mapped = key(KeyEvent.KEYCODE_F1, true)
        val shortcut = key(KeyEvent.KEYCODE_F2, true)
        bindings.configure(listOf(PhysicalInputBinding(PhysicalInputKey.capture(mapped)!!, InputAction.Keys(listOf(28)))))
        val shortcuts = ReflectionHelpers.getField<PhysicalShortcutRouter>(activity, "physicalShortcuts")
        shortcuts.bindings = listOf(PhysicalShortcuts.Binding(PhysicalShortcuts.button(shortcut)!!, PhysicalShortcuts.Action.DROIDDECK))
        assertTrue(activity.dispatchKeyEvent(mapped))
        assertTrue(shortcuts.onKey(shortcut, enabled = true, steam = true) {})
        route(TrackingRecoveryView(activity, onSettings = {}))
        for (code in listOf(mapped.keyCode, shortcut.keyCode)) {
            assertTrue(activity.dispatchKeyEvent(key(code, false)))
            assertTrue(activity.dispatchKeyEvent(key(code, true)))
            assertTrue(activity.dispatchKeyEvent(key(code, false)))
        }
        assertFalse(drawerOpen())
        assertEquals(listOf(28 to true, 28 to false), events)
        route(null)
        bridge.setInputEnabled(true)
        assertTrue(activity.dispatchKeyEvent(mapped))
        assertEquals(28 to true, events.last())
        assertTrue(activity.dispatchKeyEvent(shortcut))
        assertTrue(drawerOpen())
    }

    @Test fun capturedBackBindingTakesPrecedenceOverTheDefaultQamShortcut() {
        bindings.configure(listOf(PhysicalInputBinding(PhysicalInputKey.capture(event(true))!!, InputAction.Keys(listOf(28)))))
        assertTrue(activity.dispatchKeyEvent(event(true)))
        assertEquals(listOf(28 to true), events)
        advance(700)
        assertFalse(JoyConPadTest.RecordingWriter.pads[0]?.isDown(PadState.QAM) == true)
        assertTrue(activity.dispatchKeyEvent(event(false)))
        assertEquals(listOf(28 to true, 28 to false), events)
    }

    @Test fun anUnmappedBackKeyStillHoldsAndReleasesQam() {
        assertTrue(activity.dispatchKeyEvent(event(true)))
        advance(700)
        assertTrue(JoyConPadTest.RecordingWriter.pads[0]!!.isDown(PadState.QAM))
        assertTrue(activity.dispatchKeyEvent(event(false)))
        advance(1000)
        assertFalse(JoyConPadTest.RecordingWriter.pads[0]!!.isDown(PadState.QAM))
        assertTrue(events.isEmpty())
    }

    @Test fun steamSingleBackOpensTheDrawerAfterTheDoubleTapWindow() {
        tapBack()
        advance(499)
        assertFalse(drawerOpen())
        advance(1)
        assertTrue(drawerOpen())
        assertFalse(JoyConPadTest.RecordingWriter.pads[0]!!.isDown(PadState.QAM))
    }

    @Test fun steamDoubleBackOpensQuickAccessWithoutOpeningTheDrawerFirst() {
        tapBack()
        advance(100)
        assertFalse(drawerOpen())
        tapBack()
        assertTrue(JoyConPadTest.RecordingWriter.pads[0]!!.isDown(PadState.QAM))
        assertFalse(drawerOpen())
        advance(500)
        assertFalse(drawerOpen())
    }

    @Test fun desktopBackStillOpensImmediatelyAndDoesNotToggleTwice() {
        SessionState.mode = SessionService.MODE_DESKTOP
        val taps = ReflectionHelpers.getField<BackTaps>(activity, "backTaps")
        taps.tap()
        assertTrue(drawerOpen())
        advance(100)
        taps.tap()
        assertTrue(drawerOpen())
    }

    private fun tapBack() {
        assertTrue(activity.dispatchKeyEvent(event(true)))
        assertTrue(activity.dispatchKeyEvent(event(false)))
    }

    @Test fun capturedProfileBindingTakesPrecedenceOverGlobalShortcut() {
        assignMenuShortcut()
        bindings.configure(listOf(PhysicalInputBinding(PhysicalInputKey.capture(event(true))!!, InputAction.Keys(listOf(28)))))
        assertTrue(activity.dispatchKeyEvent(event(true)))
        assertTrue(activity.dispatchKeyEvent(event(false)))
        assertEquals(listOf(28 to true, 28 to false), events)
        assertFalse(drawerOpen())
    }

    @Test fun globalShortcutOverridesDefaultBackQamAndConsumesReleaseAcrossMenuChange() {
        assignMenuShortcut()
        assertTrue(activity.dispatchKeyEvent(event(true)))
        assertTrue(drawerOpen())
        advance(700)
        assertFalse(JoyConPadTest.RecordingWriter.pads[0]?.isDown(PadState.QAM) == true)
        assertTrue(activity.dispatchKeyEvent(event(false)))
        assertTrue(drawerOpen())
        assertTrue(activity.dispatchKeyEvent(event(true)))
        assertFalse(drawerOpen())
        assertTrue(activity.dispatchKeyEvent(event(false)))
        assertTrue(events.isEmpty())
    }

    @Test fun inputSettingsDoNotExecuteGlobalShortcuts() {
        assignMenuShortcut()
        ReflectionHelpers.getField<MutableState<Boolean>>(activity, "inputSettingsOpen\$delegate").value = true
        activity.dispatchKeyEvent(event(true))
        activity.dispatchKeyEvent(event(false))
        assertFalse(drawerOpen())
        assertTrue(events.isEmpty())
    }

    private fun assignMenuShortcut() {
        ReflectionHelpers.getField<PhysicalShortcutRouter>(activity, "physicalShortcuts").bindings =
            listOf(PhysicalShortcuts.Binding(PhysicalShortcuts.button(event(true))!!, PhysicalShortcuts.Action.DROIDDECK))
    }

    private fun drawerOpen(): Boolean =
        ReflectionHelpers.getField<MutableState<Boolean>>(activity, "drawerOpenState\$delegate").value

    private fun event(down: Boolean) = KeyEvent(0L, 0L, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
        KeyEvent.KEYCODE_BACK, 0, 0, 42, 158, 0, InputDevice.SOURCE_KEYBOARD)

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
}
