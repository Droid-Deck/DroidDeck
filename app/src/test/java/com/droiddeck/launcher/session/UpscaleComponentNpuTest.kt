package com.droiddeck.launcher.session

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleComponentNpuTest {
    @get:Rule val tmp = TemporaryFolder()

    private val runtime = listOf("libQnnHtp.so", "libQnnHtpPrepare.so", "libQnnSystem.so")

    private fun vendor(libs: List<String>, listed: List<String> = libs): Pair<File, File> {
        val dir = tmp.newFolder("lib64")
        libs.forEach { File(dir, it).writeText("") }
        val list = tmp.newFile("public.libraries.txt")
        list.writeText("# vendor libraries apps may load\n" + listed.joinToString("\n") { "$it 64" } + "\n")
        return dir to list
    }

    @Test fun thePhonesOwnRuntimeNamesItsHtpGeneration() {
        val (dir, list) = vendor(runtime + listOf("libQnnHtpV85Stub.so", "libcdsprpc.so"))
        assertEquals("v85", UpscaleComponent.systemNpuArch(dir, list))
    }

    @Test fun librariesTheVendorDoesNotOfferToAppsDoNotCount() {
        val libs = runtime + "libQnnHtpV85Stub.so"
        val (dir, list) = vendor(libs, listed = libs - "libQnnHtpPrepare.so")
        assertNull(UpscaleComponent.systemNpuArch(dir, list))
    }

    @Test fun twoStubGenerationsAreAmbiguous() {
        val (dir, list) = vendor(runtime + listOf("libQnnHtpV79Stub.so", "libQnnHtpV81Stub.so"))
        assertNull(UpscaleComponent.systemNpuArch(dir, list))
    }

    @Test fun noPublicLibraryListMeansNoSystemRuntime() {
        assertNull(UpscaleComponent.systemNpuArch(tmp.newFolder("empty"), File(tmp.root, "missing.txt")))
    }

    @Test fun theOdinsDragonwingChipUsesTheV79Files() {
        assertEquals("v79", UpscaleComponent.packArch("CQ8725S", "sun"))
        assertEquals("v79", UpscaleComponent.packArch("SM8750P", "sun"))
        assertEquals("v81", UpscaleComponent.packArch("SM8850", "canoe"))
        assertEquals("v79", UpscaleComponent.packArch("", "sun"))
        assertEquals("v81", UpscaleComponent.packArch("", "canoe"))
        // The Retroid Pocket Duo shares the "sun" platform but has no NPU these files serve.
        assertNull(UpscaleComponent.packArch("CQ7790S", "sun"))
        assertNull(UpscaleComponent.packArch("SM8650", "pineapple"))
    }

    @Test fun fastRpcNeedsTheDeviceNodeAndTheLibrary() {
        val node = tmp.newFile("fastrpc-cdsp").path
        val lib = tmp.newFile("libcdsprpc.so").path
        val missing = File(tmp.root, "missing").path
        assertTrue(UpscaleComponent.fastRpcNow(listOf(missing, node), listOf(lib)))
        assertFalse(UpscaleComponent.fastRpcNow(listOf(missing), listOf(lib)))
        assertFalse(UpscaleComponent.fastRpcNow(listOf(node), listOf(missing)))
    }

    @Test fun anNpuSwitchedOffIsNamedNotHidden() {
        assertNull(UpscaleComponent.npu("CQ8725S", fastRpc = false))
        assertEquals("v79", UpscaleComponent.npuOffArch("CQ8725S", fastRpc = false))
        assertNull(UpscaleComponent.npuOffArch("CQ8725S", fastRpc = true))
        assertEquals(UpscaleComponent.Npu("v79", systemLibs = false), UpscaleComponent.npu("CQ8725S", fastRpc = true))
        assertNull(UpscaleComponent.npuOffArch("SM8650", fastRpc = false))
    }

    @Test fun statusSizesAreParsed() {
        assertEquals(1280 to 720, UpscaleComponent.parseSize("1280x720"))
        assertNull(UpscaleComponent.parseSize("0x0"))
        assertNull(UpscaleComponent.parseSize(""))
        assertNull(UpscaleComponent.parseSize(null))
    }

    @Test fun theOdinsNpuIsOffUntilFastRpcIsThere() {
        assertTrue(UpscaleComponent.npuSwitchedOff("CQ8725S", fastRpc = false))
        assertFalse(UpscaleComponent.npuSwitchedOff("CQ8725S", fastRpc = true))
        // A chip without an NPU these files serve is never "off".
        assertFalse(UpscaleComponent.npuSwitchedOff("SM8650", fastRpc = false))
    }
}
