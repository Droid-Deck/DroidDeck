package com.droiddeck.launcher.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SteamVrServerTest {
    @get:Rule val proc = TemporaryFolder()

    @Test fun liveAndFrozenServersNeedNoXrFocusRecord() {
        fun running() = SteamVr.serverRunning(proc.root) { it.name != "300" }
        assertNull(running())
        File(proc.newFolder("100"), "stat").writeText("100 (app) S 0")
        File(proc.newFolder("300"), "stat").writeText("300 (vrserver) S 0")
        assertEquals(false, running())
        val server = File(proc.newFolder("200"), "stat")
        assertNull(running())
        for (state in listOf("R", "S", "T", "t")) {
            server.writeText("200 (vrserver) $state 0")
            assertEquals(true, running())
        }
        server.writeText("200 (vrserver) Z 0")
        assertEquals(false, running())
        server.writeText("incomplete")
        assertNull(running())
    }
}
