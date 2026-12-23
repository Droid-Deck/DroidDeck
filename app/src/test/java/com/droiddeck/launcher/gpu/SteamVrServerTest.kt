package com.droiddeck.launcher.gpu

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SteamVrServerTest {
    @get:Rule val proc = TemporaryFolder()

    @Test fun aReplacementOrUnidentifiedServerOffersManualRecovery() {
        val focus = proc.newFile("scene-focus.json").apply { writeText("""{"serverPid":200}""") }
        val entry = proc.newFolder("200")
        File(entry, "comm").writeText("vrserver")
        val stat = File(entry, "stat")
        stat.writeText("200 (vrserver) S " + "0 ".repeat(18) + "123 0")
        val owner = SteamVr.sceneServer(focus, proc.root) { true }
        assertEquals(SteamVr.Server(200, 123), owner)
        assertNull(SteamVr.sceneServer(focus, proc.root) { false })
        focus.delete()
        assertNull(SteamVr.ownerRunning(null, proc.root) { true })
        stat.writeText("200 (vrserver) T " + "0 ".repeat(18) + "123 0")
        assertEquals(true, SteamVr.ownerRunning(owner, proc.root) { true })
        stat.writeText("200 (vrserver) S " + "0 ".repeat(18) + "456 0")
        assertNull(SteamVr.ownerRunning(owner, proc.root) { true })
        stat.writeText("200 (vrserver) Z 0")
        assertEquals(false, SteamVr.ownerRunning(owner, proc.root) { true })
        File(proc.newFolder("201"), "stat").writeText("201 (vrserver) S 0")
        assertNull(SteamVr.ownerRunning(owner, proc.root) { true })
    }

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
