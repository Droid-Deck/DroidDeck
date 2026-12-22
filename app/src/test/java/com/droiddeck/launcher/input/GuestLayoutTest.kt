package com.droiddeck.launcher.input

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GuestLayoutTest {
    @After fun reset() {
        GuestLayout.active = null
    }

    @Test fun publishingALayoutMakesItActiveOnlyWithItsSymbolsWritten() {
        val dir = java.nio.file.Files.createTempDirectory("layout").toFile()
        val layout = german().build()!!
        assertSame(layout, GuestLayout.publish(layout, dir))
        assertSame(layout, GuestLayout.active)
        assertEquals(layout.symbols, File(dir, "xkb/symbols/${GuestLayout.NAME}").readText())
        val blocked = File(dir, "blocked").apply { writeText("") }
        assertNull(GuestLayout.publish(layout, blocked))
        assertNull(GuestLayout.active)
        GuestLayout.active = layout
        assertNull(GuestLayout.publish(null, dir))
        assertNull(GuestLayout.active)
    }

    private class Layout(val remap: Map<Int, Int>, val chars: Map<Int, IntArray>) {
        fun keyCodeAt(location: Int) = remap[location] ?: location
        fun charOf(keyCode: Int, meta: Int): Int {
            val levels = chars[keyCode] ?: return 0
            val shift = meta and KeyEvent.META_SHIFT_ON != 0
            val ralt = meta and KeyEvent.META_ALT_RIGHT_ON != 0
            return levels[(if (shift) 1 else 0) + (if (ralt) 2 else 0)]
        }
        fun build(deviceId: Int = 7) = GuestLayout.build(deviceId, null, ::keyCodeAt, charOf = ::charOf)
    }

    private fun us(): MutableMap<Int, IntArray> {
        val chars = HashMap<Int, IntArray>()
        for (c in 'a'..'z') chars[EvdevKeys.keycodeForChar(c.code)] = intArrayOf(c.code, c.uppercaseChar().code, 0, 0)
        val plain = "1234567890-=[]\\;',./`"
        val shifted = "!@#$%^&*()_+{}|:\"<>?~"
        plain.forEachIndexed { i, c -> chars[EvdevKeys.keycodeForChar(c.code)] = intArrayOf(c.code, shifted[i].code, 0, 0) }
        chars[KeyEvent.KEYCODE_PLUS] = intArrayOf('+'.code, 0, 0, 0)
        return chars
    }

    private fun german(): Layout {
        val chars = us()
        chars[KeyEvent.KEYCODE_Q] = intArrayOf('q'.code, 'Q'.code, '@'.code, 0)
        chars[KeyEvent.KEYCODE_LEFT_BRACKET] = intArrayOf(0xfc, 0xdc, 0, 0)
        chars[KeyEvent.KEYCODE_EQUALS] = intArrayOf(0xb4 or KeyCharacterMap.COMBINING_ACCENT, 0x2cb or KeyCharacterMap.COMBINING_ACCENT, 0, 0)
        chars[KeyEvent.KEYCODE_2] = intArrayOf('2'.code, '"'.code, 0xb2, 0)
        chars[KeyEvent.KEYCODE_8] = intArrayOf('8'.code, '('.code, '['.code, 0)
        chars[KeyEvent.KEYCODE_PLUS] = intArrayOf('<'.code, '>'.code, '|'.code, 0)
        chars[KeyEvent.KEYCODE_GRAVE] = intArrayOf(0x2c6 or KeyCharacterMap.COMBINING_ACCENT, 0xb0, 0, 0)
        val remap = mapOf(KeyEvent.KEYCODE_Y to KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_Z to KeyEvent.KEYCODE_Y)
        return Layout(remap, chars)
    }

    private fun event(action: Int, keyCode: Int, deviceId: Int, meta: Int = 0) =
        KeyEvent(10, 20, action, keyCode, 0, meta, deviceId, 0, 0, InputDevice.SOURCE_KEYBOARD)

    @Test fun usKeyboardsKeepTheSessionKeymap() {
        assertNull(Layout(emptyMap(), us()).build())
    }

    private fun unsetKeyboard(): MutableMap<Int, IntArray> {
        val chars = us()
        chars[KeyEvent.KEYCODE_C] = intArrayOf('c'.code, 'C'.code, 0xe7, 0xc7)
        chars[KeyEvent.KEYCODE_E] = intArrayOf('e'.code, 'E'.code, 0xb4 or KeyCharacterMap.COMBINING_ACCENT, 0xb4 or KeyCharacterMap.COMBINING_ACCENT)
        return chars
    }

    @Test fun aKeyboardWithoutALayoutKeepsTheSessionKeymap() {
        val unset = Layout(emptyMap(), unsetKeyboard())
        assertNull(GuestLayout.build(7, null, unset::keyCodeAt, unset::charOf, unset::charOf))
    }

    @Test fun aLayoutWithItsOwnRightAltCharactersIsUsed() {
        val unset = Layout(emptyMap(), unsetKeyboard())
        val chosen = Layout(emptyMap(), unsetKeyboard().apply { put(KeyEvent.KEYCODE_Q, intArrayOf('q'.code, 'Q'.code, 0xe4, 0xc4)) })
        val symbols = GuestLayout.build(7, null, chosen::keyCodeAt, unset::charOf, chosen::charOf)!!.symbols
        assertTrue(symbols, symbols.contains("key <AD01> { [ 0x71, 0x51, 0xe4, 0xc4 ] };"))
        assertTrue(symbols, symbols.contains("key <AC03> { [ 0x64, 0x44 ] };"))
        assertTrue(symbols, symbols.contains("include \"level3(ralt_switch)\""))
    }

    @Test fun layoutCharactersLandOnTheirPhysicalKeys() {
        val layout = german().build()!!
        val symbols = layout.symbols
        assertTrue(symbols, symbols.contains("key <AD06> { [ 0x7a, 0x5a ] };"))
        assertTrue(symbols, symbols.contains("key <AB01> { [ 0x79, 0x59 ] };"))
        assertTrue(symbols, symbols.contains("key <AD11> { [ 0xfc, 0xdc ] };"))
        assertTrue(symbols, symbols.contains("key <AD01> { [ 0x71, 0x51, 0x40 ] };"))
        assertTrue(symbols, symbols.contains("key <AE12> { [ dead_acute, dead_grave ] };"))
        assertTrue(symbols, symbols.contains("key <TLDE> { [ dead_circumflex, 0xb0 ] };"))
        assertFalse(symbols, symbols.contains("[  ]"))
        assertTrue(symbols, symbols.contains("key <LSGT> { [ 0x3c, 0x3e, 0x7c ] };"))
        assertTrue(symbols, symbols.contains("include \"level3(ralt_switch)\""))
        assertFalse(symbols, symbols.contains(":2\""))
        assertEquals(21, layout.position(KeyEvent.KEYCODE_Z))
        assertEquals(44, layout.position(KeyEvent.KEYCODE_Y))
        assertEquals(86, layout.position(KeyEvent.KEYCODE_PLUS))
    }

    @Test fun aKeyMovedOffItsUsSpotTakesTheExtraKey() {
        val chars = us()
        chars[KeyEvent.KEYCODE_POUND] = intArrayOf('#'.code, '~'.code, 0, 0)
        val layout = Layout(mapOf(KeyEvent.KEYCODE_BACKSLASH to KeyEvent.KEYCODE_POUND), chars).build()!!
        assertEquals(43, layout.position(KeyEvent.KEYCODE_POUND))
        assertEquals(86, layout.position(KeyEvent.KEYCODE_BACKSLASH))
        assertTrue(layout.symbols, layout.symbols.contains("key <LSGT> { [ 0x5c, 0x7c ] };"))
    }

    @Test fun nonLatinLayoutsKeepLatinShortcutsInASecondGroup() {
        val chars = us()
        chars[KeyEvent.KEYCODE_Q] = intArrayOf(0x439, 0x419, 0, 0)
        chars[KeyEvent.KEYCODE_A] = intArrayOf(0x444, 0x424, 0, 0)
        for (c in "WERTYUIOPSDFGHJKLZXCVBNM") chars[KeyEvent.KEYCODE_A + (c - 'A')] = intArrayOf(0x430 + (c - 'A'), 0x410 + (c - 'A'), 0, 0)
        val symbols = Layout(emptyMap(), chars).build()!!.symbols
        assertTrue(symbols, symbols.contains("key <AD01> { [ 0x1000439, 0x1000419 ] };"))
        assertTrue(symbols, symbols.contains("include \"us(basic):2\""))
        assertFalse(symbols, symbols.contains("level3"))
    }

    @Test fun theLayoutKeyboardSendsPhysicalPositions() {
        val layout = german().build(deviceId = 7)!!
        GuestLayout.active = layout
        val sent = mutableListOf<Pair<Int, Boolean>>()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 7)) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Z, 7)) { c, d -> sent += c to d })
        assertEquals(listOf(21 to true, 21 to false), sent)
    }

    @Test fun otherKeyboardsTypeTheirCharacterOnTheLayout() {
        GuestLayout.active = german().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val virtual = KeyCharacterMap.VIRTUAL_KEYBOARD
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Y, virtual)) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Y, virtual)) { c, d -> sent += c to d })
        assertEquals(listOf(44 to true, 44 to false), sent)
        sent.clear()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_LEFT_BRACKET, virtual)) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_LEFT_BRACKET, virtual)) { c, d -> sent += c to d })
        assertEquals(listOf(100 to true, 9 to true, 100 to false, 9 to false), sent)
    }

    @Test fun aReleaseUndoesWhatItsPressSentEvenAfterShiftLifts() {
        GuestLayout.active = german().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val virtual = KeyCharacterMap.VIRTUAL_KEYBOARD
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_9, virtual, shift)) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_9, virtual)) { c, d -> sent += c to d })
        assertEquals(listOf(42 to true, 9 to true, 42 to false, 9 to false), sent)
    }

    @Test fun aSecondKeyboardKeepsItsOwnHeldShift() {
        GuestLayout.active = german().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Y, 9, shift)) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Y, 9, shift)) { c, d -> sent += c to d })
        assertEquals(listOf(44 to true, 44 to false), sent)
        sent.clear()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_2, 9, shift)) { c, d -> sent += c to d })
        assertEquals(listOf(42 to false, 100 to true, 16 to true, 100 to false, 42 to true), sent)
    }

    @Test fun capsLockOnASecondKeyboardIsLeftToTheGuest() {
        GuestLayout.active = german().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Y, 9, KeyEvent.META_CAPS_LOCK_ON)) { c, d -> sent += c to d })
        assertEquals(listOf(44 to true), sent)
    }

    private fun russian(): Layout {
        val chars = us()
        chars[KeyEvent.KEYCODE_Q] = intArrayOf(0x439, 0x419, 0, 0)
        chars[KeyEvent.KEYCODE_A] = intArrayOf(0x444, 0x424, 0, 0)
        for (c in "WERTYUIOPSDFGHJKLZXCVBNM") chars[KeyEvent.KEYCODE_A + (c - 'A')] = intArrayOf(0x430 + (c - 'A'), 0x410 + (c - 'A'), 0, 0)
        return Layout(emptyMap(), chars)
    }

    @Test fun aHeldKeyRepeatsOnlyWhatItSentAsText() {
        GuestLayout.active = russian().build(deviceId = 7)!!
        val text = mutableListOf<String>()
        fun repeat(keyCode: Int, meta: Int = 0) = GuestKeys.repeatText(
            KeyEvent(10, 30, KeyEvent.ACTION_DOWN, keyCode, 1, meta, 9, 0, 0, InputDevice.SOURCE_KEYBOARD)) { text += it }
        repeat(KeyEvent.KEYCODE_A)
        assertTrue(text.isEmpty())
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9), sendText = { text += it }) { _, _ -> }
        repeat(KeyEvent.KEYCODE_A)
        repeat(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON)
        assertEquals(listOf("a", "a"), text)
        GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 9), sendText = { text += it }) { _, _ -> }
        repeat(KeyEvent.KEYCODE_A)
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 9), sendText = { text += it }) { _, _ -> }
        repeat(KeyEvent.KEYCODE_ENTER)
        assertEquals(listOf("a", "a"), text)
    }

    @Test fun charactersTheLayoutCannotTypeGoAsText() {
        GuestLayout.active = russian().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val text = mutableListOf<String>()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9), sendText = { text += it }) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 9), sendText = { text += it }) { c, d -> sent += c to d })
        assertEquals(listOf("a"), text)
        assertEquals(emptyList<Pair<Int, Boolean>>(), sent)
        assertFalse(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9)) { c, d -> sent += c to d })
        assertEquals(emptyList<Pair<Int, Boolean>>(), sent)
    }

    @Test fun shortcutsAreNotSentAsText() {
        GuestLayout.active = russian().build(deviceId = 7)!!
        val text = mutableListOf<String>()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9, meta), sendText = { text += it }) { _, _ -> }
        assertEquals(emptyList<String>(), text)
    }

    @Test fun capsLockAppliesToFallbackText() {
        GuestLayout.active = russian().build(deviceId = 7)!!
        val text = mutableListOf<String>()
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9, KeyEvent.META_CAPS_LOCK_ON), sendText = { text += it }) { _, _ -> }
        assertEquals(listOf("A"), text)
    }

    @Test fun aStaleTextRecordDoesNotSwallowALaterShortcutRelease() {
        GuestLayout.active = russian().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9), sendText = { }) { c, d -> sent += c to d }
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9, ctrl), sendText = { }) { c, d -> sent += c to d }
        GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 9, ctrl), sendText = { }) { c, d -> sent += c to d }
        assertEquals(listOf(true, false), sent.filter { it.first == 30 }.map { it.second })
    }

    @Test fun aTextKeyReleaseIsSwallowedEvenAfterTheModifiersChange() {
        GuestLayout.active = russian().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val text = mutableListOf<String>()
        GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9), sendText = { text += it }) { c, d -> sent += c to d }
        GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 9, KeyEvent.META_CTRL_ON), sendText = { text += it }) { c, d -> sent += c to d }
        assertEquals(listOf("a"), text)
        assertEquals(emptyList<Pair<Int, Boolean>>(), sent)
    }

    @Test fun aReleaseWithoutALayoutUndoesTheActiveLayoutsPress() {
        val layout = german().build(deviceId = 7)!!
        GuestLayout.active = layout
        val sent = mutableListOf<Pair<Int, Boolean>>()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 7), layout) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Z, 7), null) { c, d -> sent += c to d })
        assertEquals(listOf(21 to true, 21 to false), sent)
    }

    @Test fun keysWithoutLayoutCharactersKeepTheirUsualCodes() {
        GuestLayout.active = german().build(deviceId = 7)!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 7)) { c, d -> sent += c to d })
        assertTrue(GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, KeyCharacterMap.VIRTUAL_KEYBOARD)) { c, d -> sent += c to d })
        assertEquals(listOf(28 to true, 42 to true), sent)
    }

    @Test fun spaceEnterAndTabStayKeysOnAnyLayout() {
        for (layout in listOf(german(), russian())) {
            GuestLayout.active = layout.build(deviceId = 7)!!
            for ((keyCode, evdev) in listOf(KeyEvent.KEYCODE_SPACE to 57, KeyEvent.KEYCODE_ENTER to 28, KeyEvent.KEYCODE_TAB to 15)) {
                val sent = mutableListOf<Pair<Int, Boolean>>()
                val text = mutableListOf<String>()
                GuestKeys.send(event(KeyEvent.ACTION_DOWN, keyCode, KeyCharacterMap.VIRTUAL_KEYBOARD), sendText = { text += it }) { c, d -> sent += c to d }
                GuestKeys.send(event(KeyEvent.ACTION_UP, keyCode, KeyCharacterMap.VIRTUAL_KEYBOARD), sendText = { text += it }) { c, d -> sent += c to d }
                assertEquals(emptyList<String>(), text)
                assertEquals(listOf(evdev to true, evdev to false), sent)
            }
        }
    }

    @Test fun aLayoutPickedInTheGuestTakesOverTypedCharacters() {
        val settings = java.io.File.createTempFile("kxkbrc", null)
        try {
            val layout = german().build(deviceId = 7)!!.withGuestSettings(settings)
            GuestLayout.active = layout
            fun typed(deviceId: Int): List<Pair<Int, Boolean>> {
                val sent = mutableListOf<Pair<Int, Boolean>>()
                GuestKeys.send(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Y, deviceId)) { c, d -> sent += c to d }
                GuestKeys.send(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Y, deviceId)) { c, d -> sent += c to d }
                return sent
            }
            assertEquals(listOf(44 to true, 44 to false), typed(9))
            settings.writeText("[Layout]\nLayoutList=us\nUse=true\n")
            assertEquals(listOf(21 to true, 21 to false), typed(9))
            assertEquals(listOf(44 to true, 44 to false), typed(7))
            settings.writeText("[Layout]\nLayoutList=us\nUse=false\n")
            assertEquals(listOf(44 to true, 44 to false), typed(9))
        } finally {
            settings.delete()
        }
    }

    @Test fun onlyAnEnabledGuestLayoutCountsAsPicked() {
        assertTrue(GuestLayout.picksLayout(listOf("[Layout]", "DisplayNames=", "LayoutList=fr,de", "Use=true")))
        assertFalse(GuestLayout.picksLayout(emptyList()))
        assertFalse(GuestLayout.picksLayout(listOf("[Layout]", "LayoutList=", "Use=true")))
        assertFalse(GuestLayout.picksLayout(listOf("[Layout]", "LayoutList=droiddeck,us", "Use=true")))
        assertFalse(GuestLayout.picksLayout(listOf("[Other]", "LayoutList=fr", "Use=true")))
        assertFalse(GuestLayout.picksLayout(listOf("[Layout]", "Use=true", "[Other]", "LayoutList=fr")))
    }

    private class Panel(layout: GuestLayout?) {
        val sent = mutableListOf<Any>()
        val keys = LabelKeys({ sent += it }, { layout }) { code, down -> sent += code to down }
        fun tap(code: Int, vararg modifiers: Int): List<Any> {
            sent.clear()
            modifiers.forEach { keys.key(it, true) }
            keys.key(code, true)
            keys.key(code, false)
            modifiers.reversed().forEach { keys.key(it, false) }
            return sent.toList()
        }
    }

    @Test fun aKeyHeldOnBothKindsOfKeyboardIsReleasedByEachOfThem() {
        val layout = german().build()!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val held = HeldInput { code, down -> sent += code to down }
        fun send(action: Int, deviceId: Int) =
            GuestKeys.send(event(action, KeyEvent.KEYCODE_Y, deviceId), layout) { code, down -> held.set(if (deviceId <= 0) 16 else 8, code, down) }
        send(KeyEvent.ACTION_DOWN, 9)
        send(KeyEvent.ACTION_DOWN, KeyCharacterMap.VIRTUAL_KEYBOARD)
        send(KeyEvent.ACTION_UP, 9)
        assertEquals(listOf(44 to true), sent)
        send(KeyEvent.ACTION_UP, KeyCharacterMap.VIRTUAL_KEYBOARD)
        assertEquals(listOf(44 to true, 44 to false), sent)
    }

    @Test fun aFreshPressForgetsAPressThatNeverGotItsRelease() {
        val settings = File.createTempFile("kxkbrc", null).apply { deleteOnExit(); writeText("") }
        val layout = german().build()!!.withGuestSettings(settings)
        val sent = mutableListOf<Pair<Int, Boolean>>()
        fun send(action: Int) = GuestKeys.send(event(action, KeyEvent.KEYCODE_Y, 9), layout) { code, down -> sent += code to down }
        send(KeyEvent.ACTION_DOWN)
        assertEquals(listOf(44 to true), sent)
        sent.clear()
        settings.writeText("[Layout]\nLayoutList=us\nUse=true\n")
        send(KeyEvent.ACTION_DOWN)
        send(KeyEvent.ACTION_UP)
        assertEquals(listOf(21 to true, 21 to false), sent)
    }

    @Test fun aKeyTwoPressesShareStaysDownUntilTheLastRelease() {
        val layout = german().build()!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        fun send(action: Int, deviceId: Int) =
            GuestKeys.send(event(action, KeyEvent.KEYCODE_Y, deviceId), layout) { code, down -> sent += code to down }
        send(KeyEvent.ACTION_DOWN, 9)
        send(KeyEvent.ACTION_DOWN, 10)
        sent.clear()
        send(KeyEvent.ACTION_UP, 9)
        assertEquals(emptyList<Pair<Int, Boolean>>(), sent)
        send(KeyEvent.ACTION_UP, 10)
        assertEquals(listOf(44 to false), sent)
    }

    @Test fun aFreshPressForgetsTextThatNeverGotItsRelease() {
        val layout = russian().build(deviceId = 7)!!
        val down = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9)
        GuestKeys.send(down, layout, sendText = { }) { _, _ -> }
        assertTrue(layout.typingText(down))
        GuestLayout.sendTyped(layout, down) { _, _ -> }
        assertFalse(layout.typingText(down))
    }

    @Test fun clearingHeldKeysForgetsEveryPress() {
        val layout = german().build()!!
        val sent = mutableListOf<Pair<Int, Boolean>>()
        fun send(action: Int, deviceId: Int) =
            GuestKeys.send(event(action, KeyEvent.KEYCODE_Y, deviceId), layout) { code, down -> sent += code to down }
        send(KeyEvent.ACTION_DOWN, 9)
        layout.untypable(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 9))
        layout.clearHeld()
        send(KeyEvent.ACTION_DOWN, 10)
        sent.clear()
        send(KeyEvent.ACTION_UP, 10)
        assertEquals(listOf(44 to false), sent)
    }

    @Test fun capsLockChangesTheCaseOfPanelText() {
        val panel = Panel(russian().build())
        assertEquals(listOf(58 to true, 58 to false), panel.tap(58))
        assertEquals(listOf<Any>("Y"), panel.tap(21))
        assertEquals(listOf(42 to true, "y", 42 to false), panel.tap(21, 42))
        panel.keys.clear()
        assertEquals(listOf<Any>("Y"), panel.tap(21))
        panel.tap(58)
        assertEquals(listOf<Any>("y"), panel.tap(21))
    }

    @Test fun aRepeatedPressKeepsTheKeyItWentDownAs() {
        var layout = german().build()
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val keys = LabelKeys(layout = { layout }) { code, down -> sent += code to down }
        keys.key(21, true)
        layout = null
        keys.key(21, true)
        keys.key(21, false)
        assertEquals(listOf(44 to true, 44 to false), sent)
    }

    @Test fun panelKeysTypeTheirLabelOnTheLayout() {
        val panel = Panel(german().build())
        assertEquals(listOf(44 to true, 44 to false), panel.tap(21))
        assertEquals(listOf(21 to true, 21 to false), panel.tap(44))
        assertEquals(listOf(42 to true, 44 to true, 44 to false, 42 to false), panel.tap(21, 42))
    }

    @Test fun panelPunctuationPressesTheLayoutsOwnModifiers() {
        val panel = Panel(german().build())
        assertEquals(listOf(100 to true, 9 to true, 100 to false, 9 to false), panel.tap(26))
        assertEquals(listOf(42 to true, 42 to false, 100 to true, 16 to true, 100 to false, 42 to true, 16 to false, 42 to false), panel.tap(3, 42))
    }

    @Test fun panelShortcutsFollowTheLabelAndKeepTheirModifiers() {
        val panel = Panel(german().build())
        assertEquals(listOf(29 to true, 21 to true, 21 to false, 29 to false), panel.tap(44, 29))
        assertEquals(listOf(29 to true, 42 to true, 21 to true, 21 to false, 42 to false, 29 to false), panel.tap(44, 29, 42))
        assertEquals(listOf(100 to true, 16 to true, 16 to false, 100 to false), panel.tap(16, 100))
    }

    @Test fun panelLabelsTheLayoutCannotTypeGoAsText() {
        val panel = Panel(russian().build())
        assertEquals(listOf<Any>("y"), panel.tap(21))
        assertEquals(listOf(29 to true, 21 to true, 21 to false, 29 to false), panel.tap(21, 29))
    }

    @Test fun panelKeysStayRawWithoutALayoutAndForKeysWithoutACharacter() {
        val us = Panel(null)
        for (key in PC_KEYS.keys - PC_MODIFIERS) assertEquals(listOf(key to true, key to false), us.tap(key))
        val german = Panel(german().build())
        for (key in listOf(1, 14, 15, 28, 57, 59, 103, 111)) assertEquals(listOf(key to true, key to false), german.tap(key))
    }

    private fun french(): Layout {
        val chars = us()
        chars[KeyEvent.KEYCODE_1] = intArrayOf('&'.code, '1'.code, 0, 0)
        chars[KeyEvent.KEYCODE_COMMA] = intArrayOf(';'.code, '.'.code, 0, 0)
        chars[KeyEvent.KEYCODE_SEMICOLON] = intArrayOf('m'.code, 'M'.code, 0, 0)
        chars[KeyEvent.KEYCODE_M] = intArrayOf(','.code, '?'.code, 0, 0)
        val remap = mapOf(KeyEvent.KEYCODE_A to KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_Q to KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_W to KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_Z to KeyEvent.KEYCODE_W)
        return Layout(remap, chars)
    }

    private fun bound(layout: GuestLayout?, vararg keys: Pair<Int, Boolean>): List<Pair<Int, Boolean>> {
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val bound = LabelKeys(layout = { layout }) { code, down -> sent += code to down }
        keys.forEach { (code, down) -> bound.key(code, down) }
        return sent
    }

    @Test fun boundKeysFollowTheirLabel() {
        val german = german().build()
        assertEquals(listOf(44 to true, 44 to false), bound(german, 21 to true, 21 to false))
        assertEquals(listOf(21 to true, 21 to false), bound(german, 44 to true, 44 to false))
        val french = french().build()
        assertEquals(listOf(44 to true, 44 to false), bound(french, 17 to true, 17 to false))
        assertEquals(listOf(16 to true, 16 to false), bound(french, 30 to true, 30 to false))
        assertEquals(listOf(42 to true, 44 to true, 44 to false, 42 to false), bound(french, 42 to true, 17 to true, 17 to false, 42 to false))
    }

    @Test fun aBoundKeyTheLayoutCannotTypeKeepsItsPosition() {
        assertEquals(listOf(21 to true, 21 to false), bound(russian().build(), 21 to true, 21 to false))
    }

    @Test fun boundKeysMatchTheirCodesWithoutALayout() {
        for (code in 1..255) assertEquals(listOf(code to true, code to false), bound(null, code to true, code to false))
        assertEquals(listOf(42 to true, 3 to true, 3 to false, 42 to false), bound(null, 42 to true, 3 to true, 3 to false, 42 to false))
    }

    @Test fun boundKeysHeldTogetherAreReleasedOnTheirOwn() {
        val german = german().build()
        assertEquals(listOf(44 to true, 21 to true, 44 to false, 21 to false),
            bound(german, 21 to true, 44 to true, 21 to false, 44 to false))
    }

    @Test fun aLateReleaseLeavesAnotherLabelsKeyDown() {
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val layout = german().build()
        val bound = LabelKeys(layout = { layout }) { code, down -> sent += code to down }
        bound.key(44, true)
        bound.key(21, false)
        assertEquals(listOf(21 to true), sent)
        bound.key(44, false)
        assertEquals(listOf(21 to true, 21 to false), sent)
    }

    @Test fun aBoundKeyKeepsItsReleaseWhenTheLayoutChangesMidHold() {
        for ((from, to) in listOf(german().build() to null, null to german().build(), german().build() to french().build())) {
            var layout = from
            val sent = mutableListOf<Pair<Int, Boolean>>()
            val bound = LabelKeys(layout = { layout }) { code, down -> sent += code to down }
            bound.key(21, true)
            layout = to
            bound.key(21, false)
            assertEquals(2, sent.size)
            assertEquals(sent[0].first to false, sent[1])
        }
    }

    @Test fun clearedKeysForgetTheirModifiers() {
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val layout = german().build()
        val bound = LabelKeys(layout = { layout }) { code, down -> sent += code to down }
        bound.key(29, true)
        bound.clear()
        sent.clear()
        bound.key(26, true)
        assertEquals(listOf(100 to true, 9 to true, 100 to false), sent)
    }

    @Test fun aPanelKeyIsReleasedWhereItWentDown() {
        var layout = german().build()
        val sent = mutableListOf<Pair<Int, Boolean>>()
        val keys = LabelKeys({}, { layout }) { code, down -> sent += code to down }
        keys.key(21, true)
        layout = null
        keys.key(21, false)
        assertEquals(listOf(44 to true, 44 to false), sent)
    }

    @Test fun aSavedLayoutComesBackWhole() {
        val dir = File.createTempFile("layout", null).apply { delete(); mkdirs(); deleteOnExit() }
        val layout = german().build()!!
        val back = GuestLayout.restore(layout.save(), dir)!!
        assertSame(back, GuestLayout.active)
        assertEquals(layout.symbols, File(dir, "xkb/symbols/droiddeck").readText())
        for (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_SLASH) assertEquals(layout.position(keyCode), back.position(keyCode))
        for (ch in 1..0x2ff) assertEquals(layout.typing(ch), back.typing(ch))
    }

    @Test fun aSessionSavedWithoutALayoutRestoresWithout() {
        GuestLayout.active = german().build()
        assertNull(GuestLayout.restore(null, File("unused")))
        assertNull(GuestLayout.active)
    }
}
