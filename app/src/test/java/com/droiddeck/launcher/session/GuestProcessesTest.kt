package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GuestProcessesTest {
    private fun path(vararg arguments: String) = GuestProcesses.programPath(arguments.toList()) { "/usr/bin/fallback" }

    @Test fun aProgramNameKeepsItsSpaces() {
        assertEquals("My Trainer.exe", GuestProcesses.leafName(path("Z:\\Games\\My Trainer.exe", "-hotkeys")))
        assertEquals("My Trainer.exe", GuestProcesses.leafName(path("/proton/bin/wine64-preloader", "/Games/My Trainer.exe")))
        assertEquals("Game.exe", GuestProcesses.leafName(path("Z:\\Games\\Game.exe -windowed")))
        assertEquals("/usr/bin/fallback", path())
    }

    private fun proc(pid: Int, path: String) =
        GuestProcesses.Proc(pid, GuestProcesses.leafName(path), 0, 0, 0, false, 1, 1, path)

    @Test fun trainersWithTheSameNameAreToldApartByTheirFolder() {
        val running = listOf(proc(1, "Z:\\root\\Games\\A\\Trainer.exe"), proc(2, "Z:\\root\\Games\\B\\TRAINER.EXE"))
        assertEquals(1, GuestProcesses.running(running, "/root/Games/A/Trainer.exe")?.pid)
        assertEquals(2, GuestProcesses.running(running, "/root/Games/B/Trainer.exe")?.pid)
        assertNull(GuestProcesses.running(running, "/root/Games/C/Trainer.exe"))
        assertEquals(3, GuestProcesses.running(listOf(proc(3, "Trainer.exe")), "/root/Games/A/Trainer.exe")?.pid)
    }
}
