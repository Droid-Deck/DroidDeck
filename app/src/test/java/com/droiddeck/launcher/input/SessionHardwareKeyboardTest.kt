package com.droiddeck.launcher.input

import android.hardware.input.InputManager
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.CompositorHost
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [SessionHardwareKeyboardTest.CompositorShadow::class])
class SessionHardwareKeyboardTest {
    private lateinit var activity: SessionActivity
    private lateinit var keyboard: KeyboardHost
    private var previousStarted = false

    @Before fun setUp() {
        previousStarted = ReflectionHelpers.getStaticField<Boolean>(CompositorHost::class.java, "started")
        ReflectionHelpers.setStaticField(CompositorHost::class.java, "started", true)
        CompositorShadow.keys.clear()
        CompositorShadow.orderedKeys.clear()
        CompositorShadow.texts.clear()
        CompositorShadow.recipients.clear()
        CompositorShadow.recipientGeneration = 0
        activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        addKeyboardDevice(42)
        keyboard = KeyboardHost(activity, { true }, { text, recipient, _, _ ->
            WaylandCompositor.textInputCommit(text, recipient)
        })
        ReflectionHelpers.setField(activity, "keyboard", keyboard)
        ReflectionHelpers.setField(activity, "guestTextInputActive", false)
        ReflectionHelpers.setField(activity, "windowFocusProvider", { _: android.view.View? -> true })
    }

    @After fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setStaticField(CompositorHost::class.java, "started", previousStarted)
    }

    @Test fun physicalTypingGoesThroughTheAndroidKeyboardWhileItIsShown() {
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        assertEquals(listOf("a"), CompositorShadow.texts)
        assertTrue("physical typing must not reach the guest as key events", CompositorShadow.keys.isEmpty())
        assertTrue("physical typing must not take the IME key route", CompositorShadow.orderedKeys.isEmpty())
    }

    @Test fun builtInZeroDeviceKeyboardRoutesThroughAndroidKeyboard() {
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 0)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 0)))

        assertEquals(listOf("a"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun physicalKeyUsesGuestKeyEventsWhenTheAndroidKeyboardIsHidden() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
    }

    @Test fun physicalKeyKeepsTheGuestRouteWhileTextDeliveryIsUnavailable() {
        showAndroidKeyboard(delivery = false)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
    }

    @Test fun physicalEditingKeysWhileShownTypeThroughTheAndroidKeyboard() {
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))

        assertEquals(listOf("\b", "\r"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun physicalShortcutAndNavigationKeysKeepTheirGuestRoute() {
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(
            physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)))
        assertTrue(activity.dispatchKeyEvent(
            physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertTrue(CompositorShadow.keys.isNotEmpty())
    }

    @Test fun guestRoutedPressKeepsItsRouteWhenModifiersChangeDuringRepeat() {
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(
            physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
    }

    @Test fun keyboardShownDuringHeldGuestPressKeepsGuestRoute() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W)))
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, repeat = 1)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W)))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertEquals(listOf(17 to 1, 17 to 0), CompositorShadow.keys)
    }

    @Test fun keyboardHiddenDuringHeldTextPressKeepsTextRoute() {
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        keyboard.hide()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        assertEquals(listOf("a"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun deviceRemovalForgetsOnlyItsOwnPresses() {
        addKeyboardDevice(43)
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 42)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 43)))
        assertEquals(listOf("a", "a"), CompositorShadow.texts)

        val listener = ReflectionHelpers.getField<InputManager.InputDeviceListener>(activity, "deviceListener")
        listener.onInputDeviceRemoved(42)
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 43)))
        keyboard.hide()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 42, downTime = 100L)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 42, downTime = 100L)))

        assertEquals(listOf("a", "a"), CompositorShadow.texts)
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
    }

    @Test fun imeTypedCharacterStillTakesTheOrderedGuestKeyRoute() {
        showAndroidKeyboard()

        val down = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, 0,
            -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 0, 0,
            -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
        assertTrue(activity.dispatchImeKeyEvent(down))
        assertTrue(activity.dispatchImeKeyEvent(up))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertEquals(listOf("30:1", "30:0"), CompositorShadow.orderedKeys)
    }

    @Test fun secondPhysicalKeyWhileGuestHoldsItRawIsSuppressed() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, deviceId = 42)))
        assertEquals(listOf(28 to 1), CompositorShadow.keys)
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, deviceId = 43)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, deviceId = 43, repeat = 1)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, deviceId = 43)))

        assertTrue("a second text tap must not release the raw hold", CompositorShadow.texts.isEmpty())
        assertEquals(listOf(28 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, deviceId = 42)))
        assertEquals(listOf(28 to 1, 28 to 0), CompositorShadow.keys)
    }

    @Test fun secondPrintableKeyWhileGuestHoldsItRawIsSuppressed() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 42)))
        showAndroidKeyboard()

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 43)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 43)))

        assertTrue("a duplicate text tap must not release the raw hold", CompositorShadow.texts.isEmpty())
        assertEquals(listOf(30 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 42)))
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
    }

    @Test fun forgettingSecondScreenHostStopsItsHeldPress() {
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)

        activity.forgetHardwareHost(keyboard)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun releaseHeldKeysSwallowsLateTextAndRawUps() {
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)

        ReflectionHelpers.callInstanceMethod<Unit>(activity, "releaseHeldKeys")
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun releaseHeldKeysSwallowsLateUpForRawHold() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W)))
        assertEquals(listOf(17 to 1), CompositorShadow.keys)

        ReflectionHelpers.callInstanceMethod<Unit>(activity, "releaseHeldKeys")
        assertEquals(listOf(17 to 1, 17 to 0), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W)))
        assertEquals(listOf(17 to 1, 17 to 0), CompositorShadow.keys)
    }

    @Test fun waylandTextInputStateReplaysWhenListenerRegisters() {
        reportWaylandTextInput(true)
        val seen = mutableListOf<Boolean>()
        val listener = WaylandCompositor.TextInputListener { enabled, _, _, _, _, _ -> seen += enabled }
        WaylandCompositor.setTextInputListener(listener)
        try {
            assertEquals(listOf(true), seen)
            WaylandCompositor.resetTextInputState()
            val afterReset = mutableListOf<Boolean>()
            val resetListener = WaylandCompositor.TextInputListener { enabled, _, _, _, _, _ -> afterReset += enabled }
            WaylandCompositor.setTextInputListener(resetListener)
            try {
                assertTrue("a reset cache must not replay an old session state", afterReset.isEmpty())
            } finally {
                WaylandCompositor.clearTextInputListener(resetListener)
            }
        } finally {
            WaylandCompositor.clearTextInputListener(listener)
            val activityListener = ReflectionHelpers.getField<WaylandCompositor.TextInputListener>(
                activity, "guestTextInputListener")
            WaylandCompositor.setTextInputListener(activityListener)
            reportWaylandTextInput(false)
        }
    }

    private fun reportWaylandTextInput(enabled: Boolean) {
        val method = WaylandCompositor::class.java.getDeclaredMethod(
            "onTextInput",
            Boolean::class.javaPrimitiveType!!,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        method.isAccessible = true
        method.invoke(null, enabled, "guest", 1, 2, 3, 4)
    }

    @Test fun deviceRemovalReleasesItsRawGuestKey() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 42)))
        assertEquals(listOf(30 to 1), CompositorShadow.keys)

        val listener = ReflectionHelpers.getField<InputManager.InputDeviceListener>(activity, "deviceListener")
        listener.onInputDeviceRemoved(42)
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)

        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, deviceId = 42, downTime = 100L)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, deviceId = 42, downTime = 100L)))
        assertEquals(listOf("a"), CompositorShadow.texts)
    }

    @Test fun physicalTypingCarriesThePressRecipientToTheCompositor() {
        showAndroidKeyboard()
        CompositorShadow.recipientGeneration = 5
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))

        assertEquals(listOf("a"), CompositorShadow.texts)
        assertEquals(listOf(5), CompositorShadow.recipients)
    }

    @Test fun physicalRepeatAfterTheGuestRecipientChangesIsDropped() {
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)

        CompositorShadow.recipientGeneration = 7
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertTrue("a repeat cannot follow the press to another guest recipient", CompositorShadow.texts == listOf("a"))

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun duplicateDownKeepsOriginalPressUntilRelease() {
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertEquals(listOf("a"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun duplicateRawDownKeepsGuestHoldUntilRelease() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W)))
        assertEquals(listOf(17 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W)))
        assertEquals(listOf(17 to 1, 17 to 0), CompositorShadow.keys)
    }

    @Test fun otherOwnerHoldKeepsGuestKeyAndPhysicalOwnerAdds() {
        showAndroidKeyboard()
        val heldKeys = ReflectionHelpers.getField<HeldInput>(activity, "heldKeys")
        heldKeys.set(4, 30, true)
        assertEquals(listOf(30 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, repeat = 1)))
        assertEquals(listOf(30 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
        assertEquals(listOf(30 to 1), CompositorShadow.keys)

        heldKeys.set(4, 30, false)
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
        assertTrue(CompositorShadow.texts.isEmpty())
    }

    @Test fun detachedUnfocusedWindowKeepsGuestRoute() {
        showAndroidKeyboard()
        ReflectionHelpers.setField(activity, "windowFocusProvider", null)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))

        assertTrue(CompositorShadow.texts.isEmpty())
        assertEquals(listOf(30 to 1, 30 to 0), CompositorShadow.keys)
    }

    @Test fun freshDownAfterAMissedReleaseFreesTheEarlierHold() {
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, downTime = 100L)))
        assertEquals(listOf(17 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, downTime = 200L)))
        assertEquals(listOf(17 to 1, 17 to 0, 17 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W, downTime = 100L)))
        assertEquals("a late release must not end the newer hold", listOf(17 to 1, 17 to 0, 17 to 1), CompositorShadow.keys)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W, downTime = 200L)))
        assertEquals(listOf(17 to 1, 17 to 0, 17 to 1, 17 to 0), CompositorShadow.keys)
    }

    @Test fun freshDownAfterAMissedReleaseStartsANewTextPress() {
        showAndroidKeyboard()
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, downTime = 100L)))
        assertEquals(listOf("a"), CompositorShadow.texts)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, downTime = 200L)))
        assertEquals(listOf("a", "a"), CompositorShadow.texts)

        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, downTime = 100L)))
        assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, downTime = 200L)))
        assertEquals(listOf("a", "a"), CompositorShadow.texts)
        assertTrue(CompositorShadow.keys.isEmpty())
    }

    @Test fun rightCtrlSharesGuestOwnershipWithLeftCtrlInDesktopMode() {
        val previousMode = SessionState.mode
        SessionState.mode = SessionService.MODE_DESKTOP
        try {
            assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, deviceId = 42)))
            assertEquals(listOf(29 to 1), CompositorShadow.keys)

            assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_RIGHT, deviceId = 43)))
            assertEquals(listOf(29 to 1), CompositorShadow.keys)

            val listener = ReflectionHelpers.getField<InputManager.InputDeviceListener>(activity, "deviceListener")
            listener.onInputDeviceRemoved(43)
            assertEquals("removing the second keyboard must not release the first hold", listOf(29 to 1), CompositorShadow.keys)

            assertTrue(activity.dispatchKeyEvent(physical(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, deviceId = 42)))
            assertEquals(listOf(29 to 1, 29 to 0), CompositorShadow.keys)
        } finally {
            SessionState.mode = previousMode
        }
    }

    private fun addKeyboardDevice(id: Int) {
        val device = InputDeviceBuilder.newBuilder().setId(id).setName("Test keyboard $id")
            .setDescriptor("test-keyboard-$id").setExternal(true).setSources(InputDevice.SOURCE_KEYBOARD)
            .setKeyboardType(InputDevice.KEYBOARD_TYPE_ALPHABETIC).build()
        shadowOf(activity.getSystemService(InputManager::class.java)).addInputDevice(device)
    }

    private fun showAndroidKeyboard(delivery: Boolean = true) {
        keyboard.show()
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setField(keyboard, "imeShowing", true)
        if (delivery) ReflectionHelpers.setField(activity, "guestTextInputActive", true)
    }

    private fun physical(action: Int, keyCode: Int, metaState: Int = 0, repeat: Int = 0, deviceId: Int = 42,
                          downTime: Long = 0L) =
        KeyEvent(downTime, downTime, action, keyCode, repeat, metaState, deviceId, 0, 0, InputDevice.SOURCE_KEYBOARD)

    @Implements(value = WaylandCompositor::class, isInAndroidSdk = false)
    class CompositorShadow {
        companion object {
            val keys = mutableListOf<Pair<Int, Int>>()
            val orderedKeys = mutableListOf<String>()
            val texts = mutableListOf<String>()
            val recipients = mutableListOf<Int>()
            var recipientGeneration = 0
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun nativeSendKey(code: Int, value: Int) { keys += code to value }
            @JvmStatic @Implementation fun nativeSendKeyOrdered(code: Int, value: Int) { orderedKeys += "$code:$value" }
            @JvmStatic @Implementation fun textInputCommit(text: String) { texts += text }
            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int) {
                texts += text
                recipients += generation
            }
            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int, batch: Int) {
                texts += text
                recipients += generation
            }
            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int, batch: Int, hardware: Boolean) {
                texts += text
                recipients += generation
            }
            @JvmStatic @Implementation fun textInputCommit(text: String, generation: Int, targetEpoch: Int,
                                                           batch: Int, hardware: Boolean) {
                texts += text
                recipients += generation
            }
            @JvmStatic @Implementation fun textInputGeneration(): Int = recipientGeneration
            @JvmStatic @Implementation fun textInputTargetLive(): Boolean = true
            @JvmStatic @Implementation fun textInputTargetEpoch(): Int = 0
        }
    }
}
