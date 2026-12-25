package com.droiddeck.launcher.frontend

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AndroidSteamAppsRunningTest {
    @get:Rule val folder = TemporaryFolder()

    private fun process(pid: String, vararg args: String) =
        File(folder.newFolder(pid), "cmdline").writeText(args.joinToString("") { "$it\u0000" })

    @Test fun onlyTheShortcutProgramCountsAsAMirroredApp() {
        folder.newFolder("12")
        process("self", "/bin/bash", AndroidSteamApps.LAUNCHER, "com.example")
        process("20", "/usr/bin/scrcpy", "-G")
        assertFalse(AndroidSteamApps.running(folder.root))
        process("31", "/bin/bash", AndroidSteamApps.LAUNCHER, "com.example")
        assertTrue(AndroidSteamApps.running(folder.root))
    }

    @Test fun anUnreadableProcessListMeansNoMirroredApp() {
        assertFalse(AndroidSteamApps.running(File(folder.root, "none")))
    }
}
