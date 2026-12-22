package com.droiddeck.launcher.session

import com.droiddeck.launcher.input.FakeInputWriter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputSysfsComponentTest {
    @Test fun steamInputsVirtualPadKeepsItsIdentity() {
        val pad = InputSysfsComponent.virtualPad("PRODUCT=3/28de/11ff/1\nNAME=\"Microsoft X-Box 360 pad 0\"\nPHYS=\"\"\n")!!
        assertEquals(listOf(3, 0x28de, 0x11ff, 1), listOf(pad.bus, pad.vendor, pad.product, pad.version))
        assertEquals("Microsoft X-Box 360 pad 0", pad.name)
        assertEquals("", pad.phys)
        assertTrue(pad.uevent().startsWith("PRODUCT=3/28de/11ff/1\nNAME=\"Microsoft X-Box 360 pad 0\"\n"))
    }

    @Test fun onlySteamsOwnVirtualPadsStandForAPlayer() {
        val nodes = kotlin.io.path.createTempDirectory().toFile()
        fun publish(node: Int, product: String, name: String) =
            File(nodes, ".uinput-event$node.uevent").writeText("PRODUCT=$product\nNAME=\"$name\"\n")
        publish(16, "3/28de/11ff/1", "Microsoft X-Box 360 pad 1")
        publish(17, "3/45e/28e/1", "Microsoft X-Box 360 pad 0")
        publish(18, "3/28de/11ff/1", "Steam Virtual Keyboard")
        try {
            assertEquals(1, InputSysfsComponent.steamPadPlayer(nodes, 16))
            assertNull(InputSysfsComponent.steamPadPlayer(nodes, 17))
            assertNull(InputSysfsComponent.steamPadPlayer(nodes, 18))
            assertNull(InputSysfsComponent.steamPadPlayer(nodes, 19))
        } finally {
            (16..18).forEach { File(nodes, ".uinput-event$it.uevent").delete() }
            nodes.delete()
        }
    }

    @Test fun anUnreadableDescriptionIsNotListed() {
        assertNull(InputSysfsComponent.virtualPad(""))
        assertNull(InputSysfsComponent.virtualPad("PRODUCT=3/28de\nNAME=\"pad\"\n"))
        assertNull(InputSysfsComponent.virtualPad("PRODUCT=3/28de/11ff/1\n"))
    }

    @Test fun ringPadsMatchWhatTheirIoctlsAnswer() {
        val xbox = InputSysfsComponent.ringPad(1, steamVirtual = false)
        assertEquals("Xbox 360 Controller (1)", xbox.name)
        assertEquals(listOf(0x045e, 0x028e, 0x110), listOf(xbox.vendor, xbox.product, xbox.version))
        val steam = InputSysfsComponent.ringPad(0, steamVirtual = true)
        assertEquals("Microsoft X-Box 360 pad 0", steam.name)
        assertEquals(listOf(0x28de, 0x11ff), listOf(steam.vendor, steam.product))
    }

    @Test fun ringPadsAreHiddenWhereGamesCannotOpenThem() {
        assertFalse(InputSysfsComponent.ringWithdrawn(deckPad = false, type = FakeInputWriter.PAD_TYPE_DECK))
        assertFalse(InputSysfsComponent.ringWithdrawn(deckPad = true, type = FakeInputWriter.PAD_TYPE_XBOX))
        assertTrue(InputSysfsComponent.ringWithdrawn(deckPad = true, type = FakeInputWriter.PAD_TYPE_DECK))
        assertTrue(InputSysfsComponent.ringWithdrawn(deckPad = true, type = -1))
    }

    @Test fun switchProIdentifiesOnlyTheBuiltInPad() {
        val pad = InputSysfsComponent.ringPad(0, steamVirtual = false, switchPro = true)
        assertEquals("Nintendo Switch Pro Controller", pad.name)
        assertEquals("PRODUCT=3/57e/2009/110", pad.uevent().lineSequence().first())
        assertEquals(0x045e, InputSysfsComponent.ringPad(1, false, true).vendor)
        assertFalse(InputSysfsComponent.ringWithdrawn(true, FakeInputWriter.PAD_TYPE_SWITCH_PRO))
    }

    @Test fun onlyThePadsOwnUdevRecordsAreCleared() {
        assertTrue(InputSysfsComponent.isPadRecord("c13:64"))
        assertTrue(InputSysfsComponent.isPadRecord("c13:80"))
        assertTrue(InputSysfsComponent.isPadRecord("+input:input16"))
        assertFalse(InputSysfsComponent.isPadRecord("c13:63"))
        assertFalse(InputSysfsComponent.isPadRecord("c13:128"))
        assertFalse(InputSysfsComponent.isPadRecord("c240:16"))
        assertFalse(InputSysfsComponent.isPadRecord("+input:input64"))
    }

    @Test fun theUdevRecordMarksAnInitializedJoystick() {
        val record = InputSysfsComponent.udevRecord(42).lines()
        assertEquals("I:42", record.first())
        assertTrue("E:ID_INPUT_JOYSTICK=1" in record)
        assertTrue("E:ID_INPUT=1" in record)
    }
}
