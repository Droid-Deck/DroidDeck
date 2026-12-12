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

    /** A minimal little-endian ELF with one loadable segment; [entry] false gives a shared library's zero entry point. */
    private fun elf(file: File, machine: Int, type: Int = 2, size: Int = 64, bits: Int = 64, entry: Boolean = true, interp: Boolean = false) {
        file.parentFile?.mkdirs()
        val wide = bits == 64
        val header = if (wide) 64 else 52
        val phent = if (wide) 56 else 32
        val phnum = if (interp) 2 else 1
        val b = java.nio.ByteBuffer.allocate(maxOf(size, header + phent * phnum)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put(0, 0x7F); b.put(1, 'E'.code.toByte()); b.put(2, 'L'.code.toByte()); b.put(3, 'F'.code.toByte())
        b.put(4, if (wide) 2 else 1); b.put(5, 1)
        b.putShort(16, type.toShort()); b.putShort(18, machine.toShort())
        if (wide) {
            b.putLong(24, if (entry) 0x1000L else 0L); b.putLong(32, header.toLong())
            b.putShort(54, phent.toShort()); b.putShort(56, phnum.toShort())
            b.putInt(header, 1); b.putLong(header + 16, 0L); b.putLong(header + 40, 0x10000L)
            if (interp) b.putInt(header + phent, 3)
        } else {
            b.putInt(24, if (entry) 0x1000 else 0); b.putInt(28, header)
            b.putShort(42, phent.toShort()); b.putShort(44, phnum.toShort())
            b.putInt(header, 1); b.putInt(header + 8, 0); b.putInt(header + 20, 0x10000)
            if (interp) b.putInt(header + phent, 3)
        }
        file.writeBytes(b.array())
    }

    @Test fun onlyX86ExecutablesCount() {
        val root = tmp.root
        elf(File(root, "x64"), 0x3E)
        elf(File(root, "x86"), 0x03, bits = 32)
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

    @Test fun aSharedLibraryWithoutAnInterpreterIsNotAProgram() {
        val root = tmp.newFolder("Lib")
        elf(File(root, "plugin"), 0x3E, type = 3, entry = false)
        elf(File(root, "Game.x86_64"), 0x3E, type = 3, interp = true)
        assertFalse(StoreExe.isX86Elf(File(root, "plugin")))
        assertTrue(StoreExe.isX86Elf(File(root, "Game.x86_64")))
        assertEquals("Game.x86_64", StoreExe.pickLinux(root, null, "Something Else"))
    }

    @Test fun aStaticPieIsAProgramAndATruncatedFileIsNot() {
        val root = tmp.newFolder("Static")
        elf(File(root, "static"), 0x3E, type = 3)
        assertTrue(StoreExe.isX86Elf(File(root, "static")))
        File(root, "cut").writeBytes(File(root, "static").readBytes().copyOf(24))
        assertFalse(StoreExe.isX86Elf(File(root, "cut")))
        elf(File(root, "wrongclass"), 0x03, bits = 64)
        assertFalse(StoreExe.isX86Elf(File(root, "wrongclass")))
    }

    @Test fun anExactTitleMatchBeatsAShallowPrefix() {
        val root = tmp.newFolder("Super")
        elf(File(root, "s"), 0x3E)
        elf(File(root, "bin/SuperGame.x86_64"), 0x3E)
        assertEquals("bin/SuperGame.x86_64", StoreExe.pickLinux(root, null, "Super Game"))
    }

    @Test fun aGameNameContainingAHelperWordStillCounts() {
        val root = tmp.newFolder("Peace")
        elf(File(root, "Peace.x86_64"), 0x3E)
        elf(File(root, "crashpad_handler"), 0x3E, size = 9000)
        assertEquals("Peace.x86_64", StoreExe.pickLinux(root, null, "Peace"))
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
