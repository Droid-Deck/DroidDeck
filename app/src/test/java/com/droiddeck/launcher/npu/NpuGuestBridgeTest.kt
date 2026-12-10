package com.droiddeck.launcher.npu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class NpuGuestBridgeTest {
    @get:Rule val temp = TemporaryFolder()
    private val files get() = File(temp.root, "files")
    private val libraries get() = File(temp.root, "lib")

    @Test fun disabledFsrDoesNotActivateTheBridge() {
        installAssets()
        assertNotNull(config())
        assertNull(config("VELA_NPU=1", "VELA_NPU=0"))
        assertNull(config("VELA_NPU=0", "VELA_NPUSR=0"))
    }

    @Test fun missingAssetsLeaveTheEnvironmentUntouched() {
        val environment = mutableListOf("VELA_NPU=1", "VK_ADD_IMPLICIT_LAYER_PATH=/opt/other")
        val original = environment.toList()
        assertNull(NpuGuestBridge.config(files, libraries, environment))
        val root = installAssets()
        for (asset in listOf(
            File(root, "layers/VkLayer_VELA_npu.json"),
            File(root, "layers/libVkLayer_VELA_npu.so"),
            File(root, "adsp/libQnnHtpV81Skel.so"),
            File(root, "graphs/v81/test.bin"),
            File(libraries, "libQnnHtpV81Stub.so"),
        )) {
            check(asset.delete())
            NpuGuestBridge.config(files, libraries, environment)?.configureEnvironment(environment)
            assertEquals(original, environment)
            touch(asset)
        }
    }

    @Test fun prefersCompleteVelaDirectoryThenFallsBackToVela37() {
        val legacy = installAssets("vela37")
        assertEquals(legacy, requireNotNull(config()).root)
        val preferred = installAssets()
        assertEquals(preferred, requireNotNull(config()).root)
        File(preferred, "graphs/v81/test.bin").writeText("")
        assertEquals(legacy, requireNotNull(config()).root)
    }

    @Test fun powerModeUsesLastAssignmentAndDefaultsToAuto() {
        installAssets()
        assertEquals(NpuPowerMode.AUTO, requireNotNull(config()).power)
        assertEquals(NpuPowerMode.AUTO, requireNotNull(config("DD_NPU_POWER_MODE=auto")).power)
        assertEquals(NpuPowerMode.ECO, requireNotNull(config("DD_NPU_POWER_MODE=eco")).power)
        assertEquals(NpuPowerMode.PERF, requireNotNull(config("DD_NPU_POWER_MODE=eco", "DD_NPU_POWER_MODE=perf")).power)
        assertEquals(NpuPowerMode.AUTO, requireNotNull(config("DD_NPU_POWER_MODE=unknown")).power)
    }

    @Test fun graphListPreservesAliasesAndStripsOnlyTheBinSuffix() {
        val graphs = File(temp.root, "graphs").apply { mkdir() }
        val source = File(graphs, "nf4_k1h_540.bin").apply { writeText("graph") }
        Files.createSymbolicLink(File(graphs, "nf4_k1h.bin").toPath(), source.toPath().fileName)
        Files.createSymbolicLink(File(graphs, "dangling.bin").toPath(), graphs.toPath().resolve("missing.bin"))
        File(graphs, "directory.bin").mkdir()
        File(graphs, "empty.bin").createNewFile()
        File(graphs, "bad,name.bin").writeText("graph")
        File(graphs, "graph.bin.bak").writeText("graph")

        assertEquals(listOf("nf4_k1h", "nf4_k1h_540"), velaGraphStems(graphs))
    }

    @Test fun exposesOnlyTheLayerDirectoryAndKeepsExistingVulkanPaths() {
        val root = installAssets()
        val environment = mutableListOf("VK_ADD_IMPLICIT_LAYER_PATH=/old", "FOO=bar", "VK_ADD_IMPLICIT_LAYER_PATH=/other:/more")
        val config = requireNotNull(NpuGuestBridge.config(files, libraries, environment))

        assertEquals("${File(root, "layers").absolutePath}:/opt/droiddeck-vela", config.layerBind)
        config.configureEnvironment(environment)
        assertEquals(listOf(
            "FOO=bar", "VK_ADD_IMPLICIT_LAYER_PATH=/opt/droiddeck-vela:/other:/more", "VELA_NPU=1", "VELA_NPUSR=0",
        ), environment)
    }

    @Test fun npusrRequiresItsOwnAssetsAndDisablesFsr() {
        installAssets()
        val environment = mutableListOf("VELA_NPU=0", "VELA_NPUSR=1")
        assertNull(NpuGuestBridge.config(files, libraries, environment))
        installAssets(layer = "npusr")
        val config = requireNotNull(NpuGuestBridge.config(files, libraries, environment))
        config.configureEnvironment(environment)
        assertEquals(listOf(
            "VK_ADD_IMPLICIT_LAYER_PATH=/opt/droiddeck-vela", "VELA_NPU=0", "VELA_NPUSR=1", "VELA_NPUSR_MODEL=cunny_hq",
        ), environment)

        val withModel = mutableListOf("VELA_NPUSR=1", "VELA_NPUSR_MODEL=cunny")
        config.configureEnvironment(withModel)
        assertEquals(listOf("VELA_NPUSR_MODEL=cunny"), withModel.filter { it.startsWith("VELA_NPUSR_MODEL=") })
    }

    private fun config(vararg environment: String) = NpuGuestBridge.config(files, libraries, environment.toList())

    private fun installAssets(directory: String = "vela", layer: String = "npu"): File {
        val root = File(files, "npu/$directory")
        listOf(
            File(root, "layers/VkLayer_VELA_$layer.json"),
            File(root, "layers/libVkLayer_VELA_$layer.so"),
            File(root, "adsp/libQnnHtpV81Skel.so"),
            File(root, "graphs/v81/test.bin"),
            File(libraries, "libQnnHtp.so"),
            File(libraries, "libQnnSystem.so"),
            File(libraries, "libQnnHtpV81Stub.so"),
            File(libraries, "libQnnHtpPrepare.so"),
        ).forEach(::touch)
        return root
    }

    private fun touch(file: File) {
        file.parentFile!!.mkdirs()
        file.writeText("test")
    }
}
