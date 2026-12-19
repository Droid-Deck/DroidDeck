package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GuestKeysTest {
    @Test fun hardwareKeyDownCarriesBothLockStates() {
        assertEquals(GuestKeys.Locks(false, false), GuestKeys.physicalLocks(key()))
        assertEquals(GuestKeys.Locks(true, false), GuestKeys.physicalLocks(key(meta = KeyEvent.META_CAPS_LOCK_ON)))
        assertEquals(GuestKeys.Locks(false, true), GuestKeys.physicalLocks(key(meta = KeyEvent.META_NUM_LOCK_ON)))
        assertEquals(GuestKeys.Locks(true, true), GuestKeys.physicalLocks(key(
            meta = KeyEvent.META_CAPS_LOCK_ON or KeyEvent.META_NUM_LOCK_ON or KeyEvent.META_SHIFT_ON,
        )))
    }

    @Test fun onlyNewPhysicalKeyboardPressesSynchronizeLocks() {
        listOf(
            key(action = KeyEvent.ACTION_UP),
            key(repeat = 1),
            key(device = -1),
            key(scan = 0),
            key(flags = KeyEvent.FLAG_SOFT_KEYBOARD),
            key(source = InputDevice.SOURCE_GAMEPAD),
            key(code = KeyEvent.KEYCODE_CAPS_LOCK, scan = 58),
            key(code = KeyEvent.KEYCODE_NUM_LOCK, scan = 69),
        ).forEach { assertNull(it.toString(), GuestKeys.physicalLocks(it)) }
        assertEquals(69, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_NUM_LOCK))
    }

    @Test
    @Config(shadows = [NumpadDigit::class])
    fun physicalKeypadKeepsItsScanCodeWhenTheGuestSynchronizesNumLock() {
        val physical = mutableListOf<Pair<Int, Boolean>>()
        val fallback = mutableListOf<Pair<Int, Boolean>>()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = key(action = action, code = KeyEvent.KEYCODE_NUMPAD_1, scan = 79, meta = KeyEvent.META_NUM_LOCK_ON)
            assertTrue(GuestKeys.send(event, preferKeypadScanCode = true) { code, down -> physical += code to down })
            assertTrue(GuestKeys.send(event) { code, down -> fallback += code to down })
        }
        assertEquals(listOf(79 to true, 79 to false), physical)
        assertEquals(listOf(2 to true, 2 to false), fallback)
    }

    @Implements(KeyEvent::class)
    class NumpadDigit {
        @Implementation fun getUnicodeChar() = '1'.code
    }

    private fun key(
        action: Int = KeyEvent.ACTION_DOWN,
        code: Int = KeyEvent.KEYCODE_A,
        repeat: Int = 0,
        meta: Int = 0,
        device: Int = 43,
        scan: Int = 30,
        flags: Int = 0,
        source: Int = InputDevice.SOURCE_KEYBOARD,
    ) = KeyEvent(10, 20, action, code, repeat, meta, device, scan, flags, source)

    @Test fun hardwareEscapeBypassesBackMenuAndReachesGuestWithMatchingRelease() {
        val taps = mutableListOf<Boolean>()
        val menu = BackQamInput({}, taps::add)
        val guest = mutableListOf<Pair<Int, Boolean>>()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(10, 20, action, KeyEvent.KEYCODE_BACK, 0,
                KeyEvent.META_SHIFT_ON, 43, 1, 0, InputDevice.SOURCE_KEYBOARD)
            val normalized = GuestKeys.normalizeKeyboardEscape(event)
            assertEquals(KeyEvent.KEYCODE_ESCAPE, normalized.keyCode)
            assertEquals(event.action, normalized.action)
            assertEquals(event.metaState, normalized.metaState)
            assertEquals(event.deviceId, normalized.deviceId)
            assertEquals(event.scanCode, normalized.scanCode)
            assertEquals(event.source, normalized.source)
            assertFalse(menu.onKeyEvent(normalized, true))
            assertTrue(GuestKeys.send(normalized) { code, down -> guest += code to down })
        }
        assertEquals(listOf(1 to true, 1 to false), guest)
        assertTrue(taps.isEmpty())
    }

    @Test fun navigationBackAndOtherPhysicalBackKeysAreUnchanged() {
        for (scan in listOf(0, 158)) {
            val event = KeyEvent(10, 20, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK,
                0, 0, 43, scan, 0, InputDevice.SOURCE_KEYBOARD)
            assertSame(event, GuestKeys.normalizeKeyboardEscape(event))
        }
    }

    @Test fun softControlTextMapsToEditingKeys() {
        assertArrayEquals(intArrayOf(28, 28, 14, 111, 15), GuestKeys.softControlKeys("\r\n\b\u007f\t"))
    }

    @Test fun textWithAnyPrintableCharacterIsNotSoftControl() {
        for (text in listOf("", "a", "line\n", "\b中", " ")) assertNull(GuestKeys.softControlKeys(text))
    }

    @Test fun normalizedEscapePreservesRepeatAndCancellation() {
        val event = KeyEvent(10, 20, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK,
            3, 0, 43, 1, KeyEvent.FLAG_CANCELED, InputDevice.SOURCE_KEYBOARD)
        val normalized = GuestKeys.normalizeKeyboardEscape(event)
        assertEquals(event.repeatCount, normalized.repeatCount)
        assertEquals(event.flags, normalized.flags)
        assertEquals(event.downTime, normalized.downTime)
        assertEquals(event.eventTime, normalized.eventTime)
    }
}
