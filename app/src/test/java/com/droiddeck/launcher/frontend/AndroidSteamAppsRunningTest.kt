package com.droiddeck.launcher.frontend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AndroidSteamAppsRunningTest {
    @get:Rule val folder = TemporaryFolder()

    private fun process(pid: String, vararg args: String) =
        File(folder.newFolder(pid), "cmdline").writeText(args.joinToString("") { "$it\u0000" })

    @Test fun onlyTheShortcutProgramCountsAsAMirroredApp() {
        process("self", "/bin/bash", AndroidSteamApps.LAUNCHER, "com.example")
        process("20", "/usr/bin/scrcpy", "-G")
        assertEquals(false, AndroidSteamApps.running(folder.root))
        process("31", "/bin/bash", AndroidSteamApps.LAUNCHER, "com.example")
        assertEquals(true, AndroidSteamApps.running(folder.root))
    }

    @Test fun aLauncherSeenThroughItsHostPathCountsToo() {
        process("20", "/data/files/linuxfs/usr/bin/bash", "/data/files/linuxfs" + AndroidSteamApps.LAUNCHER, "com.example")
        assertEquals(true, AndroidSteamApps.running(folder.root))
    }

    @Test fun anUnreadableProcessListAnswersNothing() {
        assertNull(AndroidSteamApps.running(File(folder.root, "none")))
        folder.newFolder("12")
        assertNull(AndroidSteamApps.running(folder.root))
        process("20", "/usr/bin/scrcpy", "-G")
        assertNull(AndroidSteamApps.running(folder.root))
        process("31", "/bin/bash", AndroidSteamApps.LAUNCHER, "com.example")
        assertEquals(true, AndroidSteamApps.running(folder.root))
    }
}
