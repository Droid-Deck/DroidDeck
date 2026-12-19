package com.droiddeck.launcher.core

import com.droiddeck.launcher.gpu.GpuInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DeviceSupportTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun present(name: String): File = tmp.newFile(name)
    private fun absent(name: String): File = File(tmp.root, name)

    @Test fun adrenoIsFoundByTheKgslNodeWhenSysfsAndTheHalPathAreHidden() {
        assertTrue(DeviceSupport.adreno(present("kgsl-3d0"), absent("sysfs"), absent("vulkan.adreno.so")))
    }

    @Test fun adrenoIsStillFoundBySysfsAlone() {
        assertTrue(DeviceSupport.adreno(absent("kgsl-3d0"), present("sysfs"), absent("vulkan.adreno.so")))
    }

    @Test fun adrenoIsStillFoundByTheHalAlone() {
        assertTrue(DeviceSupport.adreno(absent("kgsl-3d0"), absent("sysfs"), present("vulkan.adreno.so")))
    }

    @Test fun aGpuWithoutKgslOrTheAdrenoHalIsNotAdreno() {
        assertFalse(DeviceSupport.adreno(absent("kgsl-3d0"), absent("sysfs"), absent("vulkan.adreno.so")))
    }

    @Test fun adrenoIsNamedByItsVulkanDriverWhenTheNodesAreHidden() {
        val name = "Adreno (TM) 618"
        assertTrue(DeviceSupport.adreno(absent("kgsl-3d0"), absent("sysfs"), absent("vulkan.adreno.so"), name))
        assertEquals(GpuInfo.Family.A6XX, GpuInfo.familyOf(true, GpuInfo.threeDigits(name)))
    }

    @Test fun otherVulkanDriversAreNotAdreno() {
        for (name in listOf("Mali-G720-Immortalis MC12", "Samsung Xclipse 920", "PowerVR Rogue GE8320", "", null)) {
            assertFalse("$name must not be Adreno", DeviceSupport.adreno(absent("kgsl-3d0"), absent("sysfs"), absent("vulkan.adreno.so"), name))
        }
    }

    @Test fun runtimeDownloadAcceptsOnlyRecognizedGraphicsBackends() {
        assertTrue(DeviceSupport.graphicsAvailable(adreno = true, powerVrReady = false))
        assertTrue(DeviceSupport.graphicsAvailable(adreno = false, powerVrReady = true))
        // A PowerVR HAL without usable DRM access also reaches this unavailable case.
        assertFalse(DeviceSupport.graphicsAvailable(adreno = false, powerVrReady = false))
    }

    @Test fun bridgeServesEveryNonAdrenoWithoutASystemDriverRoute() {
        assertTrue(DeviceSupport.bridgeUsable(adreno = false, systemDriverReady = false))
        assertFalse(DeviceSupport.bridgeUsable(adreno = true, systemDriverReady = false))
        assertFalse(DeviceSupport.bridgeUsable(adreno = false, systemDriverReady = true))
    }
}
