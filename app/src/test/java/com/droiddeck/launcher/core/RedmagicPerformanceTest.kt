package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RedmagicPerformanceTest {
    private val pkg = "com.droiddeck.launcher"
    private val list = "com.a.game+200,com.droiddeck.launcher+200,com.droiddeck.launcher.shortcuts+340,org.b.game+300,"

    private fun read(list: String = this.list, diablo: String = "") = RedmagicPerformance.Read(list, diablo)

    @Test fun onlyDroidDecksEntryChangesAndTheRestIsByteForByteTheSame() {
        val changed = RedmagicPerformance.withEntry(list, pkg, "300")
        assertEquals("com.a.game+200,com.droiddeck.launcher+300,com.droiddeck.launcher.shortcuts+340,org.b.game+300,", changed)
        assertEquals(list, RedmagicPerformance.withEntry(changed!!, pkg, "200"))
        assertEquals("200", RedmagicPerformance.entry(list, pkg))
        assertEquals("340", RedmagicPerformance.entry(list, "com.droiddeck.launcher.shortcuts"))
    }

    @Test fun aListWithoutDroidDeckOrAnOddValueIsNotWritten() {
        assertNull(RedmagicPerformance.withEntry("com.a.game+200,org.b.game+300", pkg, "300"))
        assertNull(RedmagicPerformance.entry("com.a.game+200", pkg))
        assertNull(RedmagicPerformance.withEntry(list, pkg, "3 00"))
        assertNull(RedmagicPerformance.withEntry(list, pkg, "1; reboot"))
        assertNull(RedmagicPerformance.entry("com.droiddeck.launcher+abc", pkg))
    }

    @Test fun theModeRedmagicHoldsIsReadWithItsDiabloFlag() {
        assertEquals(RedmagicPerformance.AppMode.Held("200", false), RedmagicPerformance.appMode(read(), pkg))
        assertEquals(RedmagicPerformance.AppMode.Held("200", true), RedmagicPerformance.appMode(read(diablo = "com.x.game,$pkg,"), pkg))
        assertEquals(RedmagicPerformance.AppMode.Held("340", false), RedmagicPerformance.appMode(read(), "$pkg.shortcuts"))
        assertEquals(RedmagicPerformance.AppMode.NotListed, RedmagicPerformance.appMode(read("com.a.game+200,"), pkg))
    }

    @Test fun puttingTheEarlierModeBackWaitsForDiabloAndForAMissingEntry() {
        val rise = RedmagicPerformance.withEntry(list, pkg, "300")!!
        assertEquals(RedmagicPerformance.PutBack.Write(list), RedmagicPerformance.putBack(read(rise), pkg, "300", "200"))
        assertEquals(RedmagicPerformance.PutBack.Wait("Diablo is on"), RedmagicPerformance.putBack(read(rise, "$pkg,"), pkg, "300", "200"))
        assertEquals(RedmagicPerformance.PutBack.Done, RedmagicPerformance.putBack(read(diablo = "$pkg,"), pkg, "300", "200"))
        assertEquals(RedmagicPerformance.PutBack.Wait("no entry for $pkg"), RedmagicPerformance.putBack(read("com.a.game+200,"), pkg, "300", "200"))
        assertEquals(RedmagicPerformance.PutBack.Write(list), RedmagicPerformance.putBack(read(rise), pkg, null, "200"))
    }

    @Test fun aModePickedInTheOverlayIsLeftEvenWithDiabloOn() {
        val eco = RedmagicPerformance.withEntry(list, pkg, "100")!!
        assertEquals(RedmagicPerformance.PutBack.Leave, RedmagicPerformance.putBack(read(eco), pkg, "300", "200"))
        assertEquals(RedmagicPerformance.PutBack.Leave, RedmagicPerformance.putBack(read(eco, "$pkg,"), pkg, "300", "200"))
    }

    @Test fun aWriteCutShortIsNotTakenForAPickInTheOverlay() {
        val rise = read(RedmagicPerformance.withEntry(list, pkg, "300")!!)
        val eco = read(RedmagicPerformance.withEntry(list, pkg, "100")!!)
        assertFalse(RedmagicPerformance.pickedElsewhere(rise, pkg, "300,100", "200"))
        assertFalse(RedmagicPerformance.pickedElsewhere(eco, pkg, "300,100", "200"))
        assertEquals(RedmagicPerformance.PutBack.Write(list), RedmagicPerformance.putBack(rise, pkg, "300,100", "200"))
    }

    @Test fun aModePickedOutsideDroidDeckIsNotPutBackOver() {
        val eco = read(RedmagicPerformance.withEntry(list, pkg, "100")!!)
        assertTrue(RedmagicPerformance.pickedElsewhere(eco, pkg, "300", "200"))
        assertTrue(RedmagicPerformance.pickedElsewhere(read(eco.list, "$pkg,"), pkg, "300", "200"))
        assertFalse(RedmagicPerformance.pickedElsewhere(read(RedmagicPerformance.withEntry(list, pkg, "300")!!), pkg, "300", "200"))
        assertFalse(RedmagicPerformance.pickedElsewhere(read(), pkg, "300", "200"))
        assertFalse(RedmagicPerformance.pickedElsewhere(eco, pkg, null, "200"))
        assertFalse(RedmagicPerformance.pickedElsewhere(read("com.a.game+200,"), pkg, "300", "200"))
    }

    @Test fun aFailedTryIsRepeatedSoonAndThenAtMostOnceAMinute() {
        assertEquals(listOf(3_000L, 10_000L, 30_000L, 60_000L, 60_000L), (1..5).map(RedmagicPerformance::retryDelay))
        assertEquals(3_000L, RedmagicPerformance.retryDelay(0))
    }

    @Test fun readingSplitsTheModeListFromTheDiabloList() {
        val got = RedmagicPerformance.parse("$list\n---droiddeck---\ncom.x.game,com.y.game,\n")
        assertEquals(list, got?.list)
        assertEquals("com.x.game,com.y.game,", got?.diablo)
        assertEquals("", RedmagicPerformance.parse("$list\n---droiddeck---\nnull\n")?.diablo)
        assertNull(RedmagicPerformance.parse("null\n---droiddeck---\nnull\n"))
        assertNull(RedmagicPerformance.parse("com.a.game+200,evil quote+300\n---droiddeck---\n\n"))
        assertNull(RedmagicPerformance.parse("no separator"))
    }

    @Test fun theWriteCommandOnlyEverQuotesASafeList() {
        assertEquals("settings put global NubiaperformanceMode '$list'", RedmagicPerformance.writeCommand(list))
        assertThrows(IllegalArgumentException::class.java) { RedmagicPerformance.writeCommand("a+1'; rm -rf /") }
        assertThrows(IllegalArgumentException::class.java) { RedmagicPerformance.writeCommand("a+1 b+2") }
    }

    @Test fun nothingIsWrittenWhenTheModeIsAlreadySetOrDiabloIsOn() {
        assertNull(RedmagicPerformance.change(read(), pkg, "200"))
        assertTrue(RedmagicPerformance.change(read(), pkg, "300")!!.contains("com.droiddeck.launcher+300,"))
        assertNull(RedmagicPerformance.change(read(diablo = "com.x.game,com.droiddeck.launcher,"), pkg, "100"))
        assertTrue(RedmagicPerformance.inDiablo("com.droiddeck.launcher,", pkg))
        assertFalse(RedmagicPerformance.inDiablo("com.droiddeck.launcher.shortcuts,", pkg))
    }

    @Test fun aGamesOwnChoiceBeatsTheDefaultIncludingLeavingItToRedmagic() {
        assertEquals(RedmagicPerformance.RISE, RedmagicPerformance.pick(RedmagicPerformance.RISE, RedmagicPerformance.BALANCE))
        assertEquals(RedmagicPerformance.BALANCE, RedmagicPerformance.pick(null, RedmagicPerformance.BALANCE))
        assertEquals(RedmagicPerformance.LEAVE, RedmagicPerformance.pick(RedmagicPerformance.LEAVE, RedmagicPerformance.RISE))
    }
}
