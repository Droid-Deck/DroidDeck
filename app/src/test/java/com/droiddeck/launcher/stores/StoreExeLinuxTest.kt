package com.droiddeck.launcher.stores

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StoreExeLinuxTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun elf(file: File, machine: Int, type: Int = 2, size: Int = 64, bits: Int = 64) {
        file.parentFile?.mkdirs()
        val b = ByteArray(size)
        b[0] = 0x7F; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = if (bits == 64) 2 else 1; b[5] = 1
        b[16] = type.toByte(); b[18] = machine.toByte()
        file.writeBytes(b)
    }

    @Test fun onlyX86ExecutablesCount() {
        val root = tmp.root
        elf(File(root, "x64"), 0x3E)
        elf(File(root, "x86"), 0x03)
        elf(File(root, "arm"), 0xB7)
        elf(File(root, "relocatable"), 0x3E, type = 1)
        File(root, "script.sh").writeText("#!/bin/sh\n")
        assertTrue(StoreExe.isX86Elf(File(root, "x64")))
        assertTrue(StoreExe.isX86Elf(File(root, "x86")))
        assertFalse(StoreExe.isX86Elf(File(root, "arm")))
        assertFalse(StoreExe.isX86Elf(File(root, "relocatable")))
        assertFalse(StoreExe.isX86Elf(File(root, "script.sh")))
    }

    @Test fun picksTheGameOverLibrariesAndHelpers() {
        val root = tmp.newFolder("Game")
        elf(File(root, "lib/libfoo.so.1"), 0x3E, type = 3, size = 4000)
        elf(File(root, "UnityCrashHandler64"), 0x3E, size = 3000)
        elf(File(root, "data/tool"), 0x3E, size = 100)
        elf(File(root, "SuperGame.x86_64"), 0x3E, type = 3, size = 200)
        assertEquals("SuperGame.x86_64", StoreExe.pickLinux(root, null, "Super Game"))
    }

    @Test fun theX8664BuildWinsOverThe32BitOne() {
        val root = tmp.newFolder("Both")
        elf(File(root, "Game.x86"), 0x03, size = 900, bits = 32)
        elf(File(root, "Game.x86_64"), 0x3E, size = 800)
        assertEquals("Game.x86_64", StoreExe.pickLinux(root, null, "Game"))
    }

    @Test fun aLinkOutOfTheGameFolderIsNeverTheProgram() {
        val outside = tmp.newFolder("elsewhere")
        elf(File(outside, "Game.x86_64"), 0x3E, size = 5000)
        val root = tmp.newFolder("Linked")
        java.nio.file.Files.createSymbolicLink(File(root, "Game.x86_64").toPath(), File(outside, "Game.x86_64").toPath())
        assertEquals("", StoreExe.pickLinux(root, null, "Game"))
        assertEquals("", StoreExe.pickLinux(root, "Game.x86_64", "Game"))
        elf(File(root, "real/Game.x86_64"), 0x3E)
        assertEquals("real/Game.x86_64", StoreExe.pickLinux(root, null, "Game"))
    }

    @Test fun nothingWhenTheBuildHasNoX86Program() {
        val root = tmp.newFolder("Empty")
        File(root, "game.exe").writeText("MZ")
        assertEquals("", StoreExe.pickLinux(root, null, "Game"))
    }
}
