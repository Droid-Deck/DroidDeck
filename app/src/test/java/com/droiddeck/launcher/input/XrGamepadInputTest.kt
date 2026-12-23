package com.droiddeck.launcher.input

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import com.droiddeck.launcher.AndroidXrActivity
import com.droiddeck.launcher.glasses.Quaternion
import com.droiddeck.launcher.xr.AuraXrSettings
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, instrumentedPackages = ["com.droiddeck.launcher.input.FakeInputWriter"],
    shadows = [PadBridgeRoutingTest.RegisteredKeyEvent::class, PadBridgeRoutingTest.RegisteredMotionEvent::class,
        JoyConPadTest.RecordingWriter::class])
class XrGamepadInputTest {
    private val dir = Files.createTempDirectory("xr-pad").toFile()
    private lateinit var bridge: PadBridge
    private lateinit var input: XrGamepadInput
    private lateinit var device: InputDevice
    private var now = 1_000_000_000L
    private val orientation = FakeMotion()

    @Before fun setup() {
        hardware("XREAL", "Android XR Puck", "axrpuck")
        JoyConPadTest.RecordingWriter.pads.clear()
        val app = RuntimeEnvironment.getApplication()
        AuraXrSettings.setJoyCon6Dof(app, false)
        AuraXrSettings.setCameraGuidedCalibration(app, false)
        val manager = app.getSystemService(InputManager::class.java)
        device = InputDeviceBuilder.newBuilder().setId(91).setName("Xbox").setDescriptor("xr-xbox")
            .setExternal(true).setVendorId(0x045e).setProductId(0x0b13)
            .setSources(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD))
            .addMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f)
            .addMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f)
            .addMotionRange(MotionEvent.AXIS_LTRIGGER, InputDevice.SOURCE_JOYSTICK, 0f, 1f, 0f, 0f, 0f)
            .addMotionRange(MotionEvent.AXIS_RTRIGGER, InputDevice.SOURCE_JOYSTICK, 0f, 1f, 0f, 0f, 0f)
            .addMotionRange(MotionEvent.AXIS_HAT_X, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f)
            .addMotionRange(MotionEvent.AXIS_HAT_Y, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f).build()
        shadowOf(manager).addInputDevice(device)
        bridge = PadBridge(dir)
        input = XrGamepadInput(app, { now }, orientation) { bridge }
        input.resume()
        input.focus(true)
    }

    @After fun cleanup() { input.close(); bridge.stop(); dir.deleteRecursively() }

    private fun key(code: Int, action: Int = KeyEvent.ACTION_DOWN, repeat: Int = 0) =
        input.key(KeyEvent(1L, 2L, action, code, repeat, 0, device.id, 0, 0, InputDevice.SOURCE_GAMEPAD))
    private fun pad() = JoyConPadTest.RecordingWriter.pads[0] ?: PadState()

    @Test fun buttonsAndNativeAxesReachExistingPadBridge() {
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A)); assertTrue(pad().isDown(PadState.A))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_UP)); assertFalse(pad().isDown(PadState.A))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B)); assertTrue(pad().isDown(PadState.B))
        assertTrue(input.nativeMotion(device.id, InputDevice.SOURCE_JOYSTICK, MotionEvent.ACTION_MOVE,
            1L, 2L, floatArrayOf(.75f, -.5f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)))
        assertEquals(.75f, pad().leftX); assertEquals(-.5f, pad().leftY)
    }

    @Test fun otherHeadsetsKeepOrdinaryPairedJoyConButtonsSticksAndSystemKeys() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        for ((manufacturer, model, deviceName) in listOf(
            Triple("Samsung", "Galaxy XR", "other-headset"),
            Triple("Meta", "Quest 3", "eureka"),
            Triple("XREAL", "Another headset", "axrpuck"),
            Triple("Other", "Android XR Puck", "axrpuck"),
            Triple("XREAL", "Android XR Puck", "other-device"),
        )) {
            ordinaryHardware(manufacturer, model, deviceName)
            assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
            assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
            assertTrue(joyKey(left, 0x220))
            assertTrue(joyKey(right, 0x130))
            assertTrue(joyKey(left, 0x138))
            assertTrue(joyKey(left, 0x13a))
            assertTrue(joyKey(right, 0x13b))
            val pair = JoyConPadTest.RecordingWriter.pads[1]!!
            assertTrue(pair.up)
            assertTrue(pair.isDown(PadState.A))
            assertTrue(pair.isDown(PadState.SELECT))
            assertTrue(pair.isDown(PadState.START))
            assertTrue(joyKey(right, 0x13c))
            assertFalse(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.GUIDE))
            assertEquals(1f, pair.leftTrigger)
            assertTrue(joyMotion(left, MotionEvent.AXIS_X to .75f, MotionEvent.AXIS_Y to -.5f))
            assertTrue(joyMotion(right, MotionEvent.AXIS_RX to -.6f, MotionEvent.AXIS_RY to .4f))
            val moved = JoyConPadTest.RecordingWriter.pads[1]!!
            assertEquals(.75f, moved.leftX)
            assertEquals(-.5f, moved.leftY)
            assertEquals(-.6f, moved.rightX)
            assertEquals(.4f, moved.rightY)
            assertEquals(1, input.menuSequence)
            assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
            assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
            assertTrue(pad().isDown(PadState.A))
        }
    }

    @Test fun otherHeadsetDeviceChangesAndReconnectNeverClaimJoyConsOrTouchMotion() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        ordinaryHardware("Samsung", "Galaxy XR", "other-headset")
        assertTrue(joyKey(right, 0x130))
        input.onInputDeviceChanged(right.id)
        assertFalse(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.A))
        bridge.syncConnectedControllers()
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        assertTrue(joyKey(right, 0x130))
        input.onInputDeviceRemoved(right.id)
        assertFalse(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.A))
        input.onInputDeviceAdded(right.id)
        input.pause()
        input.resume()
        bridge.syncConnectedControllers()
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        assertTrue(joyKey(right, 0x131))
        assertTrue(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.B))
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
    }

    @Test fun otherHeadsetsKeepGenericGamepadDashboardControls() {
        ordinaryHardware("Meta", "Quest 3", "eureka")
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_SELECT))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_START))
        assertEquals(1, input.menuSequence)
        assertFalse(pad().isDown(PadState.SELECT))
        assertFalse(pad().isDown(PadState.START))
        key(KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.ACTION_UP)
        key(KeyEvent.KEYCODE_BUTTON_START, KeyEvent.ACTION_UP)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_MODE))
        assertEquals(2, input.menuSequence)
    }

    @Test fun defaultMotionSourceStaysUnstartedOutsideAura() {
        input.close()
        hardware("XREAL", "Another headset", "another-device")
        val left = joyCon(101, JoyCon.LEFT)
        input = XrGamepadInput(RuntimeEnvironment.getApplication()) { bridge }
        input.resume()
        input.focus(true)
        input.onInputDeviceAdded(left.id)
        input.onInputDeviceChanged(left.id)
        assertTrue(joyKey(left, 0x220))
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
        input.pause()
        input.resume()
        val source = ReflectionHelpers.getField<XrJoyConMotion>(input, "orientation")
        assertEquals(XrJoyConOrientation(), source.snapshot(JoyCon.LEFT))
        assertEquals(XrJoyConOrientation(), source.snapshot(JoyCon.RIGHT))
        assertNull(ReflectionHelpers.getField<Any?>(source, "worker"))
        assertNull(ReflectionHelpers.getField<Any?>(source, "thread"))
    }

    @Test fun menuChordReleasesGuestKeysAndFiresOnceUntilBothReleased() {
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_SELECT)); assertTrue(pad().isDown(PadState.SELECT))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_START)); assertEquals(1, input.menuSequence)
        assertFalse(pad().isDown(PadState.SELECT)); assertFalse(pad().isDown(PadState.START))
        key(KeyEvent.KEYCODE_BUTTON_START, repeat = 1); assertEquals(1, input.menuSequence)
        key(KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.ACTION_UP)
        key(KeyEvent.KEYCODE_BUTTON_SELECT); assertEquals(1, input.menuSequence)
        key(KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.ACTION_UP)
        key(KeyEvent.KEYCODE_BUTTON_START, KeyEvent.ACTION_UP)
        key(KeyEvent.KEYCODE_BUTTON_START); assertTrue(pad().isDown(PadState.START))
        key(KeyEvent.KEYCODE_BUTTON_SELECT); assertEquals(2, input.menuSequence)
    }

    @Test fun guideDoesNotAlsoReachSteamClient() {
        key(KeyEvent.KEYCODE_BUTTON_MODE); assertEquals(1, input.menuSequence)
        assertFalse(pad().isDown(PadState.GUIDE))
        key(KeyEvent.KEYCODE_BUTTON_MODE, repeat = 1); assertEquals(1, input.menuSequence)
        key(KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.ACTION_UP)
        key(KeyEvent.KEYCODE_BUTTON_MODE); assertEquals(2, input.menuSequence)
    }

    @Test fun menuTransitionsReleaseJoyConControlsWithoutResettingOrientation() {
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        input.onInputDeviceAdded(right.id)
        orientation.samples[1] = XrJoyConOrientation(Quaternion(.5f, -.5f, .5f, -.5f), now, 12, .25f, 3)
        val motion = input.joyConState().copyOfRange(RIGHT + XrJoyConSnapshot.QUATERNION_X, XrJoyConSnapshot.SIZE)
        joyKey(right, 0x130)
        joyKey(right, 0x13c)
        joyMotion(right, MotionEvent.AXIS_RX to 1f)
        input.setMenuOpen(true)
        assertArrayEquals(intArrayOf(0, 0, 0, CONNECTED, 32767, 0), controls())
        assertEquals(right.id, orientation.owned[1])
        assertArrayEquals(motion, input.nativeJoyConState()!!.copyOfRange(RIGHT + XrJoyConSnapshot.QUATERNION_X, XrJoyConSnapshot.SIZE))

        assertTrue(joyKey(right, 0x130))
        assertTrue(joyMotion(right, MotionEvent.AXIS_RY to -1f))
        assertArrayEquals(intArrayOf(0, 0, 0, CONNECTED or JoyCon.VR_A, 0, 32767), controls())
        input.setMenuOpen(true)
        assertEquals(CONNECTED or JoyCon.VR_A, controls()[3])
        joyKey(right, 0x13c)
        input.setMenuOpen(false)
        assertArrayEquals(intArrayOf(0, 0, 0, CONNECTED, 0, 0), controls())
        assertArrayEquals(motion, input.nativeJoyConState()!!.copyOfRange(RIGHT + XrJoyConSnapshot.QUATERNION_X, XrJoyConSnapshot.SIZE))
        joyKey(right, 0x130, KeyEvent.ACTION_UP)
        joyKey(right, 0x130, repeat = 1)
        joyKey(right, 0x13c, KeyEvent.ACTION_UP)
        now += JoyConControls.SYSTEM_HOLD_MS * 1_000_000L
        assertEquals(CONNECTED, controls()[3])
        assertEquals(12, input.joyConState()[RIGHT_EPOCH])
        assertEquals(3, input.joyConState()[RIGHT_RECENTER])
        assertFalse(orientation.closed)
        assertTrue(joyKey(right, 0x130))
        assertEquals(CONNECTED or JoyCon.VR_A, controls()[3])
    }

    @Test fun menuCaptureReleasesAndBlocksGenericGamepadUntilClosed() {
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to .75f, MotionEvent.AXIS_Y to -.5f))
        assertTrue(pad().isDown(PadState.A))
        assertEquals(.75f, pad().leftX)
        input.setMenuOpen(true)
        assertFalse(pad().isDown(PadState.A))
        assertEquals(0f, pad().leftX)
        assertEquals(0f, pad().leftY)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to -1f, MotionEvent.AXIS_Y to 1f))
        assertFalse(pad().isDown(PadState.B))
        assertEquals(0f, pad().leftX)
        assertEquals(0f, pad().leftY)
        input.setMenuOpen(false)
        assertFalse(pad().isDown(PadState.A))
        assertFalse(pad().isDown(PadState.B))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A, repeat = 1))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B, repeat = 1))
        assertFalse(pad().isDown(PadState.A))
        assertFalse(pad().isDown(PadState.B))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B, KeyEvent.ACTION_UP))
        assertFalse(pad().isDown(PadState.B))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to -.75f))
        assertEquals(0f, pad().leftX)
        assertTrue(joyMotion(device, MotionEvent.AXIS_Y to .8f))
        assertEquals(0f, pad().leftY)
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to 0f))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to -.75f))
        assertTrue(pad().isDown(PadState.A))
        assertEquals(-.75f, pad().leftX)
    }

    @Test fun routedButtonReleasedInsideMenuAcceptsTheNextPhysicalPress() {
        bridge.setInputRouter(InputRouter(object : InputOutput {
            override fun key(code: Int, down: Boolean) {}
            override fun button(code: Int, down: Boolean) {}
            override fun pointer(dx: Float, dy: Float) {}
            override fun scroll(steps: Int) {}
            override fun command(command: InputCommand) {}
            override fun requestMotion() {}
        }))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(pad().isDown(PadState.A))
        input.setMenuOpen(true)
        bridge.setInputEnabled(false)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B))
        bridge.setInputEnabled(true)
        input.setMenuOpen(false)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B, repeat = 1))
        assertFalse(pad().isDown(PadState.B))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(pad().isDown(PadState.A))
    }

    @Test fun menuKeysStayCapturedAcrossFocusAndDeviceChangesUntilReleaseOrDisconnect() {
        input.setMenuOpen(true)
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_MODE))
        input.focus(false)
        input.setMenuOpen(false)
        input.focus(true)
        input.onInputDeviceChanged(device.id)
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP, repeat = 2))
        assertFalse(pad().up)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_MODE))
        assertEquals(0, input.menuSequence)
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP))
        assertTrue(pad().up)
        input.onInputDeviceRemoved(device.id)
        input.onInputDeviceAdded(device.id)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_MODE))
        assertEquals(1, input.menuSequence)
    }

    @Test fun menuCaptureIsIndependentForEachGamepad() {
        val second = InputDeviceBuilder.newBuilder().setId(92).setName("Second gamepad")
            .setDescriptor("xr-second").setExternal(true).setSources(InputDevice.SOURCE_GAMEPAD).build()
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(InputManager::class.java)).addInputDevice(second)
        input.onInputDeviceAdded(second.id)
        input.setMenuOpen(true)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        input.setMenuOpen(false)
        assertTrue(joyKey(second, 0, code = KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.A))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A, repeat = 1))
        assertFalse(pad().isDown(PadState.A))
    }

    @Test fun delayedTriggerAndDpadReportsCannotBypassCapturedControls() {
        input.setMenuOpen(true)
        assertTrue(joyMotion(device, MotionEvent.AXIS_LTRIGGER to .8f, MotionEvent.AXIS_HAT_X to 1f))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_R2))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP))
        input.setMenuOpen(false)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_L2))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(0f, pad().leftTrigger)
        assertFalse(pad().right)
        assertTrue(joyMotion(device, MotionEvent.AXIS_LTRIGGER to .7f, MotionEvent.AXIS_RTRIGGER to .9f,
            MotionEvent.AXIS_HAT_X to 1f, MotionEvent.AXIS_HAT_Y to -1f))
        assertEquals(0f, pad().leftTrigger)
        assertEquals(0f, pad().rightTrigger)
        assertFalse(pad().right || pad().up)
        for (code in listOf(KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            assertTrue(key(code, KeyEvent.ACTION_UP))
        }
        assertTrue(joyMotion(device, MotionEvent.AXIS_LTRIGGER to 0f))
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_L2))
        assertEquals(1f, pad().leftTrigger)
        assertTrue(joyMotion(device, MotionEvent.AXIS_RTRIGGER to .9f, MotionEvent.AXIS_HAT_Y to -1f))
        assertEquals(.9f, pad().rightTrigger)
        assertTrue(pad().up)
    }

    @Test fun reinjectedMotionKeepsThePhysicalControllersMenuCapture() {
        val virtual = InputDeviceBuilder.newBuilder().setId(KeyCharacterMap.VIRTUAL_KEYBOARD).setName("Virtual")
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)).build()
        input.setMenuOpen(true)
        assertTrue(joyMotion(virtual, MotionEvent.AXIS_X to .8f))
        input.setMenuOpen(false)
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to .7f))
        assertEquals(0f, pad().leftX)
        assertTrue(joyMotion(virtual, MotionEvent.AXIS_X to 0f))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to .7f))
        assertEquals(.7f, pad().leftX)
    }

    @Test fun stickFirstMovedInsideTheMenuMustReturnToCenterBeforeGameplay() {
        input.setMenuOpen(true)
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to .8f))
        input.setMenuOpen(false)
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to .7f))
        assertEquals(0f, pad().leftX)
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to 0f))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to .7f))
        assertEquals(.7f, pad().leftX)
    }

    @Test fun menuBackReleaseClearsCaptureAndStillReachesNativeNavigation() {
        val activity = AndroidXrActivity()
        ReflectionHelpers.setField(activity, "gamepad", input)
        val requested = ReflectionHelpers.getField<AtomicBoolean>(activity, "menuRequested")
        fun back(action: Int) = activity.onXrGamepadKey(device.id, InputDevice.SOURCE_GAMEPAD,
            action, KeyEvent.KEYCODE_BACK, 0, 0, 0, 0, 1L, 2L)

        assertTrue(back(KeyEvent.ACTION_DOWN))
        assertTrue(pad().isDown(PadState.SELECT))
        input.setMenuOpen(true)
        requested.set(true)
        assertFalse(back(KeyEvent.ACTION_UP))
        assertFalse(pad().isDown(PadState.SELECT))
        requested.set(false)
        input.setMenuOpen(false)
        assertTrue(back(KeyEvent.ACTION_DOWN))
        assertTrue(pad().isDown(PadState.SELECT))
    }

    @Test fun capturedDpadCanReverseWithoutAnIntermediateCenterReport() {
        fun hat(x: Float, y: Float) {
            assertTrue(joyMotion(device, MotionEvent.AXIS_HAT_X to x, MotionEvent.AXIS_HAT_Y to y))
        }
        input.setMenuOpen(true)
        assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP))
        hat(1f, -1f)
        input.setMenuOpen(false)
        hat(1f, -1f)
        assertFalse(pad().right || pad().up)
        assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_LEFT))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(pad().left && pad().down)
        hat(-1f, 1f)
        assertTrue(pad().left && pad().down)
        assertTrue(key(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.ACTION_UP))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue(key(KeyEvent.KEYCODE_DPAD_UP))
        assertTrue(pad().right && pad().up)
    }

    @Test fun triggersAndHatAxesReleaseIndependentlyAfterMenuCapture() {
        fun report(left: Float, right: Float, x: Float, y: Float) {
            assertTrue(joyMotion(device, MotionEvent.AXIS_LTRIGGER to left, MotionEvent.AXIS_RTRIGGER to right,
                MotionEvent.AXIS_HAT_X to x, MotionEvent.AXIS_HAT_Y to y))
        }
        input.setMenuOpen(true)
        report(.9f, .7f, 1f, -1f)
        input.setMenuOpen(false)
        report(.8f, .6f, 1f, -1f)
        assertEquals(0f, pad().leftTrigger)
        assertEquals(0f, pad().rightTrigger)
        assertFalse(pad().right || pad().up)
        report(0f, .6f, 0f, -1f)
        report(.5f, .6f, -1f, -1f)
        assertEquals(.5f, pad().leftTrigger)
        assertEquals(0f, pad().rightTrigger)
        assertTrue(pad().left && !pad().up)
        report(0f, 0f, 0f, 0f)
        report(0f, .8f, 0f, 1f)
        assertEquals(.8f, pad().rightTrigger)
        assertTrue(pad().down)
    }

    @Test fun unfocusedCenterReleasesCapturedSticksWithoutPublishingMotion() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        input.onInputDeviceAdded(left.id)
        fun move(x: Float) {
            assertTrue(joyMotion(device, MotionEvent.AXIS_X to x))
            assertTrue(joyMotion(left, MotionEvent.AXIS_X to x))
        }
        input.setMenuOpen(true)
        move(1f)
        input.focus(false)
        input.setMenuOpen(false)
        move(0f)
        move(.8f)
        assertNull(input.nativeJoyConState())
        input.focus(true)
        assertEquals(0f, pad().leftX)
        assertEquals(0, controls()[1])
        move(1f)
        assertEquals(1f, pad().leftX)
        val snapshot = input.nativeJoyConState()!!
        assertEquals(32767, snapshot[XrJoyConSnapshot.STICK_X])
        assertTrue(snapshot[0] and XrJoyConSnapshot.STICK_RELEASED != 0)
        input.setMenuOpen(true)
        input.setMenuOpen(false)
        assertEquals(0, controls()[1])
        assertEquals(0, controls()[0] and XrJoyConSnapshot.STICK_RELEASED)
    }

    @Test fun heldHybridMenuKeyStaysCapturedWhenSwitchingToOrdinaryJoyCons() {
        val app = RuntimeEnvironment.getApplication()
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        input.setMenuOpen(true)
        assertTrue(joyKey(right, 0x130))
        assertEquals(CONNECTED or JoyCon.VR_A, controls()[3])
        ControllerPrefs.setJoyConVr(app, false)
        input.setMenuOpen(false)
        assertTrue(joyKey(right, 0x130, repeat = 1))
        assertFalse(JoyConPadTest.RecordingWriter.pads[1]?.isDown(PadState.A) == true)
        assertTrue(joyKey(right, 0x130, KeyEvent.ACTION_UP))
        assertTrue(joyKey(right, 0x130))
        assertTrue(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.A))
    }

    @Test fun vrDeadZoneCannotReleaseAStickStillActiveInGamepadMode() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        input.onInputDeviceAdded(left.id)
        bridge.setStickDeadZone(5)
        input.setMenuOpen(true)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .8f))
        input.setMenuOpen(false)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .09f))
        assertEquals(0, controls()[0] and XrJoyConSnapshot.STICK_RELEASED)
        ControllerPrefs.setJoyConVr(RuntimeEnvironment.getApplication(), false)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .8f))
        assertEquals(0f, JoyConPadTest.RecordingWriter.pads[1]!!.leftX)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to 0f))
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .8f))
        assertEquals(.8f, JoyConPadTest.RecordingWriter.pads[1]!!.leftX)
    }

    @Test fun largerGamepadDeadZoneCannotReleaseAHeldHybridStick() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        input.onInputDeviceAdded(left.id)
        bridge.setStickDeadZone(25)
        input.setMenuOpen(true)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .8f))
        ControllerPrefs.setJoyConVr(RuntimeEnvironment.getApplication(), false)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .18f))
        input.setMenuOpen(false)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .8f))
        assertEquals(0f, JoyConPadTest.RecordingWriter.pads[1]!!.leftX)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .05f))
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .18f))
        assertEquals(0f, JoyConPadTest.RecordingWriter.pads[1]!!.leftX)
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .8f))
        assertEquals(.8f, JoyConPadTest.RecordingWriter.pads[1]!!.leftX)
    }

    @Test fun captureSurvivesFocusAndDeviceRefreshUntilPhysicalRadialNeutral() {
        input.setMenuOpen(true)
        joyMotion(device, MotionEvent.AXIS_X to .9f)
        input.focus(false)
        input.setMenuOpen(false)
        input.focus(true)
        input.onInputDeviceChanged(device.id)
        joyMotion(device, MotionEvent.AXIS_X to .10f, MotionEvent.AXIS_Y to .10f)
        assertEquals(0f, pad().leftX)
        joyMotion(device, MotionEvent.AXIS_Y to .7f)
        assertEquals(0f, pad().leftY)
        joyMotion(device, MotionEvent.AXIS_Y to 0f)
        joyMotion(device, MotionEvent.AXIS_Y to .7f)
        assertEquals(.7f, pad().leftY)
    }

    @Test fun hybridStickRequiresPhysicalNeutralAcrossFocusAndSameDeviceChanges() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        input.onInputDeviceAdded(left.id)
        input.setMenuOpen(true)
        joyMotion(left, MotionEvent.AXIS_X to 1f)
        input.focus(false)
        input.setMenuOpen(false)
        input.focus(true)
        input.onInputDeviceChanged(left.id)
        joyMotion(left, MotionEvent.AXIS_Y to -1f)
        assertEquals(0, controls()[2])
        joyMotion(left, MotionEvent.AXIS_Y to 0f)
        joyMotion(left, MotionEvent.AXIS_Y to -1f)
        assertEquals(32767, controls()[2])
    }

    @Test fun removingTheSelectedJoyConImmediatelyActivatesItsReplacement() {
        val first = joyCon(101, JoyCon.LEFT)
        input.onInputDeviceAdded(first.id)
        val second = joyCon(103, JoyCon.LEFT)
        input.onInputDeviceAdded(second.id)
        assertEquals(first.id, orientation.owned[0])
        input.onInputDeviceRemoved(first.id)
        assertEquals(second.id, orientation.owned[0])
        assertEquals(CONNECTED, controls()[0])
    }

    @Test fun menuCaptureIsIgnoredOutsideAuraIncludingHeldOrdinaryJoyCons() {
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        ordinaryHardware("Samsung", "Galaxy XR", "other-headset")
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(joyKey(right, 0x130))
        assertTrue(joyMotion(right, MotionEvent.AXIS_RX to .75f))
        for (open in listOf(true, false)) {
            input.setMenuOpen(open)
            assertTrue(pad().isDown(PadState.A))
            val pair = JoyConPadTest.RecordingWriter.pads[1]!!
            assertTrue(pair.isDown(PadState.A))
            assertEquals(.75f, pair.rightX)
            assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
        }
        input.setMenuOpen(true)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_B))
        assertTrue(pad().isDown(PadState.B))
        assertTrue(joyMotion(device, MotionEvent.AXIS_X to -.5f))
        assertEquals(-.5f, pad().leftX)
    }

    @Test fun focusLossPauseAndDisconnectReleaseHeldInput() {
        key(KeyEvent.KEYCODE_BUTTON_A); input.focus(false); assertFalse(pad().isDown(PadState.A))
        assertTrue(key(KeyEvent.KEYCODE_BACK)); assertFalse(pad().isDown(PadState.SELECT))
        key(KeyEvent.KEYCODE_BUTTON_MODE); assertEquals(0, input.menuSequence)
        input.focus(true); key(KeyEvent.KEYCODE_BUTTON_B); input.pause(); assertFalse(pad().isDown(PadState.B))
        key(KeyEvent.KEYCODE_BUTTON_A); assertFalse(pad().isDown(PadState.A))
        input.resume(); key(KeyEvent.KEYCODE_BUTTON_A); input.onInputDeviceRemoved(device.id)
        assertFalse(pad().isDown(PadState.A))
    }

    @Test fun virtualKeysAreRejected() {
        assertFalse(input.key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)))
        assertEquals(0, input.menuSequence)
    }

    @Test fun genericHeadsetAxesAreFilteredOnlyInAndroidXr() {
        val headset = InputDeviceBuilder.newBuilder().setId(92).setName("Headset input")
            .setSources(InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_KEYBOARD)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
            .addMotionRange(MotionEvent.AXIS_GENERIC_1, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f).build()
        assertTrue(PadBridge.isFromController(headset))
        assertFalse(XrGamepadInput.isController(headset))
        assertTrue(XrGamepadInput.isController(device))
    }

    @Test fun differentControllersCannotCombineMenuKeys() {
        val chord = XrGamepadMenu()
        assertFalse(chord.key(1, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.ACTION_DOWN, 0).request)
        assertFalse(chord.key(2, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.ACTION_DOWN, 0).request)
        chord.remove(1)
        assertFalse(chord.key(1, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.ACTION_DOWN, 0).request)
        chord.clear()
        assertFalse(chord.key(1, KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.ACTION_DOWN, 0).request)
    }

    @Test fun controllersOnlyKeepsJoyConsOnTheGamepadRouteEvenWhenVrIsEnabled() {
        input.pause()
        val app = RuntimeEnvironment.getApplication()
        ControllerPrefs.setJoyConVr(app, true)
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        input = XrGamepadInput(app, { now }, orientation, inputPolicy = "controllers") { bridge }
        input.resume()
        input.focus(true)
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        ControllerPrefs.setJoyConVr(app, false)
        ControllerPrefs.setJoyConVr(app, true)
        assertTrue(joyKey(right, 0x130))
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to .75f))
        val pair = JoyConPadTest.RecordingWriter.pads[1]!!
        assertTrue(pair.isDown(PadState.A))
        assertEquals(.75f, pair.leftX)
        assertNull(orientation.owned[JoyCon.RIGHT])
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
    }

    @Test fun auraHonorsTheControllerPreferenceOnResumeAndWhilePlaying() {
        val app = RuntimeEnvironment.getApplication()
        input.pause()
        ControllerPrefs.setJoyConVr(app, false)
        val left = joyCon(101, JoyCon.LEFT)
        val right = joyCon(102, JoyCon.RIGHT)
        input.resume()
        assertNull(orientation.owned[JoyCon.RIGHT])
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        assertTrue(joyKey(right, 0x130))
        assertTrue(JoyConPadTest.RecordingWriter.pads[1]!!.isDown(PadState.A))
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())

        assertEquals(right.id, PadBridge.activeControllerId())
        ControllerPrefs.setJoyConVr(app, true)
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.activeControllerId())
        assertEquals(left.id, orientation.owned[JoyCon.LEFT])
        assertEquals(right.id, orientation.owned[JoyCon.RIGHT])
        assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        assertEquals(CONNECTED, input.joyConState()[RIGHT])

        ControllerPrefs.setJoyConVr(app, false)
        assertNull(orientation.owned[JoyCon.RIGHT])
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
    }

    @Test fun sensorlessJoyConsOwnControlsWithoutDuplicateGamepadOrMenuEvents() {
        input.pause()
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        bridge.syncConnectedControllers()
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        input.resume()
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, CONNECTED, 0, 0), controls())
        bridge.syncConnectedControllers()
        for (slot in 0 until PadBridge.SLOTS) {
            assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(slot, JoyCon.LEFT))
            assertEquals(PadBridge.NO_CONTROLLER, PadBridge.joyConForSlot(slot, JoyCon.RIGHT))
        }
        val writes = JoyConPadTest.RecordingWriter.padWrites
        assertTrue(joyKey(left, 0x138))
        assertTrue(joyKey(right, 0x130))
        assertTrue(joyKey(right, 0x13c, code = KeyEvent.KEYCODE_BUTTON_MODE))
        assertTrue(joyKey(right, 0x13c, action = KeyEvent.ACTION_UP, code = KeyEvent.KEYCODE_BUTTON_MODE))
        assertArrayEquals(intArrayOf(CONNECTED or JoyCon.VR_TRIGGER, 0, 0,
            CONNECTED or JoyCon.VR_A or JoyCon.VR_SYSTEM, 0, 0), controls())
        assertEquals(writes, JoyConPadTest.RecordingWriter.padWrites)
        assertEquals(0, input.menuSequence)
        assertTrue(key(KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(pad().isDown(PadState.A))
        input.pause()
        bridge.syncConnectedControllers()
        assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
        assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
    }

    @Test fun retiringXrOwnerCannotReleaseReplacementJoyConExclusion() {
        val left = joyCon(101, JoyCon.LEFT)
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(left.id)
        val replacement = XrGamepadInput(RuntimeEnvironment.getApplication(), { now }, FakeMotion()) { bridge }
        try {
            replacement.resume()
            replacement.focus(true)
            input.pause()
            bridge.syncConnectedControllers()
            for (slot in 0 until PadBridge.SLOTS) {
                assertNotEquals(left.id, PadBridge.controllerForSlot(slot))
                assertNotEquals(right.id, PadBridge.controllerForSlot(slot))
            }
            assertArrayEquals(intArrayOf(CONNECTED, 0, 0, CONNECTED, 0, 0), controls(replacement))
            replacement.pause()
            bridge.syncConnectedControllers()
            assertEquals(left.id, PadBridge.joyConForSlot(1, JoyCon.LEFT))
            assertEquals(right.id, PadBridge.joyConForSlot(1, JoyCon.RIGHT))
        } finally { replacement.close() }
    }

    @Test fun xrJoyConOwnershipPreservesTheExistingDeviceExclusion() {
        val left = joyCon(101, JoyCon.LEFT)
        val right = joyCon(102, JoyCon.RIGHT)
        bridge.setExcluded { it == left.id }
        input.onInputDeviceAdded(left.id)
        bridge.syncConnectedControllers()
        assertFalse(bridge.onKeyEvent(KeyEvent(1L, 2L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A,
            0, 0, right.id, 0x130, 0, InputDevice.SOURCE_GAMEPAD)))
        input.pause()
        bridge.syncConnectedControllers()
        assertTrue(bridge.onKeyEvent(KeyEvent(1L, 2L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A,
            0, 0, right.id, 0x130, 0, InputDevice.SOURCE_GAMEPAD)))
        assertEquals(right.id, PadBridge.controllerForSlot(1))
        for (slot in 0 until PadBridge.SLOTS) assertNotEquals(left.id, PadBridge.controllerForSlot(slot))
        assertFalse(bridge.onKeyEvent(KeyEvent(1L, 2L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_L2,
            0, 0, left.id, 0x138, 0, InputDevice.SOURCE_GAMEPAD)))
    }

    @Test fun aliasedJoyConButtonsStayDownUntilEveryPhysicalButtonIsReleased() {
        val left = joyCon(101, JoyCon.LEFT)
        input.onInputDeviceAdded(left.id)
        joyKey(left, 0x136)
        joyKey(left, 0x137)
        joyKey(left, 0x136, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED or JoyCon.VR_GRIP, controls()[0])
        joyKey(left, 0x137, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED, controls()[0])
        joyKey(left, 0x220)
        joyKey(left, 0x13a)
        joyKey(left, 0x220, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED or JoyCon.VR_B, controls()[0])
        joyKey(left, 0x13a, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED, controls()[0])
    }

    @Test fun joyConFocusPauseDisconnectAndReconnectClearControls() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        input.onInputDeviceAdded(left.id)
        joyKey(left, 0x138)
        joyMotion(left, MotionEvent.AXIS_X to 1f)
        input.focus(false)
        assertArrayEquals(IntArray(6), controls())
        assertTrue(joyKey(left, 0x138))
        assertTrue(joyMotion(left, MotionEvent.AXIS_X to -1f))
        input.focus(true)
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, 0, 0, 0), controls())
        joyKey(left, 0x138, repeat = 1)
        assertEquals(CONNECTED, controls()[0])
        joyKey(left, 0x138)
        joyMotion(left, MotionEvent.AXIS_Y to -1f)
        input.pause()
        assertArrayEquals(IntArray(6), controls())
        joyKey(left, 0x138)
        input.resume()
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, 0, 0, 0), controls())
        joyKey(left, 0x138)
        joyMotion(left, MotionEvent.AXIS_X to 1f)
        input.onInputDeviceRemoved(left.id)
        assertArrayEquals(IntArray(6), controls())
        input.onInputDeviceAdded(left.id)
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, 0, 0, 0), controls())
        joyKey(left, 0x138)
        input.onInputDeviceChanged(left.id)
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, 0, 0, 0), controls())
    }

    @Test fun joyConSnapshotKeepsConnectionsWithoutInputEventsAndCannotBeMutatedByReader() {
        val left = joyCon(101, JoyCon.LEFT)
        input.onInputDeviceAdded(left.id)
        val first = input.joyConState()
        first[0] = 0
        repeat(100) {
            assertArrayEquals(intArrayOf(CONNECTED, 0, 0, 0, 0, 0), controls())
        }
    }

    @Test fun nativeJoyConAxesUseLeftXyAndRightRxRyWithUpPositive() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        input.onInputDeviceAdded(left.id)
        input.onInputDeviceAdded(right.id)
        assertTrue(input.nativeMotion(left.id, InputDevice.SOURCE_JOYSTICK, MotionEvent.ACTION_MOVE,
            1L, 2L, floatArrayOf(1f, -1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)))
        assertTrue(input.nativeMotion(right.id, InputDevice.SOURCE_JOYSTICK, MotionEvent.ACTION_MOVE,
            1L, 2L, floatArrayOf(1f, -1f, 1f, -1f, -.5f, .5f, 0f, 0f, 0f, 0f, 0f, 0f)))
        assertArrayEquals(intArrayOf(CONNECTED, 23170, 23170, CONNECTED, -15458, -15458), controls())
        assertEquals(0f, pad().leftX)
        assertEquals(0f, pad().rightX)
    }

    @Test fun rightJoyConLegacyAxesUseZAndRzAndClampInvalidValues() {
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ)
        input.onInputDeviceAdded(right.id)
        assertTrue(joyMotion(right, MotionEvent.AXIS_Z to -1f, MotionEvent.AXIS_RZ to -1f,
            MotionEvent.AXIS_RX to 1f, MotionEvent.AXIS_RY to 1f))
        assertArrayEquals(intArrayOf(0, 0, 0, CONNECTED, -23170, 23170), controls())
        joyMotion(right, MotionEvent.AXIS_Z to 2f, MotionEvent.AXIS_RZ to Float.NaN)
        assertArrayEquals(intArrayOf(0, 0, 0, CONNECTED, 32767, 0), controls())
    }

    @Test fun joyConRadialDeadzoneSuppressesDriftAndRescalesTravel() {
        val left = joyCon(101, JoyCon.LEFT, MotionEvent.AXIS_X, MotionEvent.AXIS_Y)
        input.onInputDeviceAdded(left.id)
        joyMotion(left, MotionEvent.AXIS_X to .08f, MotionEvent.AXIS_Y to -.08f)
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, 0, 0, 0), controls())
        joyMotion(left, MotionEvent.AXIS_X to .56f)
        assertArrayEquals(intArrayOf(CONNECTED, 16384, 0, 0, 0, 0), controls())
        joyMotion(left, MotionEvent.AXIS_X to 1f, MotionEvent.AXIS_Y to -1f)
        assertArrayEquals(intArrayOf(CONNECTED, 23170, 23170, 0, 0, 0), controls())
    }

    @Test fun joyConControlsDoNotDependOnAnAvailablePadBridge() {
        input.pause()
        input.close()
        input = XrGamepadInput(RuntimeEnvironment.getApplication(), { now }, orientation) { null }
        val left = joyCon(101, JoyCon.LEFT)
        input.resume()
        input.focus(true)
        assertTrue(joyKey(left, 0x138))
        assertEquals(CONNECTED or JoyCon.VR_TRIGGER, controls()[0])
    }

    @Test fun opticalSettingsDefaultOffAndChangeOnlyConnectedAuraSnapshotOptionsLive() {
        val app = RuntimeEnvironment.getApplication()
        val left = joyCon(101, JoyCon.LEFT)
        input.onInputDeviceAdded(left.id)
        assertTrue(joyKey(left, 0x138))
        orientation.samples[0] = XrJoyConOrientation(Quaternion.IDENTITY, now, 7, .25f, 2)
        val before = input.joyConState()
        assertEquals(CONNECTED or JoyCon.VR_TRIGGER, before[0])
        fun expectOptions(options: Int) {
            val state = input.joyConState()
            assertEquals(CONNECTED or JoyCon.VR_TRIGGER or options, state[0])
            assertArrayEquals(before.copyOfRange(1, XrJoyConSnapshot.STRIDE), state.copyOfRange(1, XrJoyConSnapshot.STRIDE))
            assertArrayEquals(IntArray(XrJoyConSnapshot.STRIDE), state.copyOfRange(RIGHT, state.size))
        }
        AuraXrSettings.setCameraGuidedCalibration(app, true)
        expectOptions(0)
        AuraXrSettings.setJoyCon6Dof(app, true)
        expectOptions(XrJoyConSnapshot.POSITIONAL_TRACKING or XrJoyConSnapshot.OPTICAL_HEADING)
        AuraXrSettings.setCameraGuidedCalibration(app, false)
        expectOptions(XrJoyConSnapshot.POSITIONAL_TRACKING)
        AuraXrSettings.setJoyCon6Dof(app, false)
        expectOptions(0)
        AuraXrSettings.setJoyCon6Dof(app, true)
        expectOptions(XrJoyConSnapshot.POSITIONAL_TRACKING)
        input.focus(false)
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
        input.focus(true)
        input.onInputDeviceRemoved(left.id)
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
    }

    @Test fun orientationSnapshotUsesXyzwBitsAndIndependentPerHandEpochs() {
        val left = joyCon(101, JoyCon.LEFT)
        joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(left.id)
        now = 0x1234_5678_fedc_ba98L
        val q = Quaternion(.5f, -.5f, .5f, -.5f)
        orientation.samples[0] = XrJoyConOrientation(q, now, 12, 2.5f, 3)
        orientation.samples[1] = XrJoyConOrientation(Quaternion.IDENTITY, now - 7, 21, .125f, 9)
        val state = input.joyConState()
        assertEquals(26, state.size)
        assertArrayEquals(intArrayOf(CONNECTED, 0, 0, q.x.toRawBits(), q.y.toRawBits(), q.z.toRawBits(),
            q.w.toRawBits(), 1, 12, 0xfedcba98.toInt(), 0x12345678, 2.5f.toRawBits(), 3,
            CONNECTED, 0, 0, 0, 0, 0, 1f.toRawBits(), 1, 21,
            0xfedcba91.toInt(), 0x12345678, .125f.toRawBits(), 9), state)
        for (side in 0..1) {
            val base = side * XrJoyConSnapshot.STRIDE
            val timestamp = (state[base + XrJoyConSnapshot.TIME_HIGH].toLong() shl 32) or
                (state[base + XrJoyConSnapshot.TIME_LOW].toLong() and 0xffff_ffffL)
            assertEquals(now - side * 7, timestamp)
        }
        state[6] = 0
        assertEquals(q.w.toRawBits(), input.joyConState()[6])
    }

    @Test fun sensorSampleArrivingDuringSnapshotRemainsValidForBothHands() {
        val left = joyCon(101, JoyCon.LEFT)
        joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(left.id)
        orientation.beforeSnapshot = { side ->
            now += 1_000_000L
            orientation.samples[side] = XrJoyConOrientation(Quaternion.IDENTITY, now, side + 3)
        }
        val state = input.joyConState()
        assertEquals(1, state[7])
        assertEquals(1, state[RIGHT_FRESH])
        assertEquals(3, state[8])
        assertEquals(4, state[RIGHT_EPOCH])
    }

    @Test fun staleAndFutureOrientationCannotDisableConnectedControls() {
        val left = joyCon(101, JoyCon.LEFT)
        input.onInputDeviceAdded(left.id)
        joyKey(left, 0x138)
        orientation.samples[0] = XrJoyConOrientation(Quaternion.IDENTITY, now, 7, .75f, 2)
        now += XrJoyConOrientation.MAX_AGE_NS
        assertEquals(1, input.joyConState()[7])
        now++
        val stale = input.joyConState()
        assertEquals(CONNECTED or JoyCon.VR_TRIGGER, stale[0])
        assertArrayEquals(IntArray(5), stale.copyOfRange(3, 8))
        assertEquals(7, stale[8])
        assertEquals(1_000_000_000, stale[XrJoyConSnapshot.TIME_LOW])
        assertEquals(.75f.toRawBits(), stale[XrJoyConSnapshot.ANGULAR_SPEED])
        assertEquals(2, stale[XrJoyConSnapshot.RECENTER_SEQUENCE])
        orientation.samples[0] = XrJoyConOrientation(Quaternion.IDENTITY, now + 1, 8)
        assertEquals(0, input.joyConState()[7])
        assertEquals(CONNECTED or JoyCon.VR_TRIGGER, input.joyConState()[0])
    }

    @Test fun systemTapPulsesOnReleaseAndHoldRecentersOnceWithoutDashboardPulse() {
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        val firstEpoch = input.joyConState()[RIGHT_EPOCH]
        assertEquals(0, input.joyConState()[RIGHT_RECENTER])
        joyKey(right, 0x13c)
        assertEquals(CONNECTED, input.joyConState()[RIGHT])
        now += 100_000_000L
        joyKey(right, 0x13c, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED or JoyCon.VR_SYSTEM, input.joyConState()[RIGHT])
        now += 120_000_000L
        assertEquals(CONNECTED, input.joyConState()[RIGHT])
        assertEquals(firstEpoch, input.joyConState()[RIGHT_EPOCH])
        assertEquals(0, input.joyConState()[RIGHT_RECENTER])
        joyKey(right, 0x13c)
        now += 799_000_000L
        joyKey(right, 0x13c, repeat = 1)
        assertEquals(firstEpoch, input.joyConState()[RIGHT_EPOCH])
        now += 1_000_000L
        assertEquals(firstEpoch + 1, input.joyConState()[RIGHT_EPOCH])
        assertEquals(1, input.joyConState()[RIGHT_RECENTER])
        now += 1_000_000_000L
        assertEquals(firstEpoch + 1, input.joyConState()[RIGHT_EPOCH])
        joyKey(right, 0x13c, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED, input.joyConState()[RIGHT])
        assertEquals(firstEpoch + 1, input.joyConState()[RIGHT_EPOCH])
        assertEquals(0, input.menuSequence)
    }

    @Test fun sameDeviceUpdateReleasesButtonsWithoutChangingOrientationOrManualSequence() {
        val right = joyCon(102, JoyCon.RIGHT, MotionEvent.AXIS_RX, MotionEvent.AXIS_RY)
        input.onInputDeviceAdded(right.id)
        orientation.samples[1] = XrJoyConOrientation(Quaternion(.5f, .5f, -.5f, .5f), now, 12, 1.2f, 4)
        joyKey(right, 0x139)
        joyMotion(right, MotionEvent.AXIS_RX to 1f)
        joyKey(right, 0x13c)
        val before = input.joyConState().copyOfRange(RIGHT + XrJoyConSnapshot.QUATERNION_X, XrJoyConSnapshot.SIZE)
        input.onInputDeviceChanged(right.id)
        assertArrayEquals(intArrayOf(0, 0, 0, CONNECTED, 0, 0), controls())
        assertArrayEquals(before, input.joyConState().copyOfRange(RIGHT + XrJoyConSnapshot.QUATERNION_X, XrJoyConSnapshot.SIZE))
        now += 900_000_000L
        assertEquals(4, input.joyConState()[RIGHT_RECENTER])
        assertEquals(0, input.menuSequence)
    }

    @Test fun manualRecenterSequenceSurvivesPauseAndDeviceResetWithoutExtraRequests() {
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        joyKey(right, 0x13c)
        now += 800_000_000L
        assertEquals(1, input.joyConState()[RIGHT_RECENTER])
        val epoch = input.joyConState()[RIGHT_EPOCH]
        input.pause()
        input.resume()
        assertTrue(input.joyConState()[RIGHT_EPOCH] > epoch)
        assertEquals(1, input.joyConState()[RIGHT_RECENTER])
        input.onInputDeviceRemoved(right.id)
        input.onInputDeviceAdded(right.id)
        assertEquals(1, input.joyConState()[RIGHT_RECENTER])
        assertEquals(0, input.joyConState()[XrJoyConSnapshot.RECENTER_SEQUENCE])
    }

    @Test fun systemHoldIsRecognisedOnReleaseEvenWithoutSnapshotPolling() {
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        val epoch = input.joyConState()[RIGHT_EPOCH]
        joyKey(right, 0x13c)
        now += 800_000_000L
        joyKey(right, 0x13c, KeyEvent.ACTION_UP)
        assertEquals(epoch + 1, input.joyConState()[RIGHT_EPOCH])
        assertEquals(CONNECTED, input.joyConState()[RIGHT])
    }

    @Test fun cancelledAndRepeatedSystemEventsDoNotProduceDashboardOrRecenter() {
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        val epoch = input.joyConState()[RIGHT_EPOCH]
        joyKey(right, 0x13c, repeat = 1)
        now += 900_000_000L
        joyKey(right, 0x13c, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED, input.joyConState()[RIGHT])
        assertEquals(epoch, input.joyConState()[RIGHT_EPOCH])
        joyKey(right, 0x130)
        joyKey(right, 0x13c)
        assertTrue(input.key(KeyEvent(1L, 2L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_MODE,
            0, 0, right.id, 0x13c, KeyEvent.FLAG_CANCELED, InputDevice.SOURCE_GAMEPAD)))
        now += 900_000_000L
        assertEquals(CONNECTED or JoyCon.VR_A, input.joyConState()[RIGHT])
        assertEquals(epoch, input.joyConState()[RIGHT_EPOCH])
        assertEquals(0, input.menuSequence)
    }

    @Test fun focusLossCancelsSystemHoldAndPauseStopsMotionBeforeReconnect() {
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        val epoch = input.joyConState()[RIGHT_EPOCH]
        joyKey(right, 0x13c)
        input.focus(false)
        now += 900_000_000L
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
        input.focus(true)
        joyKey(right, 0x13c, KeyEvent.ACTION_UP)
        assertEquals(CONNECTED, input.joyConState()[RIGHT])
        assertEquals(epoch, input.joyConState()[RIGHT_EPOCH])
        input.pause()
        assertNull(orientation.owned[1])
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.joyConState())
        input.resume()
        assertEquals(right.id, orientation.owned[1])
        assertTrue(input.joyConState()[RIGHT_EPOCH] > epoch)
        val resumedEpoch = input.joyConState()[RIGHT_EPOCH]
        input.onInputDeviceChanged(right.id)
        assertEquals(resumedEpoch, input.joyConState()[RIGHT_EPOCH])
        input.onInputDeviceRemoved(right.id)
        assertNull(orientation.owned[1])
        assertEquals(0, input.joyConState()[RIGHT])
        input.close()
        assertTrue(orientation.closed)
    }

    @Test fun lifecycleNotReadyIsDifferentFromReadyWithoutConnectedJoyCons() {
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.nativeJoyConState())
        input.focus(false)
        assertNull(input.nativeJoyConState())
        input.pause()
        input.focus(true)
        assertNull(input.nativeJoyConState())
        input.resume()
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.nativeJoyConState())
        ordinaryHardware("Samsung", "Galaxy XR", "other-headset")
        input.pause()
        assertArrayEquals(IntArray(XrJoyConSnapshot.SIZE), input.nativeJoyConState())
    }

    @Test fun closingWhileMenuOpenClosesTheMotionCollector() {
        val right = joyCon(102, JoyCon.RIGHT)
        input.onInputDeviceAdded(right.id)
        input.setMenuOpen(true)
        assertEquals(right.id, orientation.owned[1])
        input.close()
        assertTrue(orientation.closed)
        assertNull(input.nativeJoyConState())
    }

    private fun controls(source: XrGamepadInput = input): IntArray {
        val state = source.joyConState()
        return intArrayOf(state[0], state[1], state[2], state[RIGHT], state[RIGHT + XrJoyConSnapshot.STICK_X], state[RIGHT + XrJoyConSnapshot.STICK_Y])
    }

    private fun hardware(manufacturer: String, model: String, device: String) {
        ShadowBuild.setManufacturer(manufacturer)
        ShadowBuild.setModel(model)
        ShadowBuild.setDevice(device)
    }

    private fun ordinaryHardware(manufacturer: String, model: String, device: String) {
        input.close()
        hardware(manufacturer, model, device)
        input = XrGamepadInput(RuntimeEnvironment.getApplication(), { now }, UnusedMotion()) { bridge }
        input.resume()
        input.focus(true)
    }

    private class UnusedMotion : XrJoyConMotionSource {
        override fun devices(devices: Array<InputDevice?>): Unit = error("Non-AURA input used hybrid motion")
        override fun snapshot(side: Int): XrJoyConOrientation = error("Non-AURA input read hybrid motion")
        override fun recenter(side: Int): Unit = error("Non-AURA input recentered hybrid motion")
        override fun close(): Unit = error("Non-AURA input owned hybrid motion")
    }

    private class FakeMotion : XrJoyConMotionSource {
        val samples = Array(2) { XrJoyConOrientation() }
        val owned = arrayOfNulls<Int>(2)
        var closed = false
        var beforeSnapshot: (Int) -> Unit = {}
        override fun devices(devices: Array<InputDevice?>) {
            for (side in owned.indices) if (owned[side] != devices[side]?.id) {
                owned[side] = devices[side]?.id
                samples[side] = XrJoyConOrientation(epoch = samples[side].epoch + 1,
                    recenterSequence = samples[side].recenterSequence)
            }
        }
        override fun snapshot(side: Int): XrJoyConOrientation {
            beforeSnapshot(side)
            return samples[side]
        }
        override fun recenter(side: Int) { samples[side] = samples[side].copy(epoch = samples[side].epoch + 1,
            recenterSequence = samples[side].recenterSequence + 1) }
        override fun close() { closed = true }
    }

    private fun joyCon(id: Int, side: Int, vararg axes: Int): InputDevice {
        val builder = InputDeviceBuilder.newBuilder().setId(id).setName("Joy-Con $id").setDescriptor("xr-joycon-$id")
            .setExternal(true).setVendorId(0x057e).setProductId(if (side == JoyCon.LEFT) 0x2006 else 0x2007)
            .setSources(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_KEYBOARD)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD))
        for (axis in axes) builder.addMotionRange(axis, InputDevice.SOURCE_JOYSTICK, -1f, 1f, 0f, 0f, 0f)
        return builder.build().also {
            shadowOf(RuntimeEnvironment.getApplication().getSystemService(InputManager::class.java)).addInputDevice(it)
        }
    }

    private fun joyKey(device: InputDevice, scan: Int, action: Int = KeyEvent.ACTION_DOWN,
                       repeat: Int = 0, code: Int = KeyEvent.KEYCODE_UNKNOWN): Boolean =
        input.key(KeyEvent(1L, 2L, action, code, repeat, 0, device.id, scan, 0, InputDevice.SOURCE_GAMEPAD))

    private fun joyMotion(device: InputDevice, vararg values: Pair<Int, Float>): Boolean {
        val coords = MotionEvent.PointerCoords().apply { for ((axis, value) in values) setAxisValue(axis, value) }
        val event = MotionEvent.obtain(1L, 2L, MotionEvent.ACTION_MOVE, 1,
            arrayOf(MotionEvent.PointerProperties().apply { id = 0 }), arrayOf(coords),
            0, 0, 1f, 1f, device.id, 0, InputDevice.SOURCE_JOYSTICK, 0)
        return try { input.motion(event) } finally { event.recycle() }
    }

    private companion object {
        const val CONNECTED = 1 shl 6
        const val RIGHT = XrJoyConSnapshot.STRIDE
        const val RIGHT_EPOCH = RIGHT + XrJoyConSnapshot.EPOCH
        const val RIGHT_FRESH = RIGHT + XrJoyConSnapshot.FRESH
        const val RIGHT_RECENTER = RIGHT + XrJoyConSnapshot.RECENTER_SEQUENCE
    }
}
