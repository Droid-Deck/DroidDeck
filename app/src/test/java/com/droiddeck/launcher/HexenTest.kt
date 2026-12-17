package com.droiddeck.launcher

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HexenTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun lightingLayerPreservesAspectAndBoundsCaptureCost() {
        assertEquals(320 to 180, hexenSize(1920, 1080))
        assertEquals(288 to 180, hexenSize(1280, 800))
        assertEquals(240 to 180, hexenSize(2048, 1536))
        assertEquals(180 to 320, hexenSize(1440, 2560))
        assertEquals(320 to 144, hexenSize(2400, 1080))
        assertEquals(128 to 64, hexenSize(128, 64))
    }

    @Test fun packArchitectures() {
        assertTrue(HexenPack.supports("v73"))
        assertTrue(HexenPack.supports("v79"))
        assertFalse(HexenPack.supports("v75"))
        assertFalse(HexenPack.supports(null))
    }

    @Test fun gpuLeavesTimeForGameRendering() {
        assertEquals(5800L, lightingInterval(580f, 10))
        assertEquals(1200L, lightingInterval(240f, 20))
        assertEquals(500L, lightingInterval(40f, 35))
        assertEquals(0L, lightingInterval(580f, 0))
    }

    @Test fun badPackLeavesExistingInstallationAlone() {
        val folder = temp.newFolder("installed")
        val existing = File(folder, "context.bin").apply { writeText("ok") }
        for (name in listOf("../escape", "libother.so", "context.bin", "libhexpreview.so")) {
            val bytes = ByteArrayOutputStream()
            ZipOutputStream(bytes).use {
                it.putNextEntry(ZipEntry(name))
                it.write(1)
            }
            assertTrue(runCatching { HexenPack.install(folder, bytes.toByteArray().inputStream(), gpu = true) }.isFailure)
            assertEquals("ok", existing.readText())
            assertFalse(File(temp.root, "escape").exists())
            assertFalse(File(temp.root, "hexen-stage").exists())
        }
    }
}
