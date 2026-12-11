package com.droiddeck.launcher.session

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleBridgeVersionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tree(name: String, nvngx: String): File {
        val dir = tmp.newFolder(name)
        for (file in UpscaleComponent.BRIDGE_FILES) {
            File(dir, file).apply { parentFile?.mkdirs() }.writeText(if (file.endsWith("/nvngx.dll")) nvngx else file)
        }
        return dir
    }

    @Test fun aChangedDllWithTheSameSizeAndDateIsANewVersion() {
        val old = tree("old", "aaaa")
        val new = tree("new", "bbbb")
        for (file in UpscaleComponent.BRIDGE_FILES) {
            File(old, file).setLastModified(0)
            File(new, file).setLastModified(0)
        }
        assertNotEquals(UpscaleComponent.localVersion(old), UpscaleComponent.localVersion(new))
    }

    @Test fun theSameFilesWithOtherDatesAreTheSameVersion() {
        val a = tree("a", "same")
        val b = tree("b", "same")
        File(b, UpscaleComponent.BRIDGE_FILES.first()).setLastModified(1_000_000)
        assertEquals(UpscaleComponent.localVersion(a), UpscaleComponent.localVersion(b))
    }
}
