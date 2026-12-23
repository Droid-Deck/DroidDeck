package com.droiddeck.launcher.glasses

import android.app.Application
import android.os.SystemClock
import com.droiddeck.launcher.agent.AgentAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LumaRgbDiagnosticTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val statusFile get() = File(context.filesDir, "spatial/rgb-diagnostic.json")

    @Before fun reset() { statusFile.delete(); statusFile.parentFile?.mkdirs() }

    @Test fun workerChecksTheOriginalGrantInTheAppProcess() {
        AgentAccess.setCommandsEnabled(context, true)
        try {
            val binder = LumaRgbDiagnostic.grantBinder(context, AgentAccess.requireCommandGrant(context), context.cacheDir)
            val intent = android.content.Intent().putExtras(android.os.Bundle().apply { putBinder("grant", binder) })
            val remote = intent.extras!!.getBinder("grant")
            assertTrue(LumaRgbDiagnostic.grantValid(remote))
            checkNotNull(LumaRgbDiagnostic.watchGrant(remote)).close()
            AgentAccess.setCommandsEnabled(context, false)
            AgentAccess.setCommandsEnabled(context, true)
            assertFalse(LumaRgbDiagnostic.grantValid(remote))
            assertEquals(null, LumaRgbDiagnostic.watchGrant(remote))
            assertFalse(LumaRgbDiagnostic.grantValid(null))
            assertFalse(LumaRgbDiagnostic.grantValid(android.os.Binder()))
            val renewed = LumaRgbDiagnostic.grantBinder(context, AgentAccess.requireCommandGrant(context), context.cacheDir)
            assertTrue(LumaRgbDiagnostic.grantValid(renewed))
        } finally {
            AgentAccess.setCommandsEnabled(context, false)
        }
    }

    @Test fun aRevokedWorkerFailsBeforeAccessingEitherCameraTransport() {
        val captures = File(context.filesDir, "spatial/rgb-captures")
        for (transport in listOf("sdk", "uvc")) {
            val previous = captures.listFiles().orEmpty().toSet()
            LumaRgbDiagnostic.perform(context, "camera", transport, 640, 480, 30, 1000, null, System.nanoTime())
            val folder = captures.listFiles()!!.single { it !in previous }
            val result = JSONObject(File(folder, "frame.json").readText())
            assertEquals(transport, result.getString("transport"))
            assertEquals("failed", result.getString("state"))
            assertEquals("RGB capture authorization expired", result.getString("message"))
            assertFalse(File(folder, "rgb.jpg").exists())
            assertFalse(File(folder, "usb-descriptors.bin").exists())
        }
    }

    @Test fun revocationAfterTheWorkerCheckPreventsPublicationEvenIfCommandsReturn() {
        val folder = File(context.cacheDir, "snapshot").apply { mkdirs() }
        val bytes = byteArrayOf(1, 2, 3)
        AgentAccess.setCommandsEnabled(context, true)
        try {
            val grant = LumaRgbDiagnostic.grantBinder(context, AgentAccess.requireCommandGrant(context), folder)
            assertTrue(LumaRgbDiagnostic.grantValid(grant))
            AgentAccess.setCommandsEnabled(context, false)
            AgentAccess.setCommandsEnabled(context, true)
            assertThrows(IllegalStateException::class.java) { LumaRgbDiagnostic.saveSnapshot(folder, bytes, grant) }
            assertTrue(folder.listFiles()!!.isEmpty())
            val renewed = LumaRgbDiagnostic.grantBinder(context, AgentAccess.requireCommandGrant(context), folder)
            LumaRgbDiagnostic.saveSnapshot(folder, bytes, renewed)
            AgentAccess.setCommandsEnabled(context, false)
            assertTrue(File(folder, "rgb.jpg").readBytes().contentEquals(bytes))
        } finally {
            AgentAccess.setCommandsEnabled(context, false)
        }
    }

    @Test fun publicationIsBoundToTheAppSelectedCaptureDirectory() {
        val selected = File(context.cacheDir, "selected").apply { mkdirs() }
        val other = File(context.cacheDir, "other").apply { mkdirs() }
        AgentAccess.setCommandsEnabled(context, true)
        try {
            val grant = LumaRgbDiagnostic.grantBinder(context, AgentAccess.requireCommandGrant(context), selected)
            assertThrows(IllegalStateException::class.java) {
                LumaRgbDiagnostic.saveSnapshot(other, byteArrayOf(1), grant)
            }
            assertTrue(other.listFiles()!!.isEmpty())
            assertTrue(selected.listFiles()!!.isEmpty())
        } finally {
            AgentAccess.setCommandsEnabled(context, false)
        }
    }

    @Test fun aDeadWorkerOrPreviousBootCannotLeaveCapturePermanentlyBusy() {
        for (started in listOf(SystemClock.elapsedRealtime() - 16_000, SystemClock.elapsedRealtime() + 5_000)) {
            statusFile.writeText("""{"state":"capturing","startedMs":$started}""")
            assertEquals("failed", LumaRgbDiagnostic.status(context).getString("state"))
        }
    }

    @Test fun onlyPendingCapturesExpire() {
        statusFile.writeText("""{"state":"completed","path":"saved-capture"}""")
        assertEquals("completed", LumaRgbDiagnostic.status(context).getString("state"))
        statusFile.writeText("""{"state":"capturing","startedMs":${SystemClock.elapsedRealtime()}}""")
        assertEquals("capturing", LumaRgbDiagnostic.status(context).getString("state"))
    }

    @Test fun longerReliabilityCaptureRemainsBusyUntilItsBoundedDeadline() {
        val started = SystemClock.elapsedRealtime() - 20_000
        statusFile.writeText("""{"state":"capturing","startedMs":$started,"timeoutMs":45000}""")
        assertEquals("capturing", LumaRgbDiagnostic.status(context).getString("state"))
        statusFile.writeText("""{"state":"capturing","startedMs":${started-30_000},"timeoutMs":999999}""")
        assertEquals("failed", LumaRgbDiagnostic.status(context).getString("state"))
    }

    @Test fun terminalResultWaitsForWorkerExitBeforeAnotherRequest() {
        for (result in listOf("completed","failed")) {
            val record=JSONObject().put("state",result).put("workerPid",123).put("startedMs",1000)
            val finishing=LumaRgbDiagnostic.resolveStatus(JSONObject(record.toString()),2000,true)
            assertEquals("capturing",finishing.getString("state"))
            assertEquals("finishing",finishing.getString("phase"))
            assertEquals(result,finishing.getString("resultState"))
            assertTrue(finishing.getBoolean("busy"))
            val exited=LumaRgbDiagnostic.resolveStatus(record,2000,false)
            assertEquals(result,exited.getString("state"))
            assertFalse(exited.getBoolean("busy"))
        }
    }

    @Test fun deadWorkerFailsImmediatelyAndExpiredWorkerRemainsBusyOnlyUntilExit() {
        val record=JSONObject().put("state","capturing").put("workerPid",123).put("startedMs",1000)
        val dead=LumaRgbDiagnostic.resolveStatus(JSONObject(record.toString()),2000,false)
        assertEquals("failed",dead.getString("state"))
        assertFalse(dead.getBoolean("busy"))
        val expired=LumaRgbDiagnostic.resolveStatus(JSONObject(record.toString()),17000,true)
        assertEquals("failed",expired.getString("state"))
        assertTrue(expired.getBoolean("busy"))
        val exited=LumaRgbDiagnostic.resolveStatus(record,17000,false)
        assertEquals("failed",exited.getString("state"))
        assertFalse(exited.getBoolean("busy"))
    }
}
