package com.droiddeck.launcher.agent

import android.os.Looper
import com.droiddeck.launcher.core.AddonPack
import com.droiddeck.launcher.runtime.GuestDnsServer
import com.droiddeck.launcher.runtime.GuestNameService
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import com.droiddeck.launcher.runtime.LinuxRuntimeRootPrefixTest
import java.io.File
import java.io.IOException
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [LinuxRuntimeRootPrefixTest.Uname::class])
class AgentGuestStartTest {
    private val app = RuntimeEnvironment.getApplication()
    private val root = LinuxRuntime.rootDir(app).apply { mkdirs() }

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

    @Test(timeout = 20_000) fun theResolverIsLentOnlyWhileACommandRuns() {
        patchedProot()
        AddonPack.PROOT.file(app, "libproot.so").apply { writeText("#!/bin/sh\nread line\n"); assertTrue(setExecutable(true)) }
        val port = File(root, GuestDnsServer.PORT_FILE)
        val child = AgentHost.guest(app, listOf("true"), connectAdb = false)
        assertTrue(child.isAlive)
        assertTrue(port.isFile)
        child.outputStream.close()
        child.waitFor()
        while (port.exists()) Thread.sleep(10)
        assertNull(GuestDnsServer.currentPort(root))
    }

    @Test fun aCommandThatCannotStartGivesTheResolverBack() {
        assertThrows(IOException::class.java) { AgentHost.guest(app, listOf("true"), connectAdb = false) }
        assertFalse(File(root, GuestDnsServer.PORT_FILE).exists())
    }

    @Test fun aTurnStoppedAfterTheDnsWaitIsNotStarted() {
        patchedProot()
        var checks = 0
        assertThrows(IOException::class.java) {
            AgentHost.guest(app, listOf("true"), connectAdb = false, requirePatchedProot = true, stillRunning = { ++checks < 2 })
        }
        assertEquals(2, checks)
    }

    @Test(timeout = 20_000) fun aTurnStartsWithoutRedirectionWhenTheResolverCannotOpen() {
        patchedProot()
        AddonPack.PROOT.file(app, "libproot.so").apply { writeText("#!/bin/sh\necho port:\${PROOT_DNS_PORT-none}\n"); assertTrue(setExecutable(true)) }
        File(root, GuestNameService.DIR.trimStart('/')).apply { parentFile!!.mkdirs(); writeText("") }
        val child = AgentHost.guest(app, listOf("true"), connectAdb = false, requirePatchedProot = true, stillRunning = {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
            true
        })
        assertFalse(Thread.currentThread().isInterrupted)
        assertEquals("port:none", child.inputStream.bufferedReader().readText().trim())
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

    @Test(timeout = 20_000) fun aModelListStopsWaitingForABusyRuntime() {
        patchedProot()
        val maintenance = LinuxRuntimeInstaller.beginMaintenance(app, "busy")!!
        try {
            val clock = Thread { while (!Thread.interrupted()) { ShadowSystemClock.advanceBy(Duration.ofSeconds(1)); Thread.yield() } }.apply { isDaemon = true; start() }
            val stopped = assertThrows(IOException::class.java) { AgentSetup.fetch(app, "http://localhost/v1/models", null) }
            clock.interrupt()
            clock.join()
            assertFalse(Thread.currentThread().isInterrupted)
            assertEquals("The command was stopped before it started.", stopped.message)
        } finally {
            maintenance.run(null) { null }
        }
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
