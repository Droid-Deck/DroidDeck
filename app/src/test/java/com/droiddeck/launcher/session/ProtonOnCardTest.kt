package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
class ProtonOnCardTest {
    @get:Rule val tmp = TemporaryFolder()

    private val elf = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)

    private fun file(f: File, bytes: Int, seed: Int = bytes) = f.apply { parentFile?.mkdirs(); writeBytes(Random(seed).nextBytes(bytes)) }

    private fun build(): File {
        val b = tmp.newFolder("DroidDeck-Proton 11-19.5")
        file(File(b, "files/lib/wine/aarch64-windows/kernel32.dll"), 1_200_000)
        file(File(b, "files/lib/wine/aarch64-windows/ntdll.dll"), 300_000)
        file(File(b, "files/lib/wine/dxvk/x86_64-windows/d3d11.dll"), 1_100_000)
        File(b, "files/lib/wine/aarch64-unix/ntdll.so").apply { parentFile?.mkdirs(); writeBytes(elf + ByteArray(2_000_000)) }
        file(File(b, "files/lib/wine/nvapi/nvapi64.dll"), 1000)
        file(File(b, "files/share/wine/gecko/wine-gecko/xul.dll"), 1_500_000)
        File(b, "files/share/wine/nls/one.nls").apply { parentFile?.mkdirs(); writeBytes(elf) }
        file(File(b, "files/share/default_pfx_arm64/drive_c/windows/globalization/icu.dat"), 1_300_000)
        return b
    }

    private fun symlinks(): Boolean = runCatching {
        val l = File(tmp.root, "probe-link")
        Files.createSymbolicLink(l.toPath(), tmp.root.toPath())
        l.delete()
    }.isSuccess

    private fun space(vararg dirs: File) = dirs.forEach { ShadowStatFs.registerStats(it, 1 shl 20, 1 shl 20, 1 shl 20) }

    private fun snapshot(dir: File): Map<String, List<Byte>> =
        dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes().toList() }

    @Test
    fun onlyLargeFoldersWithoutElfFilesOrLinksMove() {
        val b = build()
        assertEquals(
            listOf("files/lib/wine/aarch64-windows", "files/lib/wine/dxvk", "files/share/wine/gecko"),
            ProtonOnCard.movable(b),
        )
    }

    @Test
    fun aFolderWithALinkStaysAndItsCleanChildrenMove() {
        assumeTrue(symlinks())
        val b = build()
        Files.createSymbolicLink(File(b, "files/lib/wine/dxvk/x86_64-windows/dxgi.dll").toPath(), File("d3d11.dll").toPath())
        file(File(b, "files/lib/wine/dxvk/i386-windows/d3d11.dll"), 1_100_000, seed = 7)
        assertEquals(
            listOf("files/lib/wine/aarch64-windows", "files/lib/wine/dxvk/i386-windows", "files/share/wine/gecko"),
            ProtonOnCard.movable(b),
        )
    }

    @Test
    fun foldersGoToTheCardBehindLinksAndComeBackWhole() {
        assumeTrue(symlinks())
        val b = build()
        val card = tmp.newFolder("card", "proton")
        space(card, b)
        val before = snapshot(b)
        val moved = ProtonOnCard.moveOut(b, card)
        assertTrue(moved > 3_000_000)
        assertEquals(setOf("files/lib/wine/aarch64-windows", "files/lib/wine/dxvk", "files/share/wine/gecko"), ProtonOnCard.moved(b).keys)
        assertTrue(Files.isSymbolicLink(File(b, "files/lib/wine/aarch64-windows").toPath()))
        assertTrue(File(card, "DroidDeck-Proton 11-19.5/files/lib/wine/aarch64-windows/kernel32.dll").isFile)
        assertTrue(File(b, "files/lib/wine/aarch64-unix/ntdll.so").isFile)
        assertEquals(before, snapshot(b))
        assertEquals(emptyList<String>(), ProtonOnCard.movable(b))

        assertEquals(moved, ProtonOnCard.bringBack(b))
        assertTrue(ProtonOnCard.moved(b).isEmpty())
        assertFalse(Files.isSymbolicLink(File(b, "files/lib/wine/aarch64-windows").toPath()))
        assertFalse(File(card, "DroidDeck-Proton 11-19.5/files/lib/wine/aarch64-windows").exists())
        assertEquals(before, snapshot(b))
    }

    @Test
    fun aFullCardStopsBeforeAnythingMoves() {
        val b = build()
        val card = tmp.newFolder("small", "proton")
        ShadowStatFs.registerStats(card, 100, 100, 100)
        val before = snapshot(b)
        try {
            ProtonOnCard.moveOut(b, card)
            throw AssertionError("moveOut should stop")
        } catch (e: ProtonOnCard.NoSpace) {
            assertTrue(e.needed > 3_000_000)
        }
        assertEquals(before, snapshot(b))
        assertTrue(ProtonOnCard.moved(b).isEmpty())
    }

    @Test
    fun aMoveCutShortIsPutRight() {
        val b = build()
        val wine = File(b, "files/lib/wine")
        File(wine, "aarch64-windows").renameTo(File(wine, "aarch64-windows.dd-leaving"))
        file(File(wine, "dxvk.dd-copying/x86_64-windows/d3d11.dll"), 10)
        ProtonOnCard.recover(b)
        assertTrue(File(wine, "aarch64-windows/kernel32.dll").isFile)
        assertFalse(File(wine, "aarch64-windows.dd-leaving").exists())
        assertFalse(File(wine, "dxvk.dd-copying").exists())
        assertEquals(1_100_000L, File(wine, "dxvk/x86_64-windows/d3d11.dll").length())
    }

    @Test
    fun theCardKeepsOnlyBuildsThatAreInstalled() {
        val card = tmp.newFolder("c", "proton")
        val kept = tmp.newFolder("DroidDeck-Proton 11-19.5")
        file(File(card, "DroidDeck-Proton 11-19.4/files/lib/wine/x.dll"), 10)
        file(File(card, "DroidDeck-Proton 11-19.5/files/lib/wine/x.dll"), 10)
        file(File(card, "DroidDeck-Proton 11-19.5/files/lib/wine/dxvk.dd-copying/y.dll"), 10)
        ProtonOnCard.prune(card, listOf(kept))
        assertEquals(listOf("DroidDeck-Proton 11-19.5"), card.list()!!.toList())
        assertFalse(File(card, "DroidDeck-Proton 11-19.5/files/lib/wine/dxvk.dd-copying").exists())
        assertTrue(File(card, "DroidDeck-Proton 11-19.5/files/lib/wine/x.dll").isFile)
    }
}
