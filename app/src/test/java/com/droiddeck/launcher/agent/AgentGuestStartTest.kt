package com.droiddeck.launcher.agent

import android.os.Looper
import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AgentGuestStartTest {
    private val app = RuntimeEnvironment.getApplication()
    private val root = LinuxRuntime.rootDir(app)

    private fun patchedProot() {
        for (name in listOf("libproot.so", "libproot-loader.so")) AddonPack.PROOT.file(app, name).apply { parentFile!!.mkdirs(); writeText("") }
        AddonPack.PROOT.file(app, AddonPack.COMPLETE).writeText("")
        assertTrue(LinuxRuntime.patchedProot(app))
    }

    @Test fun aGuestCommandGetsTheResolverWithoutTheNetworkDetails() {
        runCatching { AgentHost.guest(app, listOf("true"), connectAdb = false) }
        assertTrue(File(root, "etc/resolv.conf").isFile)
        assertFalse(File(root, "etc/droiddeck-network.json").exists())
    }

    @Test fun aTurnStoppedAfterTheDnsWaitIsNotStarted() {
        patchedProot()
        var checks = 0
        assertThrows(IOException::class.java) {
            AgentHost.guest(app, listOf("true"), connectAdb = false, requirePatchedProot = true, stillRunning = { ++checks < 2 })
        }
        assertEquals(2, checks)
    }

    @Test(timeout = 20_000) fun aTurnWaitsForTheRuntimeToBeReady() {
        patchedProot()
        val maintenance = LinuxRuntimeInstaller.beginMaintenance(app, "busy")!!
        var checks = 0
        val stopped = assertThrows(IOException::class.java) {
            AgentHost.guest(app, listOf("true"), connectAdb = false, requirePatchedProot = true, stillRunning = {
                if (++checks == 3) {
                    assertFalse(File(root, "etc/resolv.conf").exists())
                    maintenance.run(null) { null }
                }
                checks < 5
            })
        }
        assertEquals("The command was stopped before it started.", stopped.message)
        assertTrue(File(root, "etc/resolv.conf").isFile)
        assertFalse(LinuxRuntimeInstaller.isBusy())
    }

    @Test fun aTurnHoldsTheRuntimeUntilItIsStopped() {
        AgentHarness.byId(null).files.forEach { File(root, it.removePrefix("/")).apply { parentFile!!.mkdirs(); writeText("") } }
        AgentHost.refresh(app)
        assertFalse(AgentHost.usesRuntime)
        AgentHost.send(app, "hello")
        assertTrue(AgentHost.usesRuntime)
        AgentHost.stop(app)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AgentHost.usesRuntime)
    }
}
