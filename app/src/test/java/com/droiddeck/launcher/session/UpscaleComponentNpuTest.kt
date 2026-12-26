package com.droiddeck.launcher.session

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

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

    @Test fun theManifestAsksForEveryPhoneLibraryTheUpscalerOpens() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element
        val asked = (0 until application.childNodes.length).mapNotNull { application.childNodes.item(it) as? Element }
            .filter { it.tagName == "uses-native-library" }
            .associate { it.getAttribute("android:name") to it.getAttribute("android:required") }
        UpscaleComponent.SYSTEM_QNN.forEach { assertEquals(it, "false", asked[it]) }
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
        assertNull(UpscaleComponent.packArch("SM8450", "taro"))
    }

    @Test fun adreno740AndNewerChipsGetTheirOwnNpuFiles() {
        assertEquals("v73", UpscaleComponent.packArch("SM8550", "kalama"))
        assertEquals("v73", UpscaleComponent.packArch("QCS8550", "kalama"))
        assertEquals("v73", UpscaleComponent.packArch("SM8635", "cliffs"))
        assertEquals("v75", UpscaleComponent.packArch("SM8650", "pineapple"))
        assertEquals("v75", UpscaleComponent.packArch("SM8735", ""))
        assertEquals("v75", UpscaleComponent.packArch("SG8350P", "pineapple"))
        assertEquals("v73", UpscaleComponent.packArch("", "kalama"))
        assertEquals("v75", UpscaleComponent.packArch("", "pineapple"))
    }

    @Test fun onlyThisNpusStubAndSkelAreFetched() {
        val npu = setOf(UpscaleComponent.Group.NPU)
        val v73 = UpscaleComponent.wantedFiles(npu, "v73").map { it.relative.substringAfterLast('/') }
        assertTrue("libQnnHtpV73Stub.so" in v73 && "libQnnHtpV73Skel.so" in v73 && "libQnnHtp.so" in v73)
        assertFalse(v73.any { it.startsWith("libQnnHtpV79") || it.startsWith("libQnnHtpV81") || it.startsWith("libQnnHtpV75") })
        assertEquals(UpscaleComponent.FILES.count { it.group == UpscaleComponent.Group.NPU }, UpscaleComponent.wantedFiles(npu, null).size)
        assertTrue(UpscaleComponent.wantedFiles(npu, "v79").all { it.url.startsWith(UpscaleComponent.NPU_RELEASE + "/") })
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
        assertNull(UpscaleComponent.npuOffArch("SM8450", fastRpc = false))
    }

    @Test fun theDspNamesTheArchitectureBeforeTheChipList() {
        assertEquals(UpscaleComponent.Npu("v73", systemLibs = false, fromDsp = true),
            UpscaleComponent.npu("SM8650", fastRpc = true, system = null) { 73 })
        assertEquals(UpscaleComponent.Npu("v79", systemLibs = false, fromDsp = true),
            UpscaleComponent.npu("CQ8725S", fastRpc = true, system = null) { 79 })
    }

    @Test fun anAnswerWithoutFilesKeepsTheChipList() {
        for (answer in listOf(0, -1, 68, 69, 85, 99))
            assertEquals(UpscaleComponent.Npu("v75", systemLibs = false),
                UpscaleComponent.npu("SM8650", fastRpc = true, system = null) { answer })
    }

    @Test fun theDspIsNotAskedWhenItsAnswerWouldNotCount() {
        val asked = { throw AssertionError("asked") }
        assertEquals(UpscaleComponent.Npu("v85", systemLibs = true), UpscaleComponent.npu("SM8650", fastRpc = true, system = "v85", asked))
        assertNull(UpscaleComponent.npu("SM8650", fastRpc = false, system = null, asked))
        assertNull(UpscaleComponent.npu("CQ7790S", fastRpc = true, system = null, asked))
    }

    @Test fun anAnswerThatComesTooLateDoesNotChangeTheArchitectureInUse() {
        val query = CompletableFuture<Int>()
        val settled = AtomicReference<Int?>(null)
        assertEquals(0, UpscaleComponent.settledArch(query, settled, canWait = false, waitMs = 0))
        assertNull(settled.get())
        assertEquals(0, UpscaleComponent.settledArch(query, settled, canWait = true, waitMs = 1))
        query.complete(73)
        assertEquals(0, UpscaleComponent.settledArch(query, settled, canWait = true, waitMs = 1))
        assertEquals(0, UpscaleComponent.settledArch(query, settled, canWait = false, waitMs = 0))
    }

    @Test fun anAnswerInTimeIsUsedByEveryCaller() {
        val settled = AtomicReference<Int?>(null)
        val query = CompletableFuture.completedFuture(73)
        assertEquals(73, UpscaleComponent.settledArch(query, settled, canWait = false, waitMs = 0))
        assertEquals(73, UpscaleComponent.settledArch(CompletableFuture(), settled, canWait = true, waitMs = 1))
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
        assertFalse(UpscaleComponent.npuSwitchedOff("SM8450", fastRpc = false))
    }
}
