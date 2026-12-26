package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SteamDeckIdentityBindsTest {
    @get:Rule val temp = TemporaryFolder()
    private val dir get() = File(temp.root, "identity")

    @Test fun disabledAndUnknownClientsLeaveTheGuestAlone() {
        assertTrue(SteamDeckIdentity.binds(dir, "arm64", false).isEmpty())
        assertTrue(SteamDeckIdentity.binds(dir, null, true).isEmpty())
        assertTrue(SteamDeckIdentity.binds(dir, "unknown", true).isEmpty())
        assertFalse(dir.exists())
    }

    @Test fun identityNeedsBothFreeSlotsAfterLibraryMounts() {
        for (arch in listOf("arm64", "x86_64")) {
            val target = File(dir, arch)
            for (room in -1..1) {
                assertTrue(SteamDeckIdentity.binds(target, arch, true, room).isEmpty())
                assertFalse(target.exists())
            }
            assertEquals(2, SteamDeckIdentity.binds(target, arch, true, 2).size)
            assertTrue(SteamDeckIdentity.binds(target, arch, true, 1).isEmpty())
        }
    }

    @Test fun armReadsNulTerminatedDeviceTreeProperties() {
        val binds = SteamDeckIdentity.binds(dir, "arm64", true)
        assertEquals(mapOf("/proc/device-tree/compatible" to "Valve\u0000",
            "/proc/device-tree/model" to "Jupiter\u0000"), contents(binds))
        assertTrue(SteamDeckIdentity.binds(dir, "arm64", false).isEmpty())
    }

    @Test fun x64ReadsDmiWithoutChangingTheDeviceTree() {
        val binds = SteamDeckIdentity.binds(dir, "x86_64", true)
        assertEquals(mapOf("/sys/devices/virtual/dmi/id/sys_vendor" to "Valve\n",
            "/sys/devices/virtual/dmi/id/product_name" to "Jupiter\n"), contents(binds))
    }

    @Test fun stagedPropertiesAreReadOnlyAndCanBeRefreshed() {
        repeat(2) {
            val binds = SteamDeckIdentity.binds(dir, "arm64", true)
            assertEquals(2, binds.size)
            for (bind in binds) {
                val property = File(bind.substringBeforeLast(':'))
                assertTrue(property.canRead())
                if (File.separatorChar == '/') {
                    val mode = java.nio.file.Files.getPosixFilePermissions(property.toPath())
                    assertFalse(mode.any { it.name.endsWith("_WRITE") })
                } else {
                    assertFalse(property.canWrite())
                }
            }
        }
    }

    private fun contents(binds: List<String>) = binds.associate {
        it.substringAfterLast(':') to File(it.substringBeforeLast(':')).readText()
    }
}
