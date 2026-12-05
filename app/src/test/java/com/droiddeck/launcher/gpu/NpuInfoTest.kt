package com.droiddeck.launcher.gpu

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NpuInfoTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun modelPicksTheHexagonGenerationAndFallsBackToThePlatform() {
        assertEquals(NpuInfo.Hexagon.V79, NpuInfo.hexagon("SM8750", "sun"))
        assertEquals(NpuInfo.Hexagon.V81, NpuInfo.hexagon("QTI SM8850", ""))
        assertEquals(NpuInfo.Hexagon.V73, NpuInfo.hexagon("", "Kalama"))
        assertNull(NpuInfo.hexagon("MT6989", "mt6989"))
    }

    @Test fun nodeAccessSeparatesMissingFromDenied() {
        assertEquals(NpuInfo.Access.NO_NODE, NpuInfo.access(listOf(File(tmp.root, "nope"))).second)
        val node = tmp.newFile("fastrpc-cdsp")
        assertEquals(NpuInfo.Access.OPEN, NpuInfo.access(listOf(File(tmp.root, "nope"), node)).second)
        node.setWritable(false)
        val absent = File(tmp.root, "no-broker")
        if (!node.canWrite()) {
            assertEquals(NpuInfo.Access.DENIED, NpuInfo.access(listOf(node), absent).second)
            assertEquals(NpuInfo.Access.BROKERED, NpuInfo.access(listOf(node), tmp.newFile("dsp-service.xml")).second)
        }
    }

    @Test fun usableNeedsChipNodeAndRuntime() {
        val ok = NpuInfo.Status(NpuInfo.Hexagon.V79, "/dev/fastrpc-cdsp", NpuInfo.Access.OPEN, true)
        assertTrue(ok.usable)
        assertTrue(ok.copy(access = NpuInfo.Access.BROKERED).usable)
        assertFalse(ok.copy(access = NpuInfo.Access.DENIED).usable)
        assertFalse(ok.copy(qnnRuntime = false).usable)
        assertFalse(ok.copy(hexagon = null).usable)
    }

    @Test fun runtimeIsBundledOnlyWhenEveryLibraryIsPresent() {
        NpuInfo.QNN_LIBS.dropLast(1).forEach { File(tmp.root, it).createNewFile() }
        assertFalse(NpuInfo.detect(tmp.root, NpuInfo.Hexagon.V79).qnnRuntime)
        File(tmp.root, NpuInfo.QNN_LIBS.last()).createNewFile()
        assertTrue(NpuInfo.detect(tmp.root, NpuInfo.Hexagon.V79).qnnRuntime)
    }
}
