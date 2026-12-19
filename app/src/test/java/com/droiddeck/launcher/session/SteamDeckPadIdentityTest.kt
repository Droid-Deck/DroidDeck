package com.droiddeck.launcher.session

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SteamDeckPadIdentityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun describesAValveJupiterMachine() {
        val root = temp.newFolder("session")
        val bind = SteamDeckPad.identityBind(root)
        val dmi = File(root, "sys/deck-dmi")
        assertEquals(dmi.path + ":/sys/devices/virtual/dmi/id", bind)
        assertEquals("Valve\n", File(dmi, "sys_vendor").readText())
        assertEquals("Jupiter\n", File(dmi, "product_name").readText())
        assertEquals("Jupiter\n", File(dmi, "board_name").readText())
    }

    @Test fun aSymlinkLeftInThePlaceIsReplacedNotFollowed() {
        val root = temp.newFolder("session")
        val outside = temp.newFolder("outside")
        val keep = File(outside, "keep").apply { writeText("x") }
        File(root, "sys").mkdirs()
        Files.createSymbolicLink(File(root, "sys/deck-dmi").toPath(), outside.toPath())
        SteamDeckPad.identityBind(root)
        assertTrue(keep.exists())
        assertFalse(Files.isSymbolicLink(File(root, "sys/deck-dmi").toPath()))
        assertFalse(File(outside, "sys_vendor").exists())
    }

    @Test fun aSymlinkedSysDirectoryIsRefusedAndLeavesTheTargetUntouched() {
        val root = temp.newFolder("session")
        val outside = temp.newFolder("outside")
        val victim = File(outside, "deck-dmi").apply { mkdirs() }
        val keep = File(victim, "keep").apply { writeText("x") }
        Files.createSymbolicLink(File(root, "sys").toPath(), outside.toPath())
        assertNull(SteamDeckPad.identityBind(root))
        assertTrue(keep.exists())
        assertFalse(File(victim, "sys_vendor").exists())
    }
}
