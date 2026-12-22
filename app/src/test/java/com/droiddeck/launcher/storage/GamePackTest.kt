package com.droiddeck.launcher.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.InterruptedIOException
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
class GamePackTest {
    @get:Rule val tmp = TemporaryFolder()

    private val elf = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1)

    private fun game(build: String = "100"): File {
        val apps = tmp.newFolder("steamapps")
        File(apps, "appmanifest_42.acf").writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"42\"\n\t\"buildid\"\t\t\"$build\"\n}\n")
        val dir = File(apps, "common/Game").apply { mkdirs() }
        File(dir, "Game.exe").writeBytes(byteArrayOf(0x4d, 0x5a, 1, 2))
        File(dir, "data/sub").mkdirs()
        File(dir, "data/a.bin").writeBytes(Random(1).nextBytes(300_000))
        File(dir, "data/sub/b.txt").writeText("level ".repeat(5000))
        File(dir, "data/empty").mkdirs()
        File(dir, "launcher.so").writeBytes(elf)
        File(dir, "engine.dll").writeBytes(Random(2).nextBytes(4096))
        return dir
    }

    private fun snapshot(dir: File): Map<String, List<Byte>> =
        dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes().toList() }

    @Test
    fun linksStayWhereTheyAre() {
        val dir = game()
        val link = File(dir, "Start.exe").toPath()
        val made = runCatching { java.nio.file.Files.createSymbolicLink(link, java.nio.file.Paths.get("data/a.bin")) }.isSuccess
        org.junit.Assume.assumeTrue(made)
        GamePack.pack(dir, "100")
        assertTrue(java.nio.file.Files.isSymbolicLink(link))
        assertEquals(300_000L, File(dir, "Start.exe").length())
        assertFalse(File(dir, "data/sub/b.txt").exists())
        assertTrue(GamePack.unpack(dir, "100"))
        assertEquals(300_000L, File(dir, "Start.exe").length())
    }

    @Test
    fun onlyGamesSteamStartsThroughAnUnpackingLauncherAreOffered() {
        val dir = game()
        fun usage(appId: Int, x64: Boolean = false, gameDir: File? = dir) =
            GameUsage(appId, "Game", null, "", true, 0, 1, 0, 0, 0, emptyList(), x64 = x64, gameDir = gameDir)
        assertTrue(StorageState.canPack(usage(42)))
        assertFalse(StorageState.canPack(usage(42, x64 = true)))
        assertFalse(StorageState.canPack(usage(42, gameDir = null)))
        assertFalse(StorageState.canPack(usage(com.droiddeck.launcher.gpu.LosslessInstall.APP_ID)))
    }

    @Test
    fun filesComeBackWithTheModeTheyHad() {
        val dir = game()
        val bin = File(dir, "data/a.bin").toPath()
        val modes = runCatching { java.nio.file.Files.setPosixFilePermissions(bin, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
        org.junit.Assume.assumeTrue(modes.isSuccess)
        GamePack.pack(dir, "100")
        assertTrue(GamePack.unpack(dir, "100"))
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(bin)))
    }

    @Test
    fun aModeThatChangesBeforeTheCommitKeepsTheGameAsItWas() {
        val dir = game()
        val bin = File(dir, "data/a.bin").toPath()
        val rw = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--")
        org.junit.Assume.assumeTrue(runCatching { java.nio.file.Files.setPosixFilePermissions(bin, rw) }.isSuccess)
        val before = snapshot(dir)
        try {
            GamePack.pack(dir, "100", commit = { place ->
                java.nio.file.Files.setPosixFilePermissions(bin, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
                place()
                true
            })
            fail("the pack should stop")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("changed"))
        }
        assertEquals(before, snapshot(dir))
        assertFalse(GamePack.packed(dir))
    }

    @Test
    fun aGameFileWithTheStagingNameIsPackedAndRestored() {
        val dir = game()
        File(dir, "data/.droiddeck-unpack.tmp").writeText("mod")
        val before = snapshot(dir)
        GamePack.pack(dir, "100")
        assertFalse(File(dir, "data/.droiddeck-unpack.tmp").exists())
        assertTrue(GamePack.unpack(dir, "100"))
        assertEquals(before, snapshot(dir))
    }

    @Test
    fun aScriptLauncherWithoutAnExtensionStays() {
        val dir = game()
        File(dir, "start").writeText("#!/bin/sh\nexec ./Game.x86_64\n")
        GamePack.pack(dir, "100")
        assertTrue(File(dir, "start").readText().startsWith("#!/bin/sh"))
        assertFalse(File(dir, "data/a.bin").exists())
    }

    @Test
    fun aGameWithAnArmBuildIsNotPacked() {
        val dir = game()
        val header = ByteArray(64).also { elf.copyInto(it) }
        header[18] = 183.toByte()
        File(dir, "bin/game").apply { parentFile!!.mkdirs() }.writeBytes(header)
        val before = snapshot(dir)
        try {
            GamePack.pack(dir, "100")
            fail("an ARM64 game should not be packed")
        } catch (_: GamePack.NativeArm) {
        }
        assertEquals(before, snapshot(dir))
        assertFalse(GamePack.packed(dir))
    }

    @Test
    fun aFileThatChangesBeforeTheCommitKeepsTheGameAsItWas() {
        val dir = game()
        try {
            GamePack.pack(dir, "100", commit = { place ->
                File(dir, "data/sub/b.txt").appendText("saved")
                place()
                true
            })
            fail("the pack should stop")
        } catch (e: java.io.IOException) {
            assertTrue(e.message.orEmpty().contains("changed"))
        }
        assertFalse(GamePack.packed(dir))
        assertFalse(File(dir, GamePack.INFO).exists())
        assertTrue(File(dir, "data/a.bin").isFile)
        assertTrue(File(dir, "data/sub/b.txt").readText().endsWith("saved"))
        assertEquals(listOf("Game.exe", "data", "engine.dll", "launcher.so"), dir.list()!!.sorted())
    }

    @Test
    fun aPackedGameKeepsItsFoldersAndLaunchersAndComesBackWhole() {
        val dir = game()
        val before = snapshot(dir)
        val packed = GamePack.pack(dir, GamePack.build(dir, 42))
        assertTrue(packed > 300_000)
        assertTrue(GamePack.packed(dir))
        assertTrue(File(dir, "Game.exe").isFile)
        assertTrue(File(dir, "launcher.so").isFile)
        assertFalse(File(dir, "data/a.bin").exists())
        assertFalse(File(dir, "engine.dll").exists())
        assertTrue(File(dir, "data/sub").isDirectory)
        assertTrue(File(dir, "data/empty").isDirectory)
        assertTrue(File(dir, GamePack.ARCHIVE).length() < 330_000)

        assertTrue(GamePack.unpack(dir, GamePack.build(dir, 42)))
        assertFalse(GamePack.packed(dir))
        assertFalse(File(dir, GamePack.INFO).exists())
        assertEquals(before, snapshot(dir))
    }

    @Test
    fun anUpdateWrittenWhilePackedWinsAndALeftoverFromACutUnpackDoesNot() {
        val dir = game()
        val original = File(dir, "data/a.bin").readBytes()
        GamePack.pack(dir, "100")
        File(dir, "data/a.bin").writeText("partial")
        GamePack.unpack(dir, "100")
        assertArrayEquals(original, File(dir, "data/a.bin").readBytes())

        GamePack.pack(dir, "100")
        File(dir, "data/a.bin").writeText("updated")
        GamePack.unpack(dir, "101")
        assertEquals("updated", File(dir, "data/a.bin").readText())
        assertEquals("level ".repeat(5000), File(dir, "data/sub/b.txt").readText())
    }

    @Test
    fun aDroppedCommitLeavesTheGameAsItWas() {
        val dir = game()
        val before = snapshot(dir)
        try {
            GamePack.pack(dir, "100", commit = { false })
            fail("pack should stop")
        } catch (_: InterruptedIOException) {
        }
        assertEquals(before, snapshot(dir))
        assertEquals(listOf("Game.exe", "data", "engine.dll", "launcher.so"), dir.list()!!.sorted())
    }

    @Test
    fun aCancelledPackLeavesNoArchive() {
        val dir = game()
        try {
            GamePack.pack(dir, "100", cancelled = { true })
            fail("pack should stop")
        } catch (_: InterruptedIOException) {
        }
        assertFalse(GamePack.packed(dir))
        assertEquals(listOf("Game.exe", "data", "engine.dll", "launcher.so"), dir.list()!!.sorted())
    }

    @Test
    fun launchFilesStay() {
        val dir = tmp.newFolder("g")
        fun file(name: String, bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) = File(dir, name).apply { writeBytes(bytes) }
        assertTrue(GamePack.stays(file("Game.EXE")))
        assertTrue(GamePack.stays(file("start.sh")))
        assertTrue(GamePack.stays(file("game.x86_64")))
        assertTrue(GamePack.stays(file("game", elf)))
        assertFalse(GamePack.stays(file("data.pak")))
        assertFalse(GamePack.stays(file("tiny", byteArrayOf(0x7f))))
    }

    @Test
    fun theBuildComesFromTheLibraryManifest() {
        val dir = game("12345")
        assertEquals("12345", GamePack.build(dir, 42))
        assertEquals(null, GamePack.build(dir, 7))
    }
}
