package com.droiddeck.launcher.agent

import android.content.Context
import android.os.Process
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AgentDriversTest {
    private lateinit var context: Context

    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        AgentAccess.setCommandsEnabled(context, true)
        ShadowBinder.setCallingUid(Process.myUid())
    }

    @After fun cleanup() {
        AgentAccess.setCommandsEnabled(context, false)
        ShadowBinder.setCallingUid(Process.myUid())
    }

    private fun call(op: String, vararg kv: Pair<String, String>): JSONObject {
        val request = JSONObject().put("op", op).apply { kv.forEach { put(it.first, it.second) } }
        return AgentDrivers.handle(context, request)
    }

    @Test fun showNamesTheConfiguredSidesAndWhatIsLive() {
        SessionPrefs.setGpuDriverMode(context, SessionPrefs.GPU_DRIVERS_MIX)
        SessionPrefs.setAndroidDriver(context, TurnipDriver.AUTO)
        SessionPrefs.setLinuxDriver(context, "")

        val reply = call("show")
        assertEquals("mix", reply.getString("mode"))
        val android = (0 until reply.getJSONArray("android").length())
            .map { reply.getJSONArray("android").getJSONObject(it) }
        val auto = android.first { it.getString("id") == TurnipDriver.AUTO }
        assertTrue(auto.getBoolean("selected"))
        val linux = (0 until reply.getJSONArray("linux").length())
            .map { reply.getJSONArray("linux").getJSONObject(it) }
        val default = linux.first { it.getString("id") == "" }
        assertEquals("builtin", default.getString("detail"))
        assertTrue(default.getBoolean("selected"))
        assertEquals(false, reply.getJSONObject("session").getBoolean("running"))
    }

    @Test fun selectingAutoPersistsLikeARowTap() {
        SessionPrefs.setGpuDriverMode(context, SessionPrefs.GPU_DRIVERS_MIX)
        val reply = call("select", "id" to TurnipDriver.AUTO, "side" to "android")
        assertTrue(reply.getBoolean("ok"))
        assertEquals(SessionPrefs.GPU_DRIVERS_AUTO, SessionPrefs.gpuDriverMode(context))
        assertEquals(TurnipDriver.AUTO, SessionPrefs.androidDriver(context))
        assertTrue(reply.isNull("effect"))
    }

    @Test fun anEmptyLinuxIdSelectsTheBuiltinDefault() {
        SessionPrefs.setLinuxDriver(context, "some-driver")
        val reply = call("select", "id" to "", "side" to "linux")
        assertTrue(reply.getBoolean("ok"))
        assertEquals("", SessionPrefs.linuxDriver(context))
        assertEquals(SessionPrefs.GPU_DRIVERS_MIX, SessionPrefs.gpuDriverMode(context))
        assertTrue(reply.isNull("effect"))
    }

    @Test fun anUnknownDriverIdIsRefused() {
        for (side in listOf("linux", "android")) {
            try {
                call("select", "id" to "no-such-driver", "side" to side)
                fail("expected NOT_FOUND for $side")
            } catch (e: AgentException) {
                assertEquals("NOT_FOUND", e.code)
                assertTrue(e.message!!.contains("driver show"))
            }
        }
        assertEquals("", SessionPrefs.linuxDriver(context))
    }

    @Test fun aSelectWithoutAnIdIsRefused() {
        try {
            call("select")
            fail("expected INVALID_REQUEST")
        } catch (e: AgentException) {
            assertEquals("INVALID_REQUEST", e.code)
        }
    }

    @Test fun showNeedsNoToggleAndSelectNeedsTheToggle() {
        AgentAccess.setCommandsEnabled(context, false)
        assertEquals("driver", call("show").getString("command"))
        try {
            call("select", "id" to TurnipDriver.AUTO, "side" to "android")
            fail("expected AGENT_COMMANDS_DISABLED")
        } catch (e: AgentException) {
            assertEquals("AGENT_COMMANDS_DISABLED", e.code)
        }
    }

    @Test fun theEffectIsNextSessionWhileAnotherDriverRuns() {
        try {
            SessionPrefs.setGpuDriverMode(context, SessionPrefs.GPU_DRIVERS_AUTO)
            SessionPrefs.setLinuxDriver(context, "old-linux")
            SessionState.running = true
            SessionState.runtimeDriver = "DD-Turnip_v1.9.0"
            val reply = call("select", "id" to "", "side" to "linux")
            assertEquals("next-session", reply.getString("effect"))
            val session = reply.getJSONObject("selectedNow").getJSONObject("session")
            assertEquals("DD-Turnip_v1.9.0", session.getString("liveLinux"))
        } finally {
            SessionState.running = false
            SessionState.runtimeDriver = null
        }
    }
}
