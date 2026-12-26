package com.droiddeck.launcher.input

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.shadows.ShadowBuild

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, instrumentedPackages = ["com.droiddeck.launcher.input.FakeInputWriter"],
    shadows = [PadBridgeRoutingTest.RegisteredKeyEvent::class, PadBridgeRoutingTest.RegisteredMotionEvent::class,
        JoyConPadTest.RecordingWriter::class])
class JoyConPadTest {
    private lateinit var dir: File
    private lateinit var bridge: PadBridge
    private lateinit var left: InputDevice
    private lateinit var right: InputDevice

    @Before fun setUp() {
        RecordingWriter.pads.clear()
        RecordingWriter.grips = 0
        dir = Files.createTempDirectory("joycon-pad").toFile()
        bridge = PadBridge(dir)
        left = joyCon(LEFT_PRODUCT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        right = joyCon(RIGHT_PRODUCT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
    }

    @After fun tearDown() {
        bridge.stop()
        dir.deleteRecursively()
    }

    @Test fun twoJoyConsBecomeOnePlayerWithBothSticks() {
        pair()
        assertEquals(left.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
        assertTrue(press(left, KeyEvent.KEYCODE_UNKNOWN, 0x220))
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_X, BTN_NORTH))
        assertTrue(pad(0).up)
        assertTrue(pad(0).isDown(PadState.Y))
        assertTrue(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 0.75f, MotionEvent.AXIS_Y to -0.5f)))
        assertTrue(bridge.onMotionEvent(motion(right, MotionEvent.AXIS_RX to -0.6f, MotionEvent.AXIS_X to 0f)))
        assertEquals(0.75f, pad(0).leftX)
        assertEquals(-0.5f, pad(0).leftY)
        assertEquals(-0.6f, pad(0).rightX)
        assertNull("a second player appeared", RecordingWriter.pads[1])
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(1, JoyCon.LEFT))
    }

    @Test fun railButtonsAreShouldersOnlyForALoneJoyCon() {
        assertTrue(press(left, KeyEvent.KEYCODE_BUTTON_R1, BTN_TR))
        assertTrue(pad(0).isDown(PadState.RB))
        tap(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertFalse("a rail button held while pairing stayed down", pad(0).isDown(PadState.RB))
        assertTrue(bridge.onKeyEvent(JoyCon.normalize(key(left, KeyEvent.KEYCODE_BUTTON_R1, BTN_TR, KeyEvent.ACTION_UP))))
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_R1, BTN_TR))
        assertTrue(press(left, KeyEvent.KEYCODE_BUTTON_R1, BTN_TR))
        assertTrue(bridge.onKeyEvent(JoyCon.normalize(key(left, KeyEvent.KEYCODE_BUTTON_R1, BTN_TR, KeyEvent.ACTION_UP))))
        assertTrue("the left rail released the right shoulder", pad(0).isDown(PadState.RB))
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_L1, BTN_TL))
        assertFalse(pad(0).isDown(PadState.LB))
    }

    @Test fun captureOnTheFirstPlayerIsTheLeftGripUntilPairingReleasesIt() {
        assertTrue(press(left, KeyEvent.KEYCODE_BUTTON_Z, BTN_Z))
        assertEquals(DeckControls.L4, RecordingWriter.grips and DeckControls.L4)
        tap(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertEquals(0, RecordingWriter.grips)
    }

    @Test fun novaControllerUsesCForTheLeftPaddleAndZForTheRight() {
        ShadowBuild.setModel("Retroid Pocket Nova")
        for (product in listOf(0x3001, 0x3002)) {
            val pad = controller(0x2022, product)
            assertPaddles(pad, KeyEvent.KEYCODE_BUTTON_C, KeyEvent.KEYCODE_BUTTON_Z)
            bridge.onDeviceRemoved(pad.id)
        }
    }

    @Test fun theSameControllerIdsKeepTheDefaultPaddlesOnOtherHandhelds() {
        for (product in listOf(0x3001, 0x3002)) {
            val pad = controller(0x2022, product)
            for (model in listOf("Retroid Pocket 6", "Retroid Pocket 5", "AYN Thor")) {
                ShadowBuild.setModel(model)
                assertPaddles(pad, KeyEvent.KEYCODE_BUTTON_Z, KeyEvent.KEYCODE_BUTTON_C)
            }
            bridge.onDeviceRemoved(pad.id)
        }
    }

    @Test fun otherControllerIdsKeepTheDefaultPaddlesOnANova() {
        ShadowBuild.setModel("Retroid Pocket Nova")
        for (pad in listOf(controller(0x045e, 0x0b13), controller(0x2022, 0x3003), controller(0x2020, 0x3001))) {
            assertPaddles(pad, KeyEvent.KEYCODE_BUTTON_Z, KeyEvent.KEYCODE_BUTTON_C)
            bridge.onDeviceRemoved(pad.id)
        }
    }

    @Test fun odin3ControllerUsesCForTheLeftPaddleAndZForTheRight() {
        ShadowBuild.setModel("Odin3")
        for (product in listOf(0x0111, 0x0112)) {
            val pad = controller(0x2020, product)
            assertPaddles(pad, KeyEvent.KEYCODE_BUTTON_C, KeyEvent.KEYCODE_BUTTON_Z)
            bridge.onDeviceRemoved(pad.id)
        }
    }

    @Test fun odin3ControllerIdsKeepTheDefaultPaddlesOnOtherHandhelds() {
        for (product in listOf(0x0111, 0x0112)) {
            val pad = controller(0x2020, product)
            for (model in listOf("AYN Thor", "Odin2 Portal", "Odin3 Portal", "Retroid Pocket 6")) {
                ShadowBuild.setModel(model)
                assertPaddles(pad, KeyEvent.KEYCODE_BUTTON_Z, KeyEvent.KEYCODE_BUTTON_C)
            }
            bridge.onDeviceRemoved(pad.id)
        }
    }

    @Test fun otherControllerIdsKeepTheDefaultPaddlesOnAnOdin3() {
        ShadowBuild.setModel("Odin3")
        for (pad in listOf(controller(0x045e, 0x0b13), controller(0x2020, 0x0113), controller(0x2022, 0x3001))) {
            assertPaddles(pad, KeyEvent.KEYCODE_BUTTON_Z, KeyEvent.KEYCODE_BUTTON_C)
            bridge.onDeviceRemoved(pad.id)
        }
    }

    @Test fun whenOneJoyConLeavesTheOtherKeepsThePlayer() {
        pair()
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        bridge.onDeviceRemoved(left.id)
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
        assertFalse("a held button survived the split", pad(0).isDown(PadState.A))
        assertEquals(right.id, PadBridge.controllerForSlot(0))
        tap(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertNull(RecordingWriter.pads[1])
        val another = joyCon(LEFT_PRODUCT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        tap(another, KeyEvent.KEYCODE_UNKNOWN, 0x221)
        assertEquals(another.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
        bridge.onDeviceRemoved(right.id)
        assertEquals(another.id, PadBridge.controllerForSlot(0))
        tap(another, KeyEvent.KEYCODE_UNKNOWN, 0x221)
        assertNull(RecordingWriter.pads[1])
    }

    @Test fun thePlayerOnePadVanishesWithItsControllerWhenTheBuiltInPadIsOff() {
        RecordingWriter.releases = 0
        bridge.setBuiltinPad(false)
        val first = controller(0x045e, 0x0b13)
        tap(first, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        bridge.onDeviceRemoved(first.id)
        assertEquals(1, RecordingWriter.releases)
    }

    @Test fun thePlayerOnePadStaysWhenTheBuiltInPadIsOn() {
        RecordingWriter.releases = 0
        val first = controller(0x045e, 0x0b13)
        tap(first, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        bridge.onDeviceRemoved(first.id)
        assertEquals(0, RecordingWriter.releases)
    }

    @Test fun aSecondPlayerCanBeAJoyConPair() {
        val xbox = InputDeviceBuilder.newBuilder().setId(90).setName("pad").setDescriptor("pad-90").setExternal(true)
            .setVendorId(0x045e).setProductId(0x0b13).setSources(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)).build()
        register(xbox)
        tap(xbox, KeyEvent.KEYCODE_BUTTON_A, 0x130)
        pair()
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_B, 0x131))
        assertTrue(pad(1).isDown(PadState.B))
        assertNull(RecordingWriter.pads[2])
    }

    @Test fun aControllerThatDisconnectsWhileItsKeyIsHandledIsIgnored() {
        for (lookups in 0..4) {
            val event = key(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
            PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = lookups
            try {
                val handled = bridge.onKeyEvent(event)
                if (lookups == 0) assertFalse(handled)
                if (lookups >= 2) assertTrue(handled)
            } finally { PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = -1 }
        }
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
    }

    @Test fun aControllerThatDisconnectsAfterTheFirstLookupStillDeliversItsEvents() {
        val device = controller(0x045e, 0x0b13, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val down = key(device, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        val up = key(device, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH, KeyEvent.ACTION_UP)
        val move = motion(device, MotionEvent.AXIS_X to 0.5f, MotionEvent.AXIS_Y to -0.25f)
        try {
            PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = 1
            assertTrue(bridge.onKeyEvent(down))
            assertEquals(0, PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft)
            assertTrue(pad(0).isDown(PadState.A))
            PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = 1
            assertTrue(bridge.onKeyEvent(up))
            assertFalse(pad(0).isDown(PadState.A))
            PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft = 1
            assertTrue(bridge.onMotionEvent(move))
            assertEquals(0, PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft)
            assertEquals(0.5f, pad(0).leftX)
            assertEquals(-0.25f, pad(0).leftY)
        } finally {
            PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = -1
            PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft = -1
        }
    }

    @Test fun nonControllerInputStaysUnhandledWithOneLookup() {
        val keyboard = InputDeviceBuilder.newBuilder().setId(nextId++).setName("Keyboard").setDescriptor("keyboard")
            .setExternal(true).setSources(InputDevice.SOURCE_KEYBOARD)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_ALPHABETIC)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)).build().also(::register)
        val typed = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, 0, keyboard.id, 30, 0, InputDevice.SOURCE_KEYBOARD)
        val touch = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_MOVE, 1, arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
            arrayOf(MotionEvent.PointerCoords().apply { x = 10f; y = 20f }), 0, 0, 1f, 1f, keyboard.id, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = 1
            assertFalse(bridge.onKeyEvent(typed))
            PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft = 1
            assertFalse(bridge.onMotionEvent(touch))
        } finally {
            PadBridgeRoutingTest.RegisteredKeyEvent.lookupsLeft = -1
            PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft = -1
        }
        assertNull(RecordingWriter.pads[0])
    }

    @Test fun wiredMotionKeepsItsAxesWhenDeviceDisappears() {
        val device = controller(0x20d6, 0x2063, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ)
        val event = motion(device, MotionEvent.AXIS_RX to 0.75f, MotionEvent.AXIS_RY to -0.5f,
            MotionEvent.AXIS_Z to -1f, MotionEvent.AXIS_RZ to 1f)
        PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft = 2
        try { assertTrue(bridge.onMotionEvent(event)) } finally { PadBridgeRoutingTest.RegisteredMotionEvent.lookupsLeft = -1 }
        assertEquals(0.75f, pad(0).rightX)
        assertEquals(-0.5f, pad(0).rightY)
        assertEquals(0f, pad(0).leftTrigger)
        assertEquals(1f, pad(0).rightTrigger)
    }

    @Test fun switchProRemapsOnlyTheSelectedPhysicalPadInSlotZero() {
        val odin = controller(0x2020, 0x0111)
        val other = controller(0x045e, 0x0b13)
        bridge.setSwitchProInputDevice(PhysicalInputKey.identity(odin))
        assertTrue(bridge.usesSwitchProButtons(odin))
        assertTrue(press(odin, KeyEvent.KEYCODE_BUTTON_A, 304))
        assertTrue(pad(0).isDown(PadState.B))
        assertFalse(pad(0).isDown(PadState.A))
        bridge.applyTouch { it.press(PadState.A, true) }
        assertTrue(pad(0).isDown(PadState.A))
        assertTrue(press(other, KeyEvent.KEYCODE_BUTTON_X, 307))
        assertTrue(pad(1).isDown(PadState.X))
        bridge.setSwitchProInputDevice(PhysicalInputKey.identity(other))
        assertTrue(bridge.onKeyEvent(key(odin, KeyEvent.KEYCODE_BUTTON_A, 304, KeyEvent.ACTION_UP)))
        assertFalse(pad(0).isDown(PadState.B))
        assertTrue(pad(0).isDown(PadState.A))
        bridge.onDeviceRemoved(odin.id)
        assertFalse(bridge.usesSwitchProButtons(other))
        assertTrue(press(other, KeyEvent.KEYCODE_BUTTON_Y, 308))
        assertTrue(pad(1).isDown(PadState.Y))
    }

    @Test fun switchProCaptureFollowsTheHeldLayoutUntilTheLastFaceButtonIsReleased() {
        val odin = controller(0x2020, 0x0111)
        val device = PhysicalInputKey.identity(odin)
        bridge.setSwitchProInputDevice(device)
        assertTrue(press(odin, KeyEvent.KEYCODE_BUTTON_X, 307))
        bridge.setSwitchProInputDevice("")
        assertTrue(bridge.usesSwitchProButtons(odin))
        assertTrue(press(odin, KeyEvent.KEYCODE_BUTTON_A, 304))
        assertTrue(pad(0).isDown(PadState.B))
        assertTrue(bridge.onKeyEvent(key(odin, KeyEvent.KEYCODE_BUTTON_X, 307, KeyEvent.ACTION_UP)))
        assertTrue(bridge.usesSwitchProButtons(odin))
        assertTrue(bridge.onKeyEvent(key(odin, KeyEvent.KEYCODE_BUTTON_A, 304, KeyEvent.ACTION_UP)))
        assertFalse(bridge.usesSwitchProButtons(odin))

        assertTrue(press(odin, KeyEvent.KEYCODE_BUTTON_X, 307))
        bridge.setSwitchProInputDevice(device)
        assertFalse(bridge.usesSwitchProButtons(odin))
        assertTrue(bridge.onKeyEvent(key(odin, KeyEvent.KEYCODE_BUTTON_X, 307, KeyEvent.ACTION_UP)))
        assertTrue(bridge.usesSwitchProButtons(odin))
    }

    @Test fun joyConsHeldForVrAreLeftAlone() {
        bridge.setExcluded { it == left.id }
        assertFalse(bridge.onKeyEvent(key(left, KeyEvent.KEYCODE_BUTTON_L1, BTN_TL)))
        assertFalse(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 1f)))
        bridge.syncConnectedControllers()
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        tap(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertEquals(right.id, PadBridge.controllerForSlot(0))
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
        bridge.setExcluded { false }
        bridge.syncConnectedControllers()
        assertEquals(left.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
    }

    @Test fun aNewControllerBecomesAPlayerOnlyOnceNoOtherReplacedIt() {
        val main = shadowOf(android.os.Looper.getMainLooper())
        bridge.controllerAdded()
        main.idleFor(java.time.Duration.ofMillis(PadBridge.CONTROLLER_SETTLE_MS - 1))
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        bridge.controllerAdded()
        main.idleFor(java.time.Duration.ofMillis(PadBridge.CONTROLLER_SETTLE_MS - 1))
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        main.idleFor(java.time.Duration.ofMillis(1))
        assertEquals(left.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
    }

    @Test fun aPressOnANewControllerDoesNotWait() {
        bridge.controllerAdded()
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        assertEquals(right.id, PadBridge.controllerForSlot(0))
    }

    @Test fun aButtonHeldWhileJoyConsSettleStaysDown() {
        bridge.controllerAdded()
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        settle()
        assertEquals(left.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
        assertTrue(pad(0).isDown(PadState.A))
    }

    @Test fun bothSticksHeldWhileJoyConsSettleArrive() {
        bridge.controllerAdded()
        assertTrue(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 0.75f)))
        assertTrue(bridge.onMotionEvent(motion(right, MotionEvent.AXIS_RX to 0.5f)))
        settle()
        assertEquals(0.75f, pad(0).leftX)
        assertEquals(0.5f, pad(0).rightX)
    }

    @Test fun aPressOnOneSettlingJoyConBringsBothHeldSticks() {
        bridge.controllerAdded()
        assertTrue(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 0.75f)))
        assertTrue(bridge.onMotionEvent(motion(right, MotionEvent.AXIS_RX to 0.5f)))
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        assertEquals(0.75f, pad(0).leftX)
        assertEquals(0.5f, pad(0).rightX)
        assertTrue(pad(0).isDown(PadState.A))
    }

    @Test fun aLoneJoyConKeepsItsHeldButtonWhenAPartnerSettles() {
        tap(left, KeyEvent.KEYCODE_BUTTON_L1, BTN_TL)
        bridge.controllerAdded()
        assertTrue(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 0.75f)))
        assertTrue(press(left, KeyEvent.KEYCODE_UNKNOWN, 0x220))
        settle()
        assertEquals(right.id, PadBridge.joyConForSlot(0, JoyCon.RIGHT))
        assertTrue(pad(0).up)
        assertEquals(0.75f, pad(0).leftX)
    }

    @Test fun noControllerBecomesAPlayerWhilePaused() {
        bridge.controllerAdded()
        bridge.pauseDiscovery()
        settle()
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertTrue(bridge.resumeDiscovery())
        assertNull(RecordingWriter.pads[0])
        settle()
        assertEquals(left.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertFalse(bridge.resumeDiscovery())
    }

    @Test fun aStickHeldBeforeAPauseDoesNotReturnAfterIt() {
        bridge.controllerAdded()
        assertTrue(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 0.75f)))
        bridge.pauseDiscovery()
        assertTrue(bridge.resumeDiscovery())
        settle()
        assertEquals(left.id, PadBridge.joyConForSlot(0, JoyCon.LEFT))
        assertEquals(0f, pad(0).leftX)
    }

    @Test fun aHeldStickOfASettlingControllerLeavesReinjectedInputWithTheActiveOne() {
        val playing = controller(0x045e, 0x0b13)
        tap(playing, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertTrue(bridge.onMotionEvent(reinjected(MotionEvent.AXIS_X to 0.5f)))
        val slot = (0 until 4).first { PadBridge.controllerForSlot(it) == playing.id }
        val added = controller(0x045e, 0x0b13)
        bridge.controllerAdded()
        assertTrue(bridge.onMotionEvent(motion(added, MotionEvent.AXIS_X to 0.75f)))
        settle()
        val addedSlot = (0 until 4).first { PadBridge.controllerForSlot(it) == added.id }
        assertEquals(0.75f, pad(addedSlot).leftX)
        assertEquals(0.5f, pad(slot).leftX)
        assertTrue(bridge.onMotionEvent(reinjected(MotionEvent.AXIS_X to 0.25f)))
        assertEquals(0.25f, pad(slot).leftX)
        assertEquals(0.75f, pad(addedSlot).leftX)
    }

    @Test fun aSettlingJoyConPairSharesTheLastPlayerSlot() {
        repeat(3) { tap(controller(0x045e, 0x0b13), KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH) }
        bridge.controllerAdded()
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        assertEquals(left.id, PadBridge.joyConForSlot(3, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(3, JoyCon.RIGHT))
        settle()
        assertTrue(pad(3).isDown(PadState.A))
    }

    @Test fun aSettlingJoyConPairDoesNotTakeTheLastSlotFromAnEarlierController() {
        repeat(3) { tap(controller(0x045e, 0x0b13), KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH) }
        bridge.setExcluded { it == left.id || it == right.id }
        val first = controller(0x045e, 0x0b13)
        joyCon(LEFT_PRODUCT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val laterRight = joyCon(RIGHT_PRODUCT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        bridge.controllerAdded()
        assertFalse(press(laterRight, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        settle()
        assertTrue(press(first, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        assertEquals(first.id, PadBridge.controllerForSlot(3))
        assertFalse(press(laterRight, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
    }

    @Test fun aSettlingJoyConPairLeavesTheOtherFreeSlotToTheNextController() {
        repeat(2) { tap(controller(0x045e, 0x0b13), KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH) }
        val next = controller(0x045e, 0x0b13)
        val last = controller(0x045e, 0x0b13)
        bridge.controllerAdded()
        assertFalse(press(last, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        assertTrue(press(next, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        settle()
        assertEquals(left.id, PadBridge.joyConForSlot(3, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(3, JoyCon.RIGHT))
        assertTrue(pad(2).isDown(PadState.A))
    }

    @Test fun inputFromACompletePairDoesNotSeatAThirdJoyConEarly() {
        pair()
        joyCon(LEFT_PRODUCT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        bridge.controllerAdded()
        assertTrue(press(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH))
        assertNull(RecordingWriter.pads[1])
        settle()
        assertNotNull(RecordingWriter.pads[1])
        assertTrue(pad(0).isDown(PadState.A))
    }

    private fun settle() =
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(PadBridge.CONTROLLER_SETTLE_MS))

    @Test fun reinjectedMotionMovingToTheOtherJoyConReleasesOnlyTheFirstStick() {
        pair()
        tap(left, KeyEvent.KEYCODE_UNKNOWN, 0x220)
        assertTrue(bridge.onMotionEvent(reinjected(MotionEvent.AXIS_X to 0.75f)))
        assertEquals(0.75f, pad(0).leftX)
        tap(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertTrue(bridge.onMotionEvent(reinjected(MotionEvent.AXIS_RX to -0.6f)))
        assertEquals(0f, pad(0).leftX)
        assertEquals(-0.6f, pad(0).rightX)
    }

    @Test fun releasingAReinjectedJoyConKeepsItsPartnersOwnMotion() {
        pair()
        assertTrue(bridge.onMotionEvent(motion(left, MotionEvent.AXIS_X to 0.6f)))
        tap(right, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertTrue(bridge.onMotionEvent(reinjected(MotionEvent.AXIS_RX to -0.5f)))
        assertEquals(-0.5f, pad(0).rightX)
        val other = controller(0x045e, 0x0b13, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        tap(other, KeyEvent.KEYCODE_BUTTON_A, BTN_SOUTH)
        assertTrue(bridge.onMotionEvent(reinjected(MotionEvent.AXIS_X to 0f)))
        assertEquals(0.6f, pad(0).leftX)
        assertEquals(0f, pad(0).rightX)
    }

    private fun pair() {
        tap(left, KeyEvent.KEYCODE_BUTTON_L1, BTN_TL)
        tap(right, KeyEvent.KEYCODE_BUTTON_R1, BTN_TR)
    }

    private fun pad(slot: Int): PadState = RecordingWriter.pads[slot] ?: PadState()

    private fun assertPaddles(device: InputDevice, leftCode: Int, rightCode: Int) {
        assertTrue(bridge.onKeyEvent(key(device, leftCode, 0)))
        assertEquals(DeckControls.L4, RecordingWriter.grips)
        assertTrue(bridge.onKeyEvent(key(device, rightCode, 0)))
        assertEquals(DeckControls.L4 or DeckControls.R4, RecordingWriter.grips)
        assertTrue(bridge.onKeyEvent(key(device, leftCode, 0, KeyEvent.ACTION_UP)))
        assertEquals(DeckControls.R4, RecordingWriter.grips)
        assertTrue(bridge.onKeyEvent(key(device, rightCode, 0, KeyEvent.ACTION_UP)))
        assertEquals(0, RecordingWriter.grips)
    }

    private fun press(device: InputDevice, code: Int, scanCode: Int): Boolean =
        bridge.onKeyEvent(JoyCon.normalize(key(device, code, scanCode)))

    private fun tap(device: InputDevice, code: Int, scanCode: Int) {
        assertTrue(press(device, code, scanCode))
        assertTrue(bridge.onKeyEvent(JoyCon.normalize(key(device, code, scanCode, KeyEvent.ACTION_UP))))
    }

    private fun key(device: InputDevice, code: Int, scanCode: Int, action: Int = KeyEvent.ACTION_DOWN): KeyEvent {
        val event = KeyEvent(0L, 0L, action, code, 0, 0, device.id, scanCode, 0, InputDevice.SOURCE_GAMEPAD)
        assertSame(device, event.device)
        return event
    }

    private fun motion(device: InputDevice, vararg values: Pair<Int, Float>): MotionEvent {
        val coords = MotionEvent.PointerCoords().apply { for ((axis, value) in values) setAxisValue(axis, value) }
        return MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_MOVE, 1, arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
            arrayOf(coords), 0, 0, 1f, 1f, device.id, 0, InputDevice.SOURCE_JOYSTICK, 0)
    }

    private fun reinjected(vararg values: Pair<Int, Float>): MotionEvent {
        val coords = MotionEvent.PointerCoords().apply { for ((axis, value) in values) setAxisValue(axis, value) }
        return MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_MOVE, 1, arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
            arrayOf(coords), 0, 0, 1f, 1f, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, InputDevice.SOURCE_JOYSTICK, 0)
    }

    private var nextId = 60

    private fun joyCon(product: Int, vararg axes: Int): InputDevice = controller(NINTENDO, product, *axes)

    private fun controller(vendor: Int, product: Int, vararg axes: Int): InputDevice {
        val id = nextId++
        val builder = InputDeviceBuilder.newBuilder().setId(id).setName("Joy-Con $id").setDescriptor("joycon-$id")
            .setExternal(true).setVendorId(vendor).setProductId(product)
            .setSources(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_KEYBOARD)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD))
        for (axis in axes) builder.addMotionRange(axis, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f)
        return builder.build().also(::register)
    }

    private fun register(device: InputDevice) {
        val manager = RuntimeEnvironment.getApplication().getSystemService(InputManager::class.java)
        shadowOf(manager).addInputDevice(device)
        assertSame(device, InputDevice.getDevice(device.id))
    }

    private companion object {
        const val NINTENDO = 0x057e
        const val LEFT_PRODUCT = 0x2006
        const val RIGHT_PRODUCT = 0x2007
        const val BTN_SOUTH = 0x130
        const val BTN_NORTH = 0x133
        const val BTN_Z = 0x135
        const val BTN_TL = 0x136
        const val BTN_TR = 0x137
    }

    @Implements(FakeInputWriter::class)
    class RecordingWriter {
        private var slot = 0

        @Implementation fun __constructor__(fakeInputPath: String, slot: Int) { this.slot = slot }
        @Implementation fun open(): Boolean = true
        @Implementation fun close() = Unit
        @Implementation fun destroy() = Unit
        @Implementation fun release() { releases++ }
        @Implementation fun writePad(state: PadState) {
            pads[slot] = PadState().apply { copyFrom(state) }
            padWrites++
        }

        companion object {
            val pads = HashMap<Int, PadState>()
            var padWrites = 0
            var releases = 0
            var deckWrites = 0
            var grips = 0
            var deckPads = ShortArray(4)

            @JvmStatic @Implementation fun __staticInitializer__() = Unit

            @JvmStatic @Implementation
            fun writeDeckControls(slot: Int, controls: Int, pads: ShortArray, pressure: ShortArray) {
                grips = controls
                deckPads = pads.copyOf()
                deckWrites++
            }
        }
    }
}
