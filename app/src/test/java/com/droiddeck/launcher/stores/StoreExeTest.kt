package com.droiddeck.launcher.stores

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreExeTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun elf(path: String, machine: Int = 0x3E, bits: Int = 2, order: Int = 1, size: Int = 64): File {
        val file = File(tmp.root, path).apply { parentFile!!.mkdirs() }
        val wide = bits == 2
        val header = if (wide) 64 else 52
        val phent = if (wide) 56 else 32
        val length = header + phent + maxOf(size, 1)
        val start = header + phent
        val b = java.nio.ByteBuffer.allocate(length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put(0, 0x7F); b.put(1, 'E'.code.toByte()); b.put(2, 'L'.code.toByte()); b.put(3, 'F'.code.toByte())
        b.put(4, bits.toByte()); b.put(5, order.toByte()); b.put(6, 1)
        b.putShort(16, 2); b.putShort(18, machine.toShort())
        if (wide) {
            b.putLong(24, start.toLong()); b.putLong(32, header.toLong()); b.putShort(54, phent.toShort()); b.putShort(56, 1)
            b.putInt(header, 1); b.putInt(header + 4, 5); b.putLong(header + 32, length.toLong()); b.putLong(header + 40, length.toLong())
        } else {
            b.putInt(24, start); b.putInt(28, header); b.putShort(42, phent.toShort()); b.putShort(44, 1)
            b.putInt(header, 1); b.putInt(header + 16, length); b.putInt(header + 20, length); b.putInt(header + 24, 5)
        }
        val bytes = b.array()
        file.writeBytes(if (size < 20) bytes.copyOf(size) else bytes)
        return file
    }

    private fun text(path: String): File = File(tmp.root, path).apply { parentFile!!.mkdirs(); writeText("#!/bin/sh\n") }

    @Test fun anX86ElfIsRecognisedAndOtherFilesAreNot() {
        assertTrue(StoreExe.isX86Elf(elf("a.x86_64")))
        assertTrue(StoreExe.isX86Elf(elf("b", machine = 0x03, bits = 1)))
        assertFalse(StoreExe.isX86Elf(elf("arm", machine = 0xB7)))
        assertFalse(StoreExe.isX86Elf(elf("big", order = 2)))
        assertFalse(StoreExe.isX86Elf(text("run.sh")))
        assertFalse(StoreExe.isX86Elf(File(tmp.root, "missing")))
        assertFalse(StoreExe.isX86Elf(elf("short", size = 10)))
    }

    @Test fun theProgramIsFoundAndLibrariesAreSkipped() {
        elf("LSDR.x86_64", size = 100)
        elf("UnityPlayer.so", size = 5000)
        elf("LSDR_Data/Plugins/x86_64/libfmod.so.12", size = 9000)
        text("readme.txt")
        assertEquals("LSDR.x86_64", StoreExe.pickLinux(tmp.root, null, "LSDR Revamped"))
    }

    @Test fun theTitleDecidesBetweenTwoPrograms() {
        elf("Other.x86_64", size = 5000)
        elf("Game.x86_64", size = 100)
        assertEquals("Game.x86_64", StoreExe.pickLinux(tmp.root, null, "Game"))
    }

    @Test fun withoutATitleMatchTheShallowestWinsThenTheLargest() {
        elf("tools/deep.x86_64", size = 9000)
        elf("small.x86_64", size = 100)
        elf("big.x86_64", size = 900)
        assertEquals("big.x86_64", StoreExe.pickLinux(tmp.root, null, "Unrelated"))
    }

    @Test fun helperProgramsAndHiddenFoldersAreSkipped() {
        elf("crashhandler", size = 800)
        elf("UnityCrashHandler64", size = 800)
        elf(".hidden/Game.x86_64", size = 800)
        assertEquals("", StoreExe.pickLinux(tmp.root, null, "Game"))
    }

    @Test fun aHintNamingAProgramIsUsedAndAWindowsExeIsNeverPicked() {
        elf("bin/run", size = 100)
        elf("other", size = 5000)
        File(tmp.root, "game.exe").writeText("MZ")
        assertEquals("bin/run", StoreExe.pickLinux(tmp.root, "bin/run", "Whatever"))
        assertEquals("other", StoreExe.pickLinux(tmp.root, "game.exe", "Zzz"))
    }

    @Test fun aHintCannotSelectALibraryOrAHelper() {
        elf("lib/UnityPlayer.so", size = 9000)
        elf("crashhandler", size = 9000)
        elf("Game.x86_64", size = 100)
        assertEquals("Game.x86_64", StoreExe.pickLinux(tmp.root, "lib/UnityPlayer.so", "Game"))
        assertEquals("Game.x86_64", StoreExe.pickLinux(tmp.root, "crashhandler", "Game"))
    }

    @Test fun amongTitleMatchesTheShallowestWinsThenTheLargest() {
        elf("bin/Game", size = 9000)
        elf("Game.x86_64", size = 100)
        elf("Game", size = 50)
        elf("Other.x86_64", size = 99999)
        assertEquals("Game.x86_64", StoreExe.pickLinux(tmp.root, null, "Game"))
    }

    @Test fun anEmptyFolderGivesNothing() {
        assertEquals("", StoreExe.pickLinux(tmp.root, null, "Game"))
    }
}
