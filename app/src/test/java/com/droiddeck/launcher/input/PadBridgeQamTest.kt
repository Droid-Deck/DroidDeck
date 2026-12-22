package com.droiddeck.launcher.input

import android.os.Handler
import android.os.Looper
import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.droiddeck.launcher.session.SessionState
import java.nio.file.Files
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.InputDeviceBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, instrumentedPackages = ["com.droiddeck.launcher.input.FakeInputWriter", "com.droiddeck.launcher.wayland.WaylandCompositor"],
    shadows = [JoyConPadTest.RecordingWriter::class, PadBridgeRoutingTest.RegisteredKeyEvent::class,
        PadBridgeRoutingTest.RegisteredMotionEvent::class, SessionGestureRoutingTest.CompositorShadow::class])
class PadBridgeQamTest {
    private val directory = Files.createTempDirectory("qam-pad").toFile()
    private lateinit var bridge: PadBridge

    @Before fun start() {
        JoyConPadTest.RecordingWriter.pads.clear()
        ReflectionHelpers.setStaticField(FakeInputWriter::class.java, "padType", FakeInputWriter.PAD_TYPE_DECK)
        SessionState.deckPad = true
        bridge = PadBridge(directory)
        assertTrue(bridge.start())
    }

    @After fun stop() {
        bridge.stop()
        SessionState.deckPad = false
        directory.deleteRecursively()
    }

    @Test fun onlyNativeQamControllersAcceptAHeldBack() {
        for (type in listOf(-1, FakeInputWriter.PAD_TYPE_DECK, FakeInputWriter.PAD_TYPE_STEAM,
            FakeInputWriter.PAD_TYPE_XBOX, FakeInputWriter.PAD_TYPE_DS4, FakeInputWriter.PAD_TYPE_DUALSENSE)) {
            ReflectionHelpers.setStaticField(FakeInputWriter::class.java, "padType", type)
            val supported = type <= FakeInputWriter.PAD_TYPE_STEAM
            assertEquals(supported, bridge.canHoldQam())
            bridge.setBackQamPressed(true)
            bridge.applyExternal({}, false)
            assertEquals(supported, pad().isDown(PadState.QAM))
            bridge.setBackQamPressed(false)
            advanceTime()
        }
        SessionState.deckPad = false
        assertFalse(bridge.canHoldQam())
    }

    @Test fun qamAndOtherButtonsShareAReportUntilBackIsReleased() {
        bridge.setBackQamPressed(true)
        advanceTime()
        bridge.applyExternal({ it.press(PadState.X, true); it.press(PadState.SELECT, true) }, true)
        advanceTime()
        assertTrue(pad().isDown(PadState.QAM))
        assertTrue(pad().isDown(PadState.X))
        assertTrue(pad().isDown(PadState.SELECT))
        bridge.setBackQamPressed(false)
        advanceTime()
        assertFalse(pad().isDown(PadState.QAM))
        assertTrue(pad().isDown(PadState.X))
        assertTrue(pad().isDown(PadState.SELECT))
    }

    @Test fun touchQamAndBackHaveIndependentReleases() {
        bridge.setBackQamPressed(true)
        bridge.setSystemButtons(false, true)
        bridge.setBackQamPressed(false)
        assertTrue(pad().isDown(PadState.QAM))
        bridge.setBackQamPressed(true)
        bridge.setSystemButtons(false, false)
        assertTrue(pad().isDown(PadState.QAM))
        bridge.setBackQamPressed(false)
        advanceTime()
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun aTimedQamTapCannotReleaseAHeldBack() {
        bridge.triggerQam()
        bridge.setBackQamPressed(true)
        advanceTime()
        assertTrue(pad().isDown(PadState.QAM))
        bridge.setBackQamPressed(false)
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun releasingAllOrStoppingClearsTheHold() {
        bridge.setBackQamPressed(true)
        bridge.releaseAll()
        assertFalse(pad().isDown(PadState.QAM))
        bridge.setBackQamPressed(true)
        bridge.stop()
        bridge.start()
        bridge.applyExternal({}, false)
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun disablingTheBuiltinPadClearsAndRejectsTheHold() {
        bridge.setBackQamPressed(true)
        bridge.setBuiltinPad(false)
        assertFalse(bridge.canHoldQam())
        assertFalse(pad().isDown(PadState.QAM))
        bridge.setBackQamPressed(true)
        bridge.setBuiltinPad(true)
        bridge.applyExternal({}, false)
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun aQuickPartnerPressReachesSteamWithQamAndReleasesIndependently() {
        val device = controller()
        val taps = mutableListOf<Boolean>()
        val input = BackQamInput(bridge::setBackQamPressed, taps::add)
        bridge.setOnChordInput {
            assertFalse(pad().isDown(PadState.X))
            input.onChordInput()
        }
        input.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK), true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
        assertTrue(bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_X)))
        assertTrue(pad().isDown(PadState.QAM))
        assertFalse(pad().isDown(PadState.X))
        advance(79)
        assertFalse(pad().isDown(PadState.X))
        advance(1)
        assertTrue(pad().isDown(PadState.X))
        input.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK), true)
        assertFalse(pad().isDown(PadState.QAM))
        assertTrue(pad().isDown(PadState.X))
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.ACTION_UP))
        advance(80)
        assertFalse(pad().isDown(PadState.X))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(taps.isEmpty())
    }

    @Test fun onlyFreshAcceptedPrimaryControllerPressesPromoteAChord() {
        val device = controller()
        val second = controller(11)
        val promoted = mutableListOf<Boolean>()
        bridge.setOnChordInput { promoted.add(true) }
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.ACTION_UP))
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_X, repeat = 1))
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_A))
        bridge.onKeyEvent(key(second, KeyEvent.KEYCODE_BUTTON_X))
        bridge.setExcluded { it == device.id }
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_X))
        assertTrue(promoted.isEmpty())
        bridge.setExcluded { false }
        for (code in listOf(KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_BUTTON_L2)) {
            bridge.onKeyEvent(key(device, code))
        }
        assertEquals(3, promoted.size)
    }

    @Test fun aQuickChordKeepsItsPressAndReleaseAfterTheModifierLead() {
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.press(PadState.X, true) }, true)
        advance(20)
        bridge.applyExternal({ it.press(PadState.X, false) }, true)
        bridge.setBackQamPressed(false)
        assertTrue(pad().isDown(PadState.QAM))
        assertFalse(pad().isDown(PadState.X))
        advance(60)
        assertTrue(pad().isDown(PadState.QAM))
        assertTrue(pad().isDown(PadState.X))
        advance(19)
        assertTrue(pad().isDown(PadState.X))
        advance(1)
        assertFalse(pad().isDown(PadState.X))
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun cancellationDiscardsQueuedPartnersAndTheirReleases() {
        val input = BackQamInput(bridge::setBackQamPressed, {}, onCancel = bridge::cancelBackQam)
        input.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK), true)
        input.onChordInput()
        bridge.applyExternal({ it.press(PadState.LB, true) }, true)
        input.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK), true)
        input.cancel()
        advance(1000)
        assertFalse(pad().isDown(PadState.LB))
        assertFalse(pad().isDown(PadState.QAM))
        bridge.applyExternal({ it.press(PadState.X, true) }, true)
        input.cancel()
        assertTrue(pad().isDown(PadState.X))
    }

    @Test fun aSettledHoldDoesNotDelayLaterPartnerInput() {
        bridge.setBackQamPressed(true)
        advance(80)
        bridge.applyExternal({ it.press(PadState.LB, true) }, true)
        assertTrue(pad().isDown(PadState.LB))
        bridge.setBackQamPressed(false)
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun disconnectingThePartnerControllerDiscardsItsQueuedPress() {
        val device = controller()
        bridge.setBackQamPressed(true)
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_L1))
        advance(20)
        bridge.onDeviceRemoved(device.id)
        assertTrue(pad().isDown(PadState.QAM))
        assertFalse(pad().isDown(PadState.LB))
        advance(60)
        assertFalse(pad().isDown(PadState.LB))
        advance(1000)
        assertFalse(pad().isDown(PadState.LB))
        assertTrue(pad().isDown(PadState.QAM))
    }

    @Test fun disconnectingThePartnerControllerImmediatelyReleasesADeliveredPress() {
        val device = controller()
        bridge.setBackQamPressed(true)
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_L1))
        advance(80)
        assertTrue(pad().isDown(PadState.LB))
        bridge.onDeviceRemoved(device.id)
        assertFalse(pad().isDown(PadState.LB))
        assertTrue(pad().isDown(PadState.QAM))
        advance(1000)
        assertFalse(pad().isDown(PadState.LB))
    }

    @Test fun removingAnotherPlayerDoesNotDiscardThePrimaryPlayersQueuedChord() {
        val device = controller()
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.ACTION_UP))
        val other = controller(11)
        bridge.onKeyEvent(key(other, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.ACTION_UP))
        bridge.setBackQamPressed(true)
        bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_L1))
        bridge.onDeviceRemoved(other.id)
        advance(80)
        assertTrue(pad().isDown(PadState.LB))
        assertTrue(pad().isDown(PadState.QAM))
    }

    @Test fun pairingOnAnIgnoredRailKeyImmediatelyReleasesDeliveredButtonsAndDropsQueuedOnes() {
        val left = controller(product = 0x2006)
        bridge.setBackQamPressed(true)
        bridge.onKeyEvent(key(left, KeyEvent.KEYCODE_BUTTON_L1))
        advance(80)
        assertTrue(pad().isDown(PadState.LB))
        bridge.onKeyEvent(key(left, KeyEvent.KEYCODE_BUTTON_X))
        val right = controller(11, product = 0x2007)
        assertTrue(bridge.onKeyEvent(key(right, KeyEvent.KEYCODE_BUTTON_L1, scan = 0x136)))
        assertFalse(pad().isDown(PadState.LB))
        assertFalse(pad().isDown(PadState.X))
        assertTrue(pad().isDown(PadState.QAM))
        advance(1000)
        assertFalse(pad().isDown(PadState.LB))
        assertFalse(pad().isDown(PadState.X))
    }

    @Test fun queuedReportsUseTheLiveStickAndStopItImmediatelyOnBackRelease() {
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.press(PadState.X, true); it.leftY = -1f }, true)
        advance(20)
        bridge.applyExternal({ it.leftY = -0.25f }, true)
        advance(60)
        assertEquals(-0.25f, pad().leftY)
        bridge.setBackQamPressed(false)
        assertEquals(0f, pad().leftY)
        advance(1000)
        assertEquals(0f, pad().leftY)
        bridge.applyExternal({ it.leftY = 0f }, true)
        bridge.applyExternal({ it.leftY = 0.75f }, true)
        assertEquals(0.75f, pad().leftY)
    }

    @Test fun releasingBackDuringTheLeadNeverReplaysAnOldStickMovement() {
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.leftY = -1f }, true)
        advance(20)
        bridge.setBackQamPressed(false)
        advance(1000)
        assertEquals(0f, pad().leftY)
        assertFalse(pad().isDown(PadState.QAM))
    }

    @Test fun theInitialPartnerKeepsItsDurationWhenReleasedAfterTheLead() {
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.press(PadState.X, true) }, true)
        advance(100)
        bridge.applyExternal({ it.press(PadState.X, false) }, true)
        assertTrue(pad().isDown(PadState.X))
        advance(79)
        assertTrue(pad().isDown(PadState.X))
        advance(1)
        assertFalse(pad().isDown(PadState.X))
    }

    @Test fun deliberateStickTriggerAndHatMotionPromoteChordsButNeutralAndDriftDoNot() {
        val device = controller()
        val promoted = mutableListOf<Boolean>()
        bridge.setOnChordInput { promoted.add(true) }
        for ((axis, value) in listOf(MotionEvent.AXIS_X to 0f, MotionEvent.AXIS_X to 0.1f,
            MotionEvent.AXIS_LTRIGGER to 0f, MotionEvent.AXIS_HAT_Y to 0f)) motion(device, axis, value)
        assertTrue(promoted.isEmpty())
        for ((axis, value) in listOf(MotionEvent.AXIS_X to -0.15f, MotionEvent.AXIS_LTRIGGER to 0.75f,
            MotionEvent.AXIS_HAT_Y to -1f)) motion(device, axis, value)
        assertEquals(3, promoted.size)
    }

    @Test fun cancellingATouchpadPressDuringTheLeadKeepsOnScreenSelect() {
        val pad = controller(product = 1)
        bridge.onKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_X))
        bridge.applyTouch(Any(), InputRole.SECONDARY) { it.press(PadState.SELECT, true) }
        bridge.setBackQamPressed(true)
        assertTrue(bridge.onTouchpadButton(touchpadButton(touchpad(pad), MotionEvent.ACTION_BUTTON_PRESS)))
        bridge.cancelTouchpadButtons()
        advance(1000)
        assertTrue(pad().isDown(PadState.SELECT))
    }

    @Test fun cancellingATouchpadPressDuringTheLeadDropsItsSelect() {
        val pad = controller(product = 1)
        bridge.onKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_X))
        bridge.setBackQamPressed(true)
        assertTrue(bridge.onTouchpadButton(touchpadButton(touchpad(pad), MotionEvent.ACTION_BUTTON_PRESS)))
        bridge.cancelTouchpadButtons()
        advance(1000)
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun cancellingATouchpadPressReleasesSelectWithoutTheLead() {
        val pad = controller(product = 1)
        bridge.onKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_X))
        bridge.setBackQamPressed(true)
        advanceTime()
        assertTrue(bridge.onTouchpadButton(touchpadButton(touchpad(pad), MotionEvent.ACTION_BUTTON_PRESS)))
        advanceTime()
        assertTrue(pad().isDown(PadState.SELECT))
        bridge.cancelTouchpadButtons()
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun removingTheTouchpadNodeDuringTheLeadDropsItsQueuedSelect() {
        val pad = controller(product = 1)
        val node = touchpad(pad)
        bridge.onKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_X))
        bridge.setBackQamPressed(true)
        assertTrue(bridge.onTouchpadButton(touchpadButton(node, MotionEvent.ACTION_BUTTON_PRESS)))
        bridge.onDeviceRemoved(node.id)
        advance(1000)
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun mouseButtonsFromAControllerWithoutATouchpadAreNotConsumed() {
        val pad = controller(product = 1)
        bridge.onKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_X))
        assertFalse(bridge.onTouchpadButton(touchpadButton(pad, MotionEvent.ACTION_BUTTON_PRESS)))
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun aTouchpadWithTwoControllersOfItsFamilyIsNotRouted() {
        val first = controller(id = 10, product = 1, name = "QAM twin")
        controller(id = 11, product = 1, name = "QAM twin")
        bridge.onKeyEvent(key(first, KeyEvent.KEYCODE_BUTTON_X))
        val node = touchpad(first)
        assertFalse(bridge.onTouchpadButton(touchpadButton(node, MotionEvent.ACTION_BUTTON_PRESS)))
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun aTouchpadClickOnAControllerThatIsStillSettlingIsItsSelect() {
        val pad = controller(product = 1)
        val node = touchpad(pad)
        bridge.controllerAdded()
        assertTrue(bridge.onTouchpadButton(touchpadButton(node, MotionEvent.ACTION_BUTTON_PRESS)))
        assertTrue(pad().isDown(PadState.SELECT))
        assertTrue(bridge.onTouchpadButton(touchpadButton(node, MotionEvent.ACTION_BUTTON_RELEASE)))
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun aClickOnASettlingControllersOwnTouchpadIsItsSelect() {
        val pad = controller(product = 1, sources = InputDevice.SOURCE_TOUCHPAD)
        bridge.controllerAdded()
        assertTrue(bridge.onTouchpadButton(touchpadButton(pad, MotionEvent.ACTION_BUTTON_PRESS)))
        assertTrue(pad().isDown(PadState.SELECT))
    }

    @Test fun aTouchpadClickDoesNotSeatAnExcludedController() {
        val pad = controller(product = 1)
        val node = touchpad(pad)
        bridge.setExcluded { it == pad.id }
        bridge.controllerAdded()
        assertFalse(bridge.onTouchpadButton(touchpadButton(node, MotionEvent.ACTION_BUTTON_PRESS)))
        assertFalse(pad().isDown(PadState.SELECT))
    }

    @Test fun theLastPlayerSlotGoesToTheFirstOfTwoSettlingControllers() {
        for (id in 10..12) bridge.onKeyEvent(key(controller(id = id), KeyEvent.KEYCODE_BUTTON_X))
        val first = controller(id = 13)
        bridge.controllerAdded()
        val second = controller(id = 14)
        bridge.controllerAdded()
        assertFalse(bridge.onKeyEvent(key(second, KeyEvent.KEYCODE_BUTTON_X)))
        assertNull(JoyConPadTest.RecordingWriter.pads[3])
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        assertFalse(bridge.onKeyEvent(key(second, KeyEvent.KEYCODE_BUTTON_X)))
        assertTrue(bridge.onKeyEvent(key(first, KeyEvent.KEYCODE_BUTTON_X)))
        assertEquals(first.id, PadBridge.controllerForSlot(3))
    }

    @Test fun theControllerThatGetsTheLastPlayerSlotDoesNotWaitForIt() {
        for (id in 10..12) bridge.onKeyEvent(key(controller(id = id), KeyEvent.KEYCODE_BUTTON_X))
        val first = controller(id = 13, product = 1)
        val node = touchpad(first)
        val second = controller(id = 14)
        bridge.controllerAdded()
        assertFalse(bridge.onKeyEvent(key(second, KeyEvent.KEYCODE_BUTTON_X)))
        assertTrue(bridge.onTouchpadButton(touchpadButton(node, MotionEvent.ACTION_BUTTON_PRESS)))
        assertTrue(bridge.onKeyEvent(key(first, KeyEvent.KEYCODE_BUTTON_X)))
        assertEquals(first.id, PadBridge.controllerForSlot(3))
        assertFalse(bridge.onKeyEvent(key(second, KeyEvent.KEYCODE_BUTTON_X)))
    }

    @Test fun stickMovementWaitsForAControllerToSettleButTheDpadDoesNot() {
        val pad = controller(id = 10)
        bridge.controllerAdded()
        motion(pad, MotionEvent.AXIS_X, 0.8f)
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.controllerForSlot(0))
        motion(pad, MotionEvent.AXIS_HAT_X, 1f)
        assertEquals(pad.id, PadBridge.controllerForSlot(0))
        val second = controller(id = 11)
        bridge.controllerAdded()
        motion(second, MotionEvent.AXIS_X, 0.8f)
        assertNull(JoyConPadTest.RecordingWriter.pads[1])
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        motion(second, MotionEvent.AXIS_X, 0.8f)
        assertEquals(second.id, PadBridge.controllerForSlot(1))
    }

    @Test fun aStickHeldWhileAControllerSettlesArrivesWithoutMovingAgain() {
        val held = controller(id = 10)
        bridge.controllerAdded()
        motion(held, MotionEvent.AXIS_X, 0.4f)
        motion(held, MotionEvent.AXIS_X, 0.8f)
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        assertEquals(held.id, PadBridge.controllerForSlot(0))
        assertEquals(0.8f, pad().leftX)
    }

    @Test fun aStickLetGoWhileAControllerSettlesStaysNeutral() {
        val pad = controller(id = 10)
        bridge.controllerAdded()
        motion(pad, MotionEvent.AXIS_X, 0.8f)
        motion(pad, MotionEvent.AXIS_X, 0f)
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        assertEquals(0f, pad().leftX)
    }

    @Test fun aPressOnASettlingControllerBringsItsHeldStick() {
        val pad = controller(id = 10)
        bridge.controllerAdded()
        motion(pad, MotionEvent.AXIS_X, 0.8f)
        assertTrue(bridge.onKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_X)))
        assertEquals(0.8f, pad().leftX)
        assertTrue(pad().isDown(PadState.X))
    }

    @Test fun theDpadOfASettlingControllerReplacesItsHeldStick() {
        val pad = controller(id = 10)
        bridge.controllerAdded()
        motion(pad, MotionEvent.AXIS_X, 0.8f)
        motion(pad, MotionEvent.AXIS_X to 0.3f, MotionEvent.AXIS_HAT_X to 1f)
        assertEquals(0.3f, pad().leftX)
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        assertEquals(0.3f, pad().leftX)
    }

    @Test fun aHeldStickLeavesWithItsController() {
        val gone = controller(id = 10)
        bridge.controllerAdded()
        motion(gone, MotionEvent.AXIS_X, 0.8f)
        bridge.onDeviceRemoved(gone.id)
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        assertEquals(0f, pad().leftX)
    }

    @Test fun inputFromAPlayerDoesNotSeatSettlingControllersEarly() {
        val player = controller(id = 10)
        bridge.onKeyEvent(key(player, KeyEvent.KEYCODE_BUTTON_X))
        for (id in 11..12) bridge.onKeyEvent(key(controller(id = id), KeyEvent.KEYCODE_BUTTON_X))
        for (id in 13..14) controller(id = id)
        bridge.controllerAdded()
        assertTrue(bridge.onKeyEvent(key(player, KeyEvent.KEYCODE_BUTTON_Y)))
        assertNull(JoyConPadTest.RecordingWriter.pads[3])
        advance(PadBridge.CONTROLLER_SETTLE_MS)
        assertNotNull(JoyConPadTest.RecordingWriter.pads[3])
    }

    @Test fun aPressDoesNotSeatOtherSettlingControllersWhileSlotsRemain() {
        controller(id = 10)
        val second = controller(id = 11)
        bridge.controllerAdded()
        assertTrue(bridge.onKeyEvent(key(second, KeyEvent.KEYCODE_BUTTON_X)))
        assertEquals(second.id, PadBridge.controllerForSlot(0))
        assertNull(JoyConPadTest.RecordingWriter.pads[1])
    }

    private fun touchpad(pad: InputDevice): InputDevice {
        val node = InputDeviceBuilder.newBuilder().setId(pad.id + 100).setName(pad.name + " Touchpad")
            .setVendorId(pad.vendorId).setProductId(pad.productId).setDescriptor("qam-touchpad-${pad.id}")
            .setExternal(true).setKeyboardType(InputDevice.KEYBOARD_TYPE_NONE)
            .setSources(InputDevice.SOURCE_TOUCHPAD).build()
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(InputManager::class.java)).addInputDevice(node)
        return node
    }

    private fun touchpadButton(device: InputDevice, action: Int): MotionEvent = MotionEvent.obtain(0L, 0L, action, 1,
        arrayOf(MotionEvent.PointerProperties().apply { id = 0 }), arrayOf(MotionEvent.PointerCoords()),
        0, 0, 1f, 1f, device.id, 0, InputDevice.SOURCE_TOUCHPAD, 0)

    private fun controller(id: Int = 10, product: Int = 0, name: String = "QAM pad $id", sources: Int = 0): InputDevice {
        val builder = InputDeviceBuilder.newBuilder().setId(id).setName(name)
            .setVendorId(if (product == 0) 0 else 0x057e).setProductId(product)
            .setDescriptor("qam-pad-$id").setExternal(true).setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
            .setSources(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK or sources)
        for (axis in listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_HAT_Y)) {
            builder.addMotionRange(axis, InputDevice.SOURCE_JOYSTICK, 0f, 1f, 0f, 0f, 0f)
        }
        return builder.build().also {
            shadowOf(RuntimeEnvironment.getApplication().getSystemService(InputManager::class.java)).addInputDevice(it)
            bridge.applyExternal({}, false)
        }
    }

    @Test fun homeGuidePrecedesEarlyPartnerInputAndDoesNotGenerateABareButton() {
        bridge.setHomeGuidePressed(true)
        assertTrue(pad().isDown(PadState.GUIDE))
        bridge.applyExternal({ it.press(PadState.X, true) }, true)
        assertFalse(pad().isDown(PadState.X))
        advance(80)
        assertTrue(pad().isDown(PadState.GUIDE))
        assertTrue(pad().isDown(PadState.X))
        bridge.applyExternal({ it.press(PadState.X, false) }, true)
        bridge.setHomeGuidePressed(false)
        advance(1000)
        assertFalse(pad().isDown(PadState.GUIDE))
        assertFalse(pad().isDown(PadState.X))
    }

    @Test fun homeGuideHoldsOnThePrimaryPlayerWithoutABuiltinPad() {
        PadBridge.setFirstSlot(1)
        try {
            bridge.setBuiltinPad(false)
            bridge.setHomeGuidePressed(true)
            assertTrue(requireNotNull(JoyConPadTest.RecordingWriter.pads[1]).isDown(PadState.GUIDE))
            bridge.setHomeGuidePressed(false)
            assertFalse(requireNotNull(JoyConPadTest.RecordingWriter.pads[1]).isDown(PadState.GUIDE))
        } finally {
            PadBridge.setFirstSlot(0)
        }
    }

    @Test fun homeGuideAndControllerGuideReleaseIndependentlyOnThePrimaryPlayer() {
        PadBridge.setFirstSlot(1)
        try {
            bridge.setBuiltinPad(false)
            val device = controller()
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_MODE))
            bridge.setHomeGuidePressed(true)
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.ACTION_UP))
            assertTrue(requireNotNull(JoyConPadTest.RecordingWriter.pads[1]).isDown(PadState.GUIDE))
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_MODE))
            bridge.setHomeGuidePressed(false)
            assertTrue(requireNotNull(JoyConPadTest.RecordingWriter.pads[1]).isDown(PadState.GUIDE))
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.ACTION_UP))
            assertFalse(requireNotNull(JoyConPadTest.RecordingWriter.pads[1]).isDown(PadState.GUIDE))
        } finally {
            PadBridge.setFirstSlot(0)
        }
    }

    @Test fun playerSlotHomeGuidePreservesRemappedInputAndTheEnableGate() {
        PadBridge.setFirstSlot(1)
        try {
            bridge.setBuiltinPad(false)
            routed(InputProfile.defaults(InputProfile.GAME)
                .withBinding(InputRole.PHYSICAL, InputControl.A, InputAction.Native(InputControl.B))
                .withBinding(InputRole.PHYSICAL, InputControl.LS, InputAction.Native(InputControl.RS)))
            val device = controller()
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_A))
            motion(device, MotionEvent.AXIS_X, .6f)
            bridge.setHomeGuidePressed(true)
            val held = requireNotNull(JoyConPadTest.RecordingWriter.pads[1])
            assertTrue(held.isDown(PadState.GUIDE))
            assertTrue(held.isDown(PadState.B))
            assertFalse(held.isDown(PadState.A))
            assertEquals(0f, held.leftX)
            assertEquals(.6f, held.rightX)
            bridge.setInputEnabled(false)
            val disabled = requireNotNull(JoyConPadTest.RecordingWriter.pads[1])
            assertTrue(disabled.isDown(PadState.GUIDE))
            assertFalse(disabled.isDown(PadState.A))
            assertFalse(disabled.isDown(PadState.B))
            assertEquals(0f, disabled.leftX)
            assertEquals(0f, disabled.rightX)
            bridge.cancelHomeGuide()
            assertFalse(requireNotNull(JoyConPadTest.RecordingWriter.pads[1]).isDown(PadState.GUIDE))
        } finally {
            PadBridge.setFirstSlot(0)
        }
    }

    @Test fun removingThePrimaryPlayerForgetsItsHomeGuide() {
        PadBridge.setFirstSlot(1)
        try {
            bridge.setBuiltinPad(false)
            val device = controller()
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_UP))
            bridge.setHomeGuidePressed(true)
            bridge.onDeviceRemoved(device.id)
            JoyConPadTest.RecordingWriter.pads.remove(1)
            bridge.cancelHomeGuide()
            bridge.setHomeGuidePressed(false)
            assertNull(JoyConPadTest.RecordingWriter.pads[1])
        } finally {
            PadBridge.setFirstSlot(0)
        }
    }

    @Test fun cancellingHomeGuideOnAPlayerSlotKeepsItsHeldControls() {
        PadBridge.setFirstSlot(1)
        try {
            bridge.setBuiltinPad(false)
            val device = controller()
            bridge.onKeyEvent(key(device, KeyEvent.KEYCODE_BUTTON_A))
            bridge.setHomeGuidePressed(true)
            bridge.cancelHomeGuide()
            val pad = requireNotNull(JoyConPadTest.RecordingWriter.pads[1])
            assertFalse(pad.isDown(PadState.GUIDE))
            assertTrue(pad.isDown(PadState.A))
        } finally {
            PadBridge.setFirstSlot(0)
        }
    }

    @Test fun cancellingHomeDiscardsQueuedPartnersAndReleasesGuideImmediately() {
        bridge.setHomeGuidePressed(true)
        bridge.applyExternal({ it.press(PadState.LB, true); it.leftY = -1f }, true)
        bridge.cancelHomeGuide()
        advance(1000)
        assertFalse(pad().isDown(PadState.GUIDE))
        assertFalse(pad().isDown(PadState.LB))
        assertEquals(0f, pad().leftY)
    }

    @Test fun homeAndTouchGuideHaveIndependentReleases() {
        bridge.setHomeGuidePressed(true)
        bridge.setSystemButtons(true, false)
        bridge.setHomeGuidePressed(false)
        advance(1000)
        assertTrue(pad().isDown(PadState.GUIDE))
        bridge.setSystemButtons(false, false)
        advance(1000)
        assertFalse(pad().isDown(PadState.GUIDE))
    }

    @Test fun releasingHomeStopsHeldAxesFromBecomingNavigation() {
        bridge.setHomeGuidePressed(true)
        bridge.applyExternal({ it.leftY = -1f }, true)
        advance(80)
        assertEquals(-1f, pad().leftY)
        bridge.setHomeGuidePressed(false)
        advance(1000)
        assertEquals(0f, pad().leftY)
        assertFalse(pad().isDown(PadState.GUIDE))
    }

    @Test fun ordinaryRoutedInputDoesNotWaitForTheChordQueue() {
        routed(InputProfile.defaults(InputProfile.GAME))
        bridge.applyExternal({ it.press(PadState.A, true); it.leftX = .6f }, true)
        assertTrue(pad().isDown(PadState.A))
        assertEquals(.6f, pad().leftX)
        bridge.applyExternal({ it.press(PadState.A, false); it.leftX = 0f }, true)
        assertFalse(pad().isDown(PadState.A))
        assertEquals(0f, pad().leftX)
    }

    @Test fun routedQamDuringAnActiveChordPublishesOtherInputImmediately() {
        ReflectionHelpers.setStaticField(FakeInputWriter::class.java, "padType", FakeInputWriter.PAD_TYPE_XBOX)
        routed(InputProfile.defaults(InputProfile.GAME)
            .withBinding(InputRole.PHYSICAL, InputControl.X, InputAction.Native(InputControl.QAM)))
        bridge.triggerQam()
        assertTrue(pad().isDown(PadState.GUIDE))
        bridge.applyExternal({ it.press(PadState.X, true); it.press(PadState.B, true); it.leftX = .6f }, true)
        assertTrue(pad().isDown(PadState.GUIDE))
        assertTrue(pad().isDown(PadState.B))
        assertEquals(.6f, pad().leftX)
        assertFalse(pad().isDown(PadState.QAM))
        bridge.applyExternal({ it.press(PadState.X, false); it.press(PadState.B, false); it.leftX = 0f }, true)
        assertFalse(pad().isDown(PadState.B))
        assertEquals(0f, pad().leftX)
        advanceTime()
        assertFalse(pad().isDown(PadState.GUIDE))
        assertFalse(pad().isDown(PadState.A))
    }

    @Test fun queuedChordsKeepRoutedAndTouchAxesInsteadOfRawPhysicalAxes() {
        routed(InputProfile.defaults(InputProfile.GAME)
            .withBinding(InputRole.PHYSICAL, InputControl.LS, InputAction.Native(InputControl.RS)))
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.leftY = -.8f }, true)
        val touch = Any()
        bridge.applyTouch(touch, InputRole.SECONDARY) { it.leftX = .5f }
        advance(20)
        bridge.applyExternal({ it.leftY = -.25f }, true)
        advance(60)
        assertEquals(.5f, pad().leftX)
        assertEquals(0f, pad().leftY)
        assertEquals(-.25f, pad().rightY)
    }

    @Test fun queuedChordsDoNotLeakDesktopAxesToSteam() {
        routed(InputProfile.defaults(InputProfile.DESKTOP))
        bridge.setHomeGuidePressed(true)
        bridge.applyExternal({ it.leftY = -1f; it.rightY = .8f }, true)
        advance(80)
        assertEquals(0f, pad().leftY)
        assertEquals(0f, pad().rightY)
    }

    @Test fun disablingRoutingDiscardsQueuedNativeButtons() {
        routed(InputProfile.defaults(InputProfile.GAME))
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.press(PadState.A, true) }, true)
        advance(20)
        bridge.setInputEnabled(false)
        advance(60)
        assertFalse(pad().isDown(PadState.A))
        bridge.setInputEnabled(true)
        assertFalse(pad().isDown(PadState.A))
    }

    @Test fun changingProfileDiscardsQueuedNativeButtons() {
        routed(InputProfile.defaults(InputProfile.GAME))
        bridge.setHomeGuidePressed(true)
        bridge.applyExternal({ it.press(PadState.A, true) }, true)
        advance(20)
        bridge.setInputProfile(InputProfile.defaults(InputProfile.DESKTOP))
        advance(60)
        assertFalse(pad().isDown(PadState.A))
    }

    @Test fun cancellingHomeKeepsHeldInputBlockedUntilNeutral() {
        routed(InputProfile.defaults(InputProfile.GAME))
        bridge.setHomeGuidePressed(true)
        bridge.applyExternal({ it.leftY = -1f }, true)
        bridge.cancelHomeGuide()
        bridge.applyExternal({ it.leftY = -.9f }, true)
        assertEquals(0f, pad().leftY)
        bridge.applyExternal({ it.leftY = 0f }, true)
        bridge.applyExternal({ it.leftY = -.9f }, true)
        assertEquals(-.9f, pad().leftY)
    }

    @Test fun cancellingBackKeepsHeldInputBlockedUntilNeutral() {
        routed(InputProfile.defaults(InputProfile.GAME))
        bridge.setBackQamPressed(true)
        bridge.applyExternal({ it.leftY = -1f }, true)
        bridge.cancelBackQam()
        bridge.applyExternal({ it.leftY = -.9f }, true)
        assertEquals(0f, pad().leftY)
        bridge.applyExternal({ it.leftY = 0f }, true)
        bridge.applyExternal({ it.leftY = -.9f }, true)
        assertEquals(-.9f, pad().leftY)
    }

    private fun routed(profile: InputProfile) {
        bridge.setInputRouter(InputRouter(object : InputOutput {
            override fun key(code: Int, down: Boolean) {}
            override fun button(code: Int, down: Boolean) {}
            override fun pointer(dx: Float, dy: Float) {}
            override fun scroll(steps: Int) {}
            override fun command(command: InputCommand) {}
            override fun requestMotion() {}
        }))
        bridge.setInputProfile(profile)
    }

    @Test fun zeroDeadZoneDriftDoesNotKeepAxesBlockedAfterBackRelease() {
        val device = controller()
        bridge.setStickDeadZone(0)
        motion(device, MotionEvent.AXIS_X, 0.01f)
        bridge.setBackQamPressed(true)
        advanceTime()
        bridge.setBackQamPressed(false)
        advanceTime()
        motion(device, MotionEvent.AXIS_X, 0.5f)
        assertEquals(0.5f, pad().leftX)
    }

    @Test fun circularDiagonalDriftDoesNotKeepAxesBlockedAfterBackRelease() {
        val device = controller()
        motion(device, MotionEvent.AXIS_X to 0.09f, MotionEvent.AXIS_Y to 0.09f)
        bridge.setBackQamPressed(true)
        advanceTime()
        bridge.setBackQamPressed(false)
        advanceTime()
        motion(device, MotionEvent.AXIS_X, 0.5f)
        assertEquals(0.5f, pad().leftX)
    }

    @Test fun changingPreferenceDoesNotBypassARequiredPhysicalNeutralReturn() {
        val device = controller()
        bridge.setStickDeadZone(25)
        motion(device, MotionEvent.AXIS_X, 0.2f)
        bridge.setBackQamPressed(true)
        advanceTime()
        bridge.setBackQamPressed(false)
        advanceTime()
        bridge.setStickDeadZone(0)
        assertEquals(0f, pad().leftX)
        motion(device, MotionEvent.AXIS_X, 0.05f)
        motion(device, MotionEvent.AXIS_X, 0.5f)
        assertEquals(0.5f, pad().leftX)
    }

    @Test fun smallVirtualStickInputStillRequiresItsOriginalNeutralRelease() {
        bridge.applyExternal({ it.leftX = 0.01f }, true)
        bridge.setBackQamPressed(true)
        advanceTime()
        bridge.setBackQamPressed(false)
        advanceTime()
        bridge.applyExternal({ it.leftX = 0.5f }, true)
        assertEquals(0f, pad().leftX)
        bridge.applyExternal({ it.leftX = 0f }, true)
        bridge.applyExternal({ it.leftX = 0.5f }, true)
        assertEquals(0.5f, pad().leftX)
    }

    @Test fun smallTriggerInputStillRequiresItsOriginalNeutralRelease() {
        bridge.applyExternal({ it.leftTrigger = 0.01f }, true)
        bridge.setBackQamPressed(true)
        advanceTime()
        bridge.setBackQamPressed(false)
        advanceTime()
        bridge.applyExternal({ it.leftTrigger = 0.5f }, true)
        assertEquals(0f, pad().leftTrigger)
        bridge.applyExternal({ it.leftTrigger = 0f }, true)
        bridge.applyExternal({ it.leftTrigger = 0.5f }, true)
        assertEquals(0.5f, pad().leftTrigger)
    }

    private fun key(device: InputDevice, code: Int, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0, scan: Int = 0) =
        KeyEvent(0L, 0L, action, code, repeat, 0, device.id, scan, 0, InputDevice.SOURCE_GAMEPAD)

    private fun motion(device: InputDevice, axis: Int, value: Float) = motion(device, axis to value)

    private fun motion(device: InputDevice, vararg values: Pair<Int, Float>) {
        val event = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_MOVE, 1,
            arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
            arrayOf(MotionEvent.PointerCoords().apply { for ((axis, value) in values) setAxisValue(axis, value) }),
            0, 0, 1f, 1f, device.id, 0, InputDevice.SOURCE_JOYSTICK, 0)
        try { assertTrue(bridge.onMotionEvent(event)) } finally { event.recycle() }
    }

    private fun pad() = requireNotNull(JoyConPadTest.RecordingWriter.pads[0])

    private fun advanceTime() {
        val handler = ReflectionHelpers.getStaticField<Handler>(PadBridge::class.java, "chordHandler")
        shadowOf(handler.looper).idleFor(Duration.ofSeconds(2))
        advance(2000)
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
}
