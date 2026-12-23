package com.droiddeck.launcher.agent

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import com.droiddeck.launcher.R
import com.droiddeck.launcher.glasses.Glasses
import com.droiddeck.launcher.glasses.VitureSdk
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.ProotFastPath
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.nio.file.Files

internal fun withSdkLink(test: () -> Unit) {
    val link = Glasses::class.java.getDeclaredField("link").apply { isAccessible = true }
    val original = link.get(null)
    val sdk = com.droiddeck.launcher.glasses.VitureDeviceLink::class.java
    link.set(null, java.lang.reflect.Proxy.newProxyInstance(sdk.classLoader, arrayOf(sdk)) { _, _, _ ->
        error("A refused request cannot touch the device")
    })
    try { test() } finally { link.set(null, original) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AgentSecurityTest {
    private lateinit var context: Context

    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        AgentAccess.setCommandsEnabled(context, false)
        ShadowBinder.setCallingUid(Process.myUid())
        ShadowLog.clear()
    }

    @After fun cleanup() {
        ShadowBinder.setCallingUid(Process.myUid())
        AgentAccess.setCommandsEnabled(context, false)
    }

    private fun refused(code: String, action: () -> Unit): AgentException {
        try {
            action()
            throw AssertionError("Expected $code")
        } catch (e: AgentException) {
            assertEquals(code, e.code)
            return e
        }
    }

    private fun call(provider: AgentBridgeProvider, method: String, request: JSONObject = JSONObject()): JSONObject {
        val extras = Bundle().apply {
            putString("request", Base64.encodeToString(request.toString().toByteArray(), Base64.NO_WRAP))
        }
        return JSONObject(provider.call(method, null, extras).getString("json")!!)
    }

    @Test fun commandsRequireTheToggleInEveryBuild() {
        assertFalse(AgentAccess.commandsAllowed(context))
        refused("AGENT_COMMANDS_DISABLED") { AgentAccess.requireCommands(context) }
        AgentAccess.setCommandsEnabled(context, true)
        assertTrue(AgentAccess.commandsAllowed(context))
        AgentAccess.requireCommands(context)
        AgentAccess.setCommandsEnabled(context, false)
        assertFalse(AgentAccess.commandsAllowed(context))
    }

    @Test fun disablingInvalidatesOldGrantsBeforeAListenerCanEnableCommandsAgain() {
        val prefs = context.getSharedPreferences(AgentAccess.PROTECTED_PREFS, Context.MODE_PRIVATE)
        fun capture(): AgentAccess.CommandGrant {
            lateinit var grant: AgentAccess.CommandGrant
            AgentAccess.dispatchUiAction(context) { grant = checkNotNull(AgentAccess.requireCommandsForUiAction()) }
            return grant
        }
        AgentAccess.setCommandsEnabled(context, true)
        val original = capture()
        var renewed: AgentAccess.CommandGrant? = null
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "commands" && !AgentAccess.commandsEnabled(context)) {
                AgentAccess.setCommandsEnabled(context, true)
                renewed = capture()
                assertFalse(original.isValid(context))
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            AgentAccess.setCommandsEnabled(context, false)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(original.isValid(context))
            assertTrue(checkNotNull(renewed).isValid(context))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test fun theRefusalNamesTheSetupTabThatHoldsTheToggle() {
        val refusal = refused("AGENT_COMMANDS_DISABLED") { AgentAccess.requireCommands(context) }
        val tab = context.getString(R.string.setup_tab_diagnostics)
        val toggle = context.getString(R.string.setup_agent_commands)
        assertTrue(refusal.message, refusal.message!!.contains("Setup > $tab > $toggle"))
    }

    @Test fun runCannotBypassTheToggle() {
        refused("AGENT_COMMANDS_DISABLED") { AgentAccess.requireStart(context, JSONObject().put("mode", "run")) }
        AgentAccess.requireStart(context, JSONObject().put("mode", "steam"))
        AgentAccess.requireStart(context, JSONObject().put("mode", "desktop"))
        val blocked = Robolectric.buildActivity(AgentStartActivity::class.java).get()
        val start = AgentStartActivity::class.java.getDeclaredMethod("startSession", JSONObject::class.java).apply { isAccessible = true }
        val request = JSONObject().put("mode", "run").put("program", "/usr/bin/sh")
        start.invoke(blocked, request)
        assertTrue(blocked.isFinishing)
        assertNull(shadowOf(blocked).nextStartedActivity)
        AgentAccess.setCommandsEnabled(context, true)
        AgentAccess.requireStart(context, JSONObject().put("mode", "run"))
        val allowed = Robolectric.buildActivity(AgentStartActivity::class.java).get()
        start.invoke(allowed, request)
        assertEquals("/usr/bin/sh", shadowOf(allowed).nextStartedActivity.getStringExtra("program"))
    }

    @Test fun disconnectedHeadTrackingIsAnAsynchronousPreferenceOnly() {
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        val request = JSONObject().put("op", "set").put("key", "headTracking").put("value", "on")
        val reply = call(provider, "glasses", request)
        assertTrue(reply.getBoolean("ok"))
        assertTrue(reply.getBoolean("pending"))
    }

    @Test fun selectingHostTrackingThroughTheBridgeRequiresCommandAccess() = withSdkLink {
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        for (key in listOf("3dof", "headTracking")) {
            for (value in listOf("1", "True", "ON")) {
                val request = JSONObject().put("op", "set").put("key", key).put("value", value)
                assertEquals("AGENT_COMMANDS_DISABLED", call(provider, "glasses", request).getJSONObject("error").getString("code"))
            }
        }
    }

    @Test fun abandonedUiRequestNeverClicksAfterTheMainThreadResumes() {
        val clicked = java.util.concurrent.atomic.AtomicBoolean()
        val task = java.util.concurrent.FutureTask {
            runCatching { AgentUi.onMain(timeoutMs = 30) { clicked.set(true) } }.exceptionOrNull()
        }
        Thread(task).start()
        val failure = task.get(3, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("TIMEOUT", (failure as AgentException).code)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(clicked.get())
    }

    @Test fun agentClicksCheckTrackingAuthorityBeforePostingAndLeaveWearerControlsAlone() = withSdkLink {
        val actions = listOf<() -> Unit>(
            { Glasses.setHeadTracking(true) },
            { Glasses.set3dof(true) },
            { Glasses.setVitureNativeMode(false) },
            { Glasses.setVitureControl(VitureSdk.CONTROL_NATIVE_DOF, 0f) },
        )
        for (action in actions) {
            refused("AGENT_COMMANDS_DISABLED") { AgentAccess.dispatchUiAction(context, action) }
            action()
        }
        AgentAccess.dispatchUiAction(context) {
            Glasses.set3dof(false)
            Glasses.setHeadTracking(false)
        }
        AgentAccess.setCommandsEnabled(context, true)
        for (action in actions) AgentAccess.dispatchUiAction(context, action)
    }

    @Test fun providerRefusesPrivilegedMethodsBeforePerformingThem() {
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        for (method in listOf("guest", "cdp", "override", "prefs", "env")) {
            assertEquals(method, "AGENT_COMMANDS_DISABLED", call(provider, method).getJSONObject("error").getString("code"))
        }
        assertFalse(call(provider, "access").getBoolean("commands"))
        assertTrue(call(provider, "state").getBoolean("ok"))
    }

    @Test fun providerChecksCallerPermissionBeforeDecoding() {
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        ShadowBinder.setCallingUid(Process.myUid() + 10001)
        try {
            provider.call("access", null, Bundle().apply { putString("request", "invalid") })
            throw AssertionError("Expected permission refusal")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("DUMP"))
        }
    }

    @Test fun oversizedRequestsAreRefused() {
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        val response = provider.call("access", null, Bundle().apply { putString("request", "A".repeat(256 * 1024 + 1)) })
        assertEquals("INVALID_REQUEST", JSONObject(response.getString("json")!!).getJSONObject("error").getString("code"))
    }

    @Test fun oversizedResponsesReturnAnErrorInsteadOfOverflowingBinder() {
        AgentAccess.setCommandsEnabled(context, true)
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putString("large", "x".repeat(400 * 1024)).commit()
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        val response = call(provider, "prefs", JSONObject().put("file", "session"))
        assertEquals("RESPONSE_TOO_LARGE", response.getJSONObject("error").getString("code"))
    }

    @Test fun invalidTimeoutsAreRefusedBeforeDispatchingToTheGuest() {
        AgentAccess.setCommandsEnabled(context, true)
        val provider = Robolectric.buildContentProvider(AgentBridgeProvider::class.java).create().get()
        for (value in listOf("NaN", "Infinity", "invalid", "0", "601")) {
            val response = call(provider, "guest", JSONObject().put("timeout", value))
            assertEquals(value, "INVALID_REQUEST", response.getJSONObject("error").getString("code"))
        }
    }

    @Test fun directEnvironmentAndPreferenceCallsAlsoRequireConsent() {
        refused("AGENT_COMMANDS_DISABLED") { AgentEnv.list(context) }
        refused("AGENT_COMMANDS_DISABLED") { AgentEnv.set(context, listOf("TEST=value"), false) }
        refused("AGENT_COMMANDS_DISABLED") { AgentEnv.clear(context, "all") }
        refused("AGENT_COMMANDS_DISABLED") { AgentEnv.override(context, "gamescope") }
        refused("AGENT_COMMANDS_DISABLED") { AgentPrefs.get(context, "session") }
        refused("AGENT_COMMANDS_DISABLED") { AgentPrefs.set(context, "session", "test", "bool", "true") }
    }

    @Test fun disablingDiscardsEnvironmentAndBinaryOverrides() {
        AgentAccess.setCommandsEnabled(context, true)
        AgentEnv.set(context, listOf("NEXT=one"), false)
        AgentEnv.set(context, listOf("PERSISTENT=two"), true)
        File(AgentEnv.inbox(context).apply { mkdirs() }, "gamescope").writeText("test binary")
        AgentEnv.override(context, "gamescope")
        val installed = File(LinuxRuntime.rootDir(context), "opt/droiddeck-agent/bin/gamescope")
        assertTrue(installed.isFile)
        AgentAccess.setCommandsEnabled(context, false)
        assertFalse(installed.exists())
        assertTrue(AgentEnv.beginSession(context).isEmpty())
        AgentAccess.setCommandsEnabled(context, true)
        val state = AgentEnv.list(context)
        for (key in listOf("pending", "persistent", "active", "pendingOverrides", "activeOverrides")) {
            assertEquals(key, 0, state.getJSONArray(key).length())
        }
    }

    @Test fun oldPersistedExperimentsCannotApplyWhileDisabled() {
        File(context.filesDir, "agent-env.json").writeText("""{"pending":["TEST=one"],"persistent":["TEST=two"]}""")
        assertTrue(AgentEnv.beginSession(context).isEmpty())
        AgentAccess.setCommandsEnabled(context, true)
        assertEquals(0, AgentEnv.list(context).getJSONArray("persistent").length())
    }

    @Test fun authorisedExperimentsKeepTheirSessionLifecycle() {
        AgentAccess.setCommandsEnabled(context, true)
        AgentEnv.set(context, listOf("TEST=old", "STICKY=1"), true)
        AgentEnv.set(context, listOf("TEST=new"), false)
        assertEquals(listOf("TEST=old", "STICKY=1", "TEST=new"), AgentEnv.beginSession(context))
        AgentEnv.endSession(context)
        assertEquals(listOf("TEST=old", "STICKY=1"), AgentEnv.beginSession(context))
    }

    @Test fun binaryOverridesPreserveTheRuntimeSearchPathForOneSession() {
        AgentAccess.setCommandsEnabled(context, true)
        File(AgentEnv.inbox(context).apply { mkdirs() }, "gamescope").writeText("test binary")
        AgentEnv.override(context, "gamescope")

        val path = AgentEnv.beginSession(context).single { it.startsWith("PATH=") }.substringAfter('=')
        assertEquals("/opt/droiddeck-agent/bin:" + LinuxRuntime.GUEST_PATH, path)
        assertTrue(path.split(':').contains("/usr/games"))
        assertTrue(path.split(':').contains("/usr/sbin"))

        AgentEnv.endSession(context)
        assertTrue(AgentEnv.beginSession(context).none { it.startsWith("PATH=") })
    }

    @Test fun binaryOverridesKeepExplicitPathsAndPendingPathPrecedence() {
        AgentAccess.setCommandsEnabled(context, true)
        AgentEnv.set(context, listOf("PATH=/custom/persistent"), true)
        AgentEnv.set(context, listOf("PATH=/custom/next:/usr/games"), false)
        File(AgentEnv.inbox(context).apply { mkdirs() }, "gamescope").writeText("test binary")
        AgentEnv.override(context, "gamescope")

        assertEquals("PATH=/opt/droiddeck-agent/bin:/custom/next:/usr/games", AgentEnv.beginSession(context).last())
        AgentEnv.endSession(context)
        assertEquals(listOf("PATH=/custom/persistent"), AgentEnv.beginSession(context))
    }

    @Test fun fastPathLibraryIsValidatedAndSelectedForOneSession() {
        AgentAccess.setCommandsEnabled(context, true)
        val source = File(AgentEnv.inbox(context).apply { mkdirs() }, "libddfastpath.so")
        source.writeText("wrong architecture")
        refused("INVALID_LIBRARY") { AgentEnv.override(context, source.name) }
        val header = ByteArray(64)
        byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 2, 1, 1).copyInto(header)
        header[16] = 3
        header[18] = 183.toByte()
        source.writeBytes(header)
        SessionState.running = true
        try {
            refused("SESSION_ACTIVE") { AgentEnv.override(context, source.name) }
        } finally {
            SessionState.running = false
        }
        val response = AgentEnv.override(context, source.name)
        assertEquals(64, response.getString("sha256").length)
        assertEquals(ProotFastPath.LIBRARY, AgentEnv.fastPathLibrary(context))
        AgentEnv.beginSession(context)
        assertEquals("/opt/droiddeck-agent/bin/libddfastpath.so", AgentEnv.fastPathLibrary(context))
        AgentEnv.endSession(context)
        assertEquals(ProotFastPath.LIBRARY, AgentEnv.fastPathLibrary(context))
    }

    @Test fun aFastPathOverrideQueuedUnderTheOldNameStillApplies() {
        AgentAccess.setCommandsEnabled(context, true)
        File(AgentEnv.inbox(context).apply { mkdirs() }, "libblfastpath.so").writeText("old")
        refused("INVALID_NAME") { AgentEnv.override(context, "libblfastpath.so") }
        val bin = File(LinuxRuntime.rootDir(context), "opt/droiddeck-agent/bin").apply { mkdirs() }
        File(bin, "libblfastpath.so").writeText("queued")
        File(context.filesDir, "agent-env.json").writeText("""{"pendingOverrides":["libblfastpath.so"]}""")
        AgentEnv.beginSession(context)
        assertEquals("/opt/droiddeck-agent/bin/libddfastpath.so", AgentEnv.fastPathLibrary(context))
        assertEquals("queued", File(bin, "libddfastpath.so").readText())
        assertFalse(File(bin, "libblfastpath.so").exists())
        AgentEnv.endSession(context)
    }

    @Test fun aQueuedOldNameOverrideThatCannotBeRenamedWaits() {
        AgentAccess.setCommandsEnabled(context, true)
        val bin = File(LinuxRuntime.rootDir(context), "opt/droiddeck-agent/bin").apply { mkdirs() }
        File(bin, "libblfastpath.so").writeText("queued")
        File(context.filesDir, "agent-env.json").writeText("""{"pendingOverrides":["libblfastpath.so"]}""")
        bin.setWritable(false)
        try {
            org.junit.Assume.assumeFalse(bin.canWrite())
            AgentEnv.beginSession(context)
            assertEquals(ProotFastPath.LIBRARY, AgentEnv.fastPathLibrary(context))
            assertTrue(File(bin, "libblfastpath.so").isFile)
            val state = JSONObject(File(context.filesDir, "agent-env.json").readText())
            assertEquals("libddfastpath.so", state.getJSONArray("pendingOverrides").getString(0))
        } finally {
            bin.setWritable(true)
        }
    }

    @Test fun environmentValuesAreNotLogged() {
        AgentAccess.setCommandsEnabled(context, true)
        AgentEnv.set(context, listOf("CUSTOM=synthetic-private-value"), false)
        AgentEnv.beginSession(context)
        assertFalse(ShadowLog.getLogsForTag("AgentEnv").any { it.msg.contains("synthetic-private-value") })
        assertTrue(ShadowLog.getLogsForTag("AgentEnv").any { it.msg.contains("CUSTOM") })
    }

    @Test fun passwordSemanticsNeverReturnTextOrDescriptions() {
        val config = SemanticsConfiguration().apply {
            this[SemanticsProperties.Password] = Unit
            this[SemanticsProperties.Text] = listOf(AnnotatedString("synthetic-secret"))
            this[SemanticsProperties.EditableText] = AnnotatedString("synthetic-secret")
            this[SemanticsProperties.ContentDescription] = listOf("synthetic-secret")
            this[SemanticsProperties.StateDescription] = "synthetic-secret"
        }
        val result = AgentUi.textFields(config)
        for (key in listOf("text", "editableText", "description", "state")) assertEquals("<redacted>", result.getString(key))
        assertFalse(result.toString().contains("synthetic-secret"))
    }

    @Test fun ordinarySemanticsStayReadableForAgents() {
        val config = SemanticsConfiguration().apply {
            this[SemanticsProperties.Text] = listOf(AnnotatedString("Play Steam"))
            this[SemanticsProperties.StateDescription] = "On"
        }
        val result = AgentUi.textFields(config)
        assertEquals("Play Steam", result.getString("text"))
        assertEquals("On", result.getString("state"))
    }

    @Test fun disablingDoesNotCrashOrLeaveQueuedValuesWhenCleanupIsUnsafe() {
        AgentAccess.setCommandsEnabled(context, true)
        AgentEnv.set(context, listOf("TEST=value"), true)
        val outside = File(context.filesDir, "cleanup-outside").apply { mkdirs() }
        val privateFile = File(outside, "keep").apply { writeText("private") }
        val link = File(LinuxRuntime.rootDir(context).apply { mkdirs() }, "opt")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            AgentAccess.setCommandsEnabled(context, false)
            assertFalse(AgentAccess.commandsAllowed(context))
            val state = JSONObject(File(context.filesDir, "agent-env.json").readText())
            assertEquals(0, state.getJSONArray("persistent").length())
            assertEquals("private", privateFile.readText())
        } finally {
            Files.delete(link.toPath())
        }
    }

    @Test fun invalidEnvironmentErrorsDoNotEchoValues() {
        AgentAccess.setCommandsEnabled(context, true)
        for (line in listOf("=synthetic-private-value", "TEST=synthetic-private-value\nOTHER=x", "TEST=synthetic-private-value\u0000")) {
            val error = refused("INVALID_ENV") { AgentEnv.set(context, listOf(line), false) }
            assertFalse(error.message!!.contains("synthetic-private-value"))
        }
    }

    @Test fun preferencesCannotWriteTheGateOrUsePathAliases() {
        AgentAccess.setCommandsEnabled(context, true)
        refused("PROTECTED_PREFS") { AgentPrefs.set(context, "agent", "commands", "bool", "true") }
        for (name in listOf("../agent", "./agent", "/agent", "agent/../agent")) {
            refused("INVALID_PREF") { AgentPrefs.set(context, name, "commands", "bool", "true") }
            refused("INVALID_PREF") { AgentPrefs.get(context, name) }
        }
        assertTrue(AgentPrefs.set(context, "session", "test", "bool", "true").getBoolean("value"))
        val error = refused("INVALID_PREF") { AgentPrefs.set(context, "session", "test", "int", "synthetic-private-value") }
        assertFalse(error.message!!.contains("synthetic-private-value"))
    }

    @Test fun preferencesKeepTheTypeAStoredKeyHas() {
        AgentAccess.setCommandsEnabled(context, true)
        val session = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        session.edit().clear().putBoolean("gameDebugLogsEnabled", false).putString("testText", "first").commit()

        val error = refused("INVALID_PREF") { AgentPrefs.set(context, "session", "gameDebugLogsEnabled", "string", "true") }
        assertTrue(error.message!!.contains("bool"))
        assertEquals(false, session.all["gameDebugLogsEnabled"])
        refused("INVALID_PREF") { AgentPrefs.set(context, "session", "testText", "bool", "true") }
        assertEquals("first", session.all["testText"])

        assertEquals(true, AgentPrefs.set(context, "session", "gameDebugLogsEnabled", "bool", "true").get("value"))
        assertEquals("second", AgentPrefs.set(context, "session", "testText", "string", "second").get("value"))
        assertEquals("fresh", AgentPrefs.set(context, "session", "unsetKey", "string", "fresh").get("value"))

        session.edit().putString("gameDebugLogsEnabled", "true").commit()
        AgentPrefs.set(context, "session", "gameDebugLogsEnabled", "remove", null)
        assertEquals(false, AgentPrefs.set(context, "session", "gameDebugLogsEnabled", "bool", "false").get("value"))
        assertEquals(false, session.all["gameDebugLogsEnabled"])
        session.edit().clear().commit()
    }

    @Test fun preferenceGetReportsStoredTypes() {
        AgentAccess.setCommandsEnabled(context, true)
        AgentPrefs.set(context, "session", "position", "long", "5000")
        AgentPrefs.set(context, "session", "scale", "float", "1")
        val types = AgentPrefs.get(context, "session").getJSONObject("types")
        assertEquals("long", types.getString("position"))
        assertEquals("float", types.getString("scale"))
    }

    @Test fun overrideRefusesLinksAndTraversalNames() {
        AgentAccess.setCommandsEnabled(context, true)
        for (name in listOf(".", "..", "../gamescope")) refused("INVALID_NAME") { AgentEnv.override(context, name) }
        val target = File(context.filesDir, "private-source").apply { writeText("private") }
        val link = File(AgentEnv.inbox(context).apply { mkdirs() }, "linked")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        refused("INVALID_NAME") { AgentEnv.override(context, "linked") }
    }

    @Test fun overrideNeverFollowsItsInstallDirectoryLink() {
        AgentAccess.setCommandsEnabled(context, true)
        val outside = File(context.filesDir, "outside").apply { mkdirs() }
        val root = LinuxRuntime.rootDir(context).apply { mkdirs() }
        val link = File(root, "opt")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        try {
            File(AgentEnv.inbox(context).apply { mkdirs() }, "gamescope").writeText("test binary")
            refused("OVERRIDE_FAILED") { AgentEnv.override(context, "gamescope") }
            assertTrue(outside.listFiles()!!.isEmpty())
        } finally {
            Files.delete(link.toPath())
        }
    }
}
