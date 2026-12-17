package com.droiddeck.launcher

import java.io.File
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
        assertEquals(224 to 126, hexenSize(1920, 1080, compact = true))
        assertEquals(126 to 224, hexenSize(1080, 1920, compact = true))
        assertEquals(168 to 126, hexenSize(1440, 1080, compact = true))
    }

    @Test fun strengthRetainsExistingStepsAndCapsBoostedOpacity() {
        assertEquals((0..100 step 10).toList(), hexenStrengths.take(11))
        assertEquals(listOf(125, 150, 175, 200, 225, 250), hexenStrengths.drop(11))
        assertTrue(hexenStrengths.last() * .32 <= 80)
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
        assertEquals(115L, lightingInterval(40f, 35))
        assertEquals(33L, lightingInterval(8f, 35))
        assertEquals(0L, lightingInterval(580f, 0))
    }

    @Test fun npuRespectsModelCostGameCadenceAndUserLimit() {
        assertEquals(33L, npuInterval(30, 11f, 16.7f))
        assertEquals(45L, npuInterval(30, 18f, 16.7f))
        assertEquals(50L, npuInterval(30, 11f, 50f))
        assertEquals(100L, npuInterval(10, 11f, 16.7f))
    }

    @Test fun failedBuildKeepsPreviousInstallation() {
        val folder = temp.newFolder("installed")
        val existing = File(folder, "context.bin").apply { writeText("ok") }
        val work = temp.newFolder("incomplete")
        File(work, "libQnnGpu.so").writeText("unfinished")
        assertTrue(runCatching { HexenPack.activate(folder, work, gpu = true) }.isFailure)
        assertEquals("ok", existing.readText())
        assertFalse(File(temp.root, "hexen-stage").exists())
    }
}
