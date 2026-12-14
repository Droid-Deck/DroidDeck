package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A bridge session never loads the Mali compat implicit layer (tools/venus/layer, made for the Venus route) over the bridge's ICD. */
class MaliCompatLayerTest {
    private fun repoFile(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, rel).isFile) dir = dir.parentFile
        return File(dir!!, rel)
    }

    @Test fun theSessionServiceAddsItOnTheBridgePathOnly() {
        val src = repoFile("app/src/main/java/com/droiddeck/launcher/session/SessionService.kt").readText()
        val bridge = src.substringAfter("private fun startVkBridge(").substringBefore("\n    private fun ")
        assertTrue("startVkBridge does not keep the Mali compat layer out", bridge.contains("MaliCompatLayer.env(true)"))
        assertTrue("the layer's env is added outside the bridge path", src.split("MaliCompatLayer.env(").size == 2)
    }

    @Test fun bridgeSessionsDisableTheLayerByTheManifestsOwnKey() {
        // org.json is a stub in plain unit tests: read the manifest's disable_environment by pattern.
        val m = Regex(""""disable_environment"\s*:\s*\{\s*"([A-Z0-9_]+)"\s*:\s*"([^"]*)"""")
            .find(repoFile("tools/venus/layer/VkLayer_droiddeck_mali_compat.json").readText())
        assertTrue("no disable_environment in the layer manifest", m != null)
        assertTrue(MaliCompatLayer.env(bridge = true).contains("${m!!.groupValues[1]}=${m.groupValues[2]}"))
        assertTrue(MaliCompatLayer.env(bridge = true).contains("DROIDDECK_MALI_COMPAT=0"))
    }

    @Test fun otherSessionsLeaveItAlone() {
        assertEquals(emptyList<String>(), MaliCompatLayer.env(bridge = false))
    }
}
