package com.droiddeck.launcher.input

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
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
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.shadows.ShadowKeyEvent
import org.robolectric.shadows.ShadowMotionEvent
import java.util.function.LongSupplier
import java.util.function.Supplier

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [PadBridgeRoutingTest.RegisteredKeyEvent::class,
    PadBridgeRoutingTest.RegisteredMotionEvent::class])
class PadBridgeRoutingTest {
    private val appMirroring = PadBridge.appMirroring
    private val mirrorClock = PadBridge.mirrorClock

    @Before fun noMirroredApp() { PadBridge.mirrorChecks.clear(); PadBridge.appMirroring = Supplier<Boolean?> { false } }

    @After fun restoreMirrorCheck() { PadBridge.mirrorChecks.clear(); PadBridge.appMirroring = appMirroring; PadBridge.mirrorClock = mirrorClock }

    @Test fun aCompositeKeyboardDoesNotCountAsAConnectedPad() {
        val keyboard = device(COMPOSITE, InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        assertFalse(PadBridge.isFromController(keyboard))
        assertFalse(PadBridge.anyControllerConnected())
        assertFalse(PadBridge.isFromController(device(InputDevice.SOURCE_KEYBOARD, InputDevice.KEYBOARD_TYPE_ALPHABETIC)))
    }

    @Test fun mouseAxesDoNotMakeACompositeKeyboardAJoystick() {
        val keyboard = device(COMPOSITE, InputDevice.KEYBOARD_TYPE_ALPHABETIC, rangeSource = InputDevice.SOURCE_MOUSE)
        assertFalse(PadBridge.isFromController(keyboard))
        assertFalse(PadBridge.anyControllerConnected())
    }

    @Test fun gamepadsKeepTheirKeyboardCapabilities() {
        for (type in listOf(InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC, InputDevice.KEYBOARD_TYPE_ALPHABETIC)) {
            assertTrue(PadBridge.isFromController(device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_KEYBOARD, type)))
        }
        assertTrue(PadBridge.anyControllerConnected())
    }

    @Test fun aJoystickWithoutKeyboardCapabilitiesRemainsAController() {
        assertTrue(PadBridge.isFromController(device(InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE)))
        assertTrue(PadBridge.isFromController(device(COMPOSITE, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)))
    }

    @Test fun joystickRangesDistinguishAHybridFromIncidentalSourceBits() {
        for (axis in listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS)) {
            val hybrid = device(COMPOSITE, InputDevice.KEYBOARD_TYPE_ALPHABETIC,
                rangeSource = InputDevice.SOURCE_JOYSTICK, axis = axis)
            assertTrue(PadBridge.isFromController(hybrid))
        }
    }

    @Test fun physicalControllerButtonsDistinguishAHybridWithoutAxes() {
        val hybrid = device(COMPOSITE, InputDevice.KEYBOARD_TYPE_ALPHABETIC,
            keys = intArrayOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_BUTTON_A))
        assertTrue(hybrid.hasKeys(KeyEvent.KEYCODE_BUTTON_A)[0])
        assertTrue(PadBridge.isFromController(hybrid))
    }

    @Test fun absentAndVirtualDevicesDoNotCountAsControllers() {
        assertFalse(PadBridge.isFromController(null))
        val virtual = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK,
            InputDevice.KEYBOARD_TYPE_NONE, id = -1)
        assertTrue(virtual.isVirtual)
        assertFalse(PadBridge.isFromController(virtual))
        for (uinputName in listOf("uinput-xiaomi", "uinput-fpc", "uinput_nav", "ui-input-xiaomi")) {
            val phantom = device(
                InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK,
                InputDevice.KEYBOARD_TYPE_NONE,
                name = uinputName,
            )
            assertFalse(phantom.isVirtual)
            assertFalse(PadBridge.isFromController(phantom))
            assertFalse(PadBridge.isControllerKeyEvent(key(phantom, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
        }
        assertFalse(PadBridge.anyControllerConnected())
    }

    @Test fun scrcpyGamepadDoesNotHideControlsOrLoopBackIntoSteam() {
        fun xbox(external: Boolean) = device(
            InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Microsoft X-Box 360 Pad", external = external, vendor = 0x045e, product = 0x028e,
        )
        PadBridge.appMirroring = Supplier<Boolean?> { true }
        val mirrored = xbox(external = false)
        assertFalse(PadBridge.anyControllerConnected())
        assertFalse(PadBridge.isControllerKeyEvent(key(mirrored, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
        assertTrue(PadBridge.isFromController(xbox(external = true)))
        assertTrue(PadBridge.anyControllerConnected())
    }

    @Test fun aScrcpyGamepadFromAComputerWorksAlsoBesideAMirroredApp() {
        fun pad() = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Microsoft X-Box 360 Pad", external = false, vendor = 0x045e, product = 0x028e)
        val own = pad()
        assertTrue(PadBridge.isFromController(own))
        assertTrue(PadBridge.isControllerKeyEvent(key(own, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
        PadBridge.appMirroring = Supplier<Boolean?> { null }
        val mirrored = pad()
        assertFalse(PadBridge.isFromController(mirrored))
        PadBridge.appMirroring = Supplier<Boolean?> { true }
        assertFalse(PadBridge.isFromController(mirrored))
        assertTrue(PadBridge.isFromController(own))
        PadBridge.appMirroring = Supplier<Boolean?> { false }
        assertFalse(PadBridge.isFromController(mirrored))
    }

    @Test fun aGamepadFirstSeenBesideAMirroredAppWorksOnceThatAppIsClosed() {
        var now = 1000L
        var checks = 0
        PadBridge.mirrorClock = LongSupplier { now }
        PadBridge.appMirroring = Supplier<Boolean?> { checks++; true }
        val pad = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Microsoft X-Box 360 Pad", external = false, vendor = 0x045e, product = 0x028e)
        repeat(3) { assertFalse(PadBridge.isFromController(pad)) }
        assertEquals(1, checks)
        now += PadBridge.MIRROR_RECHECK_MS
        assertFalse(PadBridge.isFromController(pad))
        assertEquals(2, checks)
        PadBridge.appMirroring = Supplier<Boolean?> { false }
        now += PadBridge.MIRROR_RECHECK_MS
        assertTrue(PadBridge.isFromController(pad))
        PadBridge.appMirroring = Supplier<Boolean?> { true }
        now += PadBridge.MIRROR_RECHECK_MS
        assertTrue(PadBridge.isFromController(pad))
    }

    @Test fun anUnreadableProcessListIsNotScannedAgainForEveryEvent() {
        var now = 1000L
        var checks = 0
        PadBridge.mirrorClock = LongSupplier { now }
        PadBridge.appMirroring = Supplier<Boolean?> { checks++; null }
        val pad = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Microsoft X-Box 360 Pad", external = false, vendor = 0x045e, product = 0x028e)
        repeat(5) { assertFalse(PadBridge.isFromController(pad)) }
        assertEquals(1, checks)
        PadBridge.appMirroring = Supplier<Boolean?> { false }
        now += PadBridge.MIRROR_RECHECK_MS
        assertTrue(PadBridge.isFromController(pad))
    }

    @Test fun tritonControllersIgnoredOnlyWhenNativeTritonActive() {
        val puck = device(
            InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Steam Controller", external = true, vendor = 0x28de, product = 0x1304,
        )
        val xbox = device(
            InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Xbox Controller", external = true, vendor = 0x045e, product = 0x028e,
        )
        assertTrue(PadBridge.isTritonController(puck))
        assertFalse(PadBridge.isTritonController(xbox))
        PadBridge.setIgnoreTriton(false)
        try {
            assertTrue(PadBridge.isFromController(puck))
            assertTrue(PadBridge.isControllerKeyEvent(key(puck, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
            PadBridge.setIgnoreTriton(true)
            assertFalse(PadBridge.isFromController(puck))
            assertFalse(PadBridge.isControllerKeyEvent(key(puck, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
            assertTrue(PadBridge.isFromController(xbox))
        } finally {
            PadBridge.setIgnoreTriton(false)
        }
    }

    @Test fun homeShortcutsIgnoreHomeFromSystemKeys() {
        val gpio = device(InputDevice.SOURCE_KEYBOARD, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC, name = "gpio-keys")
        val pad = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_KEYBOARD, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC)
        assertFalse(PadBridge.isControllerKeyEvent(key(gpio, KeyEvent.KEYCODE_HOME, KeyEvent.ACTION_DOWN)))
        assertTrue(PadBridge.isControllerKeyEvent(key(pad, KeyEvent.KEYCODE_HOME, KeyEvent.ACTION_DOWN)))
        val owner = Any()
        HomeButtonShortcuts.attach(owner, { true }, { fail("system Home must not press Guide") }, {})
        try {
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                assertFalse(HomeButtonShortcuts.onKeyEvent(RuntimeEnvironment.getApplication(), key(gpio, KeyEvent.KEYCODE_HOME, action)))
            }
        } finally { HomeButtonShortcuts.detach(owner) }
    }

    @Test fun keyAndMotionOwnershipDoesNotFollowEverySourceOnTheDevice() {
        val keyboard = device(InputDevice.SOURCE_KEYBOARD, InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        val composite = device(COMPOSITE, InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        val hybrid = device(COMPOSITE, InputDevice.KEYBOARD_TYPE_ALPHABETIC, rangeSource = InputDevice.SOURCE_JOYSTICK)
        val gamepad = device(COMPOSITE or InputDevice.SOURCE_GAMEPAD, InputDevice.KEYBOARD_TYPE_ALPHABETIC)
        val joystick = device(InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE)
        val virtual = device(InputDevice.SOURCE_GAMEPAD, InputDevice.KEYBOARD_TYPE_NONE, id = -1)
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            for (device in listOf(keyboard, composite, hybrid, gamepad, joystick)) {
                assertFalse(PadBridge.isControllerKeyEvent(key(device, KeyEvent.KEYCODE_A, action)))
                assertFalse(PadBridge.isControllerKeyEvent(key(device, KeyEvent.KEYCODE_A, action, InputDevice.SOURCE_GAMEPAD)))
                assertFalse(PadBridge.isControllerKeyEvent(key(device, KeyEvent.KEYCODE_VOLUME_UP, action)))
            }
            for (code in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_HOME)) {
                for (device in listOf(keyboard, composite, hybrid)) {
                    assertFalse(PadBridge.isControllerKeyEvent(key(device, code, action)))
                    assertFalse(PadBridge.isControllerKeyEvent(key(device, code, action, InputDevice.SOURCE_DPAD)))
                }
                assertTrue(PadBridge.isControllerKeyEvent(key(gamepad, code, action)))
                assertTrue(PadBridge.isControllerKeyEvent(key(joystick, code, action)))
                assertTrue(PadBridge.isControllerKeyEvent(key(hybrid, code, action, InputDevice.SOURCE_JOYSTICK)))
            }
            for (code in listOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_MODE)) {
                assertFalse(PadBridge.isControllerKeyEvent(key(keyboard, code, action)))
                assertFalse(PadBridge.isControllerKeyEvent(key(virtual, code, action)))
                for (device in listOf(composite, hybrid, gamepad, joystick)) {
                    assertTrue(PadBridge.isControllerKeyEvent(key(device, code, action)))
                }
            }
        }
        assertNull(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A, 0, 0, 999, 0).device)
        assertFalse(PadBridge.isControllerKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A, 0, 0, 999, 0)))
        for (device in listOf(keyboard, composite, hybrid, gamepad, joystick, virtual)) {
            val motion = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_MOVE, 1,
                arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
                arrayOf(MotionEvent.PointerCoords().apply { setAxisValue(MotionEvent.AXIS_X, 0.75f) }),
                0, 0, 1f, 1f, device.id, 0, InputDevice.SOURCE_JOYSTICK, 0)
            try {
                assertSame(device, motion.device)
                assertEquals(device in listOf(composite, hybrid, gamepad, joystick), PadBridge.isControllerMotionEvent(motion))
                motion.source = InputDevice.SOURCE_MOUSE
                assertFalse(PadBridge.isControllerMotionEvent(motion))
            } finally { motion.recycle() }
        }
    }

    @Test fun onlyAxesTheDeviceReportsReplaceKeyDrivenTriggersAndDpad() {
        val js = InputDevice.SOURCE_JOYSTICK
        val sticksOnly = device(js or InputDevice.SOURCE_GAMEPAD, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC, rangeSource = js, axis = MotionEvent.AXIS_X)
        val withTrigger = device(js or InputDevice.SOURCE_GAMEPAD, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC, rangeSource = js, axis = MotionEvent.AXIS_LTRIGGER)
        val withHat = device(js or InputDevice.SOURCE_GAMEPAD, InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC, rangeSource = js, axis = MotionEvent.AXIS_HAT_Y)
        val triggers = intArrayOf(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS)
        val hat = intArrayOf(MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y)
        assertFalse(PadBridge.hasAxis(sticksOnly, js, *triggers))
        assertFalse(PadBridge.hasAxis(sticksOnly, js, *hat))
        assertTrue(PadBridge.hasAxis(withTrigger, js, *triggers))
        assertFalse(PadBridge.hasAxis(withTrigger, js, *hat))
        assertTrue(PadBridge.hasAxis(withHat, js, *hat))
        assertFalse(PadBridge.hasAxis(null, js, *hat))
    }

    @Test fun stylusAndTouchscreenJoystickNodesDoNotCountAsControllers() {
        val xiaomiStylus = device(
            sources = InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_TOUCHSCREEN or
                InputDevice.SOURCE_STYLUS or InputDevice.SOURCE_JOYSTICK,
            type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC,
            name = "Xiaomi_Touch_Stylus_Input_0_1",
            external = false,
            motionRanges = listOf(
                MotionEvent.AXIS_X to (InputDevice.SOURCE_TOUCHSCREEN or InputDevice.SOURCE_STYLUS),
                MotionEvent.AXIS_Y to (InputDevice.SOURCE_TOUCHSCREEN or InputDevice.SOURCE_STYLUS),
                MotionEvent.AXIS_LTRIGGER to InputDevice.SOURCE_JOYSTICK,
                MotionEvent.AXIS_BRAKE to InputDevice.SOURCE_JOYSTICK,
            ),
        )
        val stylusOnly = device(
            sources = InputDevice.SOURCE_STYLUS or InputDevice.SOURCE_JOYSTICK,
            type = InputDevice.KEYBOARD_TYPE_NONE,
        )
        val bluetoothStylus = device(
            sources = InputDevice.SOURCE_BLUETOOTH_STYLUS or InputDevice.SOURCE_JOYSTICK,
            type = InputDevice.KEYBOARD_TYPE_NONE,
        )
        val touchscreenOnly = device(
            sources = InputDevice.SOURCE_TOUCHSCREEN or InputDevice.SOURCE_JOYSTICK,
            type = InputDevice.KEYBOARD_TYPE_NONE,
        )
        for (digitizer in listOf(xiaomiStylus, stylusOnly, bluetoothStylus, touchscreenOnly)) {
            assertFalse(digitizer.isVirtual)
            assertFalse(PadBridge.isFromController(digitizer))
            assertFalse(PadBridge.isControllerKeyEvent(key(digitizer, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
            assertFalse(PadBridge.isControllerKeyEvent(key(digitizer, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN)))
            assertFalse(PadBridge.isControllerKeyEvent(key(digitizer, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.ACTION_DOWN, InputDevice.SOURCE_JOYSTICK)))
            val motion = joystickMotion(digitizer)
            try {
                assertFalse(PadBridge.isControllerMotionEvent(motion))
            } finally { motion.recycle() }
        }
        assertFalse(PadBridge.anyControllerConnected())
    }

    @Test fun genuineControllersWithPointerOrDigitizerSourcesStillCount() {
        val gamepadWithTouchscreen = device(
            sources = InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_TOUCHSCREEN,
            type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC,
        )
        val gamepadWithStylus = device(
            sources = InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_STYLUS,
            type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC,
        )
        val gamepadWithTouchpad = device(
            sources = InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_TOUCHPAD,
            type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC,
        )
        val gamepadWithMouse = device(
            sources = InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_MOUSE,
            type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC,
        )
        val joystickWithMouse = device(
            sources = InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_MOUSE,
            type = InputDevice.KEYBOARD_TYPE_NONE,
        )
        val joystickWithTouchpad = device(
            sources = InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_TOUCHPAD,
            type = InputDevice.KEYBOARD_TYPE_NONE,
        )
        for (pad in listOf(
            gamepadWithTouchscreen,
            gamepadWithStylus,
            gamepadWithTouchpad,
            gamepadWithMouse,
            joystickWithMouse,
            joystickWithTouchpad,
        )) {
            assertTrue(PadBridge.isFromController(pad))
            assertTrue(PadBridge.isControllerKeyEvent(key(pad, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.ACTION_DOWN)))
            val motion = joystickMotion(pad)
            try {
                assertTrue(PadBridge.isControllerMotionEvent(motion))
            } finally { motion.recycle() }
        }
        assertTrue(PadBridge.anyControllerConnected())
    }

    private fun joystickMotion(device: InputDevice): MotionEvent {
        val motion = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_MOVE, 1,
            arrayOf(MotionEvent.PointerProperties().apply { id = 0 }),
            arrayOf(MotionEvent.PointerCoords().apply { setAxisValue(MotionEvent.AXIS_X, 0.75f) }),
            0, 0, 1f, 1f, device.id, 0, InputDevice.SOURCE_JOYSTICK, 0)
        assertSame(device, motion.device)
        return motion
    }

    private fun key(device: InputDevice, code: Int, action: Int, source: Int = InputDevice.SOURCE_KEYBOARD): KeyEvent {
        val event = KeyEvent(0L, 0L, action, code, 0, 0, device.id, 0, 0, source)
        assertSame(device, event.device)
        return event
    }

    private var nextId = 10

    @Test fun aSeparateTouchpadNodeMatchesItsControllerByIdentityNotDescriptor() {
        val pad = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Wireless Controller", vendor = 0x054c, product = 0x0ce6)
        val touchpad = device(InputDevice.SOURCE_TOUCHPAD, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Wireless Controller Touchpad", vendor = 0x054c, product = 0x0ce6)
        assertNotEquals(pad.descriptor, touchpad.descriptor)
        assertTrue(PadBridge.sameControllerFamily(touchpad, pad))
    }

    @Test fun unrelatedTouchpadsKeepTheMouseClick() {
        val pad = device(InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Wireless Controller", vendor = 0x054c, product = 0x0ce6)
        val laptop = device(InputDevice.SOURCE_TOUCHPAD, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Laptop Touchpad", vendor = 0x04f3, product = 0x0001)
        val otherPad = device(InputDevice.SOURCE_TOUCHPAD, InputDevice.KEYBOARD_TYPE_NONE,
            name = "Other Controller Touchpad", vendor = 0x054c, product = 0x0ce6)
        assertFalse(PadBridge.sameControllerFamily(laptop, pad))
        assertFalse(PadBridge.sameControllerFamily(otherPad, pad))
    }

    private fun device(sources: Int, type: Int, keys: IntArray = intArrayOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_DPAD_UP),
        rangeSource: Int? = null, axis: Int = MotionEvent.AXIS_X, id: Int = nextId++, name: String = "routing fixture $id",
        external: Boolean = true, vendor: Int = 0, product: Int = 0,
        motionRanges: List<Pair<Int, Int>> = emptyList()): InputDevice {
        val builder = InputDeviceBuilder.newBuilder().setId(id).setName(name)
            .setDescriptor("routing-$id").setExternal(external).setVendorId(vendor).setProductId(product)
            .setSources(sources).setKeyboardType(type)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD))
        if (rangeSource != null) builder.addMotionRange(axis, rangeSource, -1f, 1f, 0f, 0f, 0f)
        for ((rangeAxis, source) in motionRanges) builder.addMotionRange(rangeAxis, source, -1f, 1f, 0f, 0f, 0f)
        val device = builder.build()
        val manager = RuntimeEnvironment.getApplication().getSystemService(InputManager::class.java)
        shadowOf(manager).addInputDevice(device)
        shadowOf(manager).addInputDeviceKeys(id, keys)
        assertSame(device, InputDevice.getDevice(id))
        assertEquals(sources, device.sources)
        assertEquals(type, device.keyboardType)
        return device
    }

    private companion object { const val COMPOSITE = 0x1002313 }

    @Implements(KeyEvent::class)
    class RegisteredKeyEvent : ShadowKeyEvent() {
        @RealObject private lateinit var event: KeyEvent
        @Implementation override fun getDevice(): InputDevice? {
            if (lookupsLeft == 0) return null
            if (lookupsLeft > 0) lookupsLeft--
            return Shadow.directlyOn(event as InputEvent, InputEvent::class.java, "getDevice")
        }

        companion object { @JvmField var lookupsLeft = -1 }
    }

    @Implements(MotionEvent::class)
    class RegisteredMotionEvent : ShadowMotionEvent() {
        @RealObject private lateinit var event: MotionEvent
        @Implementation override fun getDevice(): InputDevice? {
            if (lookupsLeft == 0) return null
            if (lookupsLeft > 0) lookupsLeft--
            return Shadow.directlyOn(event as InputEvent, InputEvent::class.java, "getDevice")
        }

        companion object { @JvmField var lookupsLeft = -1 }
    }
}
