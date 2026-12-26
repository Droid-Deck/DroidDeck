package com.droiddeck.launcher.session

import android.app.Application
import com.droiddeck.launcher.runtime.BwrapSpawner
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.LinuxRuntimeRootPrefixTest
import com.droiddeck.launcher.runtime.ProotFastPath
import com.droiddeck.launcher.runtime.SessionMounts
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class,
    shadows = [LinuxRuntimeRootPrefixTest.Uname::class])
class SteamDeckIdentitySessionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val session = LinuxRuntime.sessionRoot(context)
    private val runtime = File(context.filesDir, ".wayland-rt")
    private val originalMode = SessionState.mode
    private val originalArch = SessionState.steamClientArch
    private val originalEnabled = SessionPrefs.steamDeckIdentity(context)

    @After fun restoreSession() {
        SessionMounts.current = null
        SessionState.mode = originalMode
        SessionState.steamClientArch = originalArch
        SessionPrefs.setSteamDeckIdentity(context, originalEnabled)
    }

    @Test fun desktopHelpersDoNotInheritSteamIdentityThroughProc() {
        val shared = listOf("/proc", "/common/stat:/proc/stat")
        val steam = shared + "/steam/model:/proc/device-tree/model"
        val mounts = SessionMounts(steam, steam.drop(shared.size))
        SessionMounts.current = mounts
        val request = JSONObject()
            .put("env", JSONObject().put("DD_TOP_SESSION", "steam"))
            .put("argv", JSONArray().put("/bin/true"))
            .put("ops", JSONArray().put(JSONObject().put("t", "proc").put("dest", "/view")))
        fun paths() = BwrapSpawner.plan(context, request, File(session, "sandbox"))
            .binds.map { it.guest }.filter { it.startsWith("/view") }
        val expected = listOf("/view", "/view/stat")
        assertEquals(expected, paths())
        assertEquals(shared, LinuxRuntime.lastBinds(context))
        request.put("env", steamEnv(mounts))
        assertEquals(expected + "/view/device-tree/model", paths())
        SessionMounts.current = SessionMounts(steam, steam.drop(shared.size))
        assertEquals(expected, paths())
    }

    private fun steamEnv(mounts: SessionMounts): JSONObject {
        val entry = requireNotNull(mounts.steamEnvironment)
        assertEquals("DD_STEAM_DECK_SESSION", entry.substringBefore('='))
        return JSONObject().put("DD_STEAM_DECK_SESSION", entry.substringAfter('='))
    }

    @Test fun helpersOnlyReceiveTheCurrentSteamSessionsIdentityAlongsideSharedMounts() {
        val shared = listOf("/proc", "/sys", "/card:/mnt/lib")
        for (arch in listOf("arm64", "x86_64")) {
            val identity = SteamDeckIdentity.binds(session, arch, true)
            val mounts = SessionMounts(shared + identity, identity)
            val request = JSONObject()
            SessionMounts.current = mounts
            assertEquals(shared, SessionMounts.forRequest(context, request))
            request.put("env", steamEnv(mounts))
            assertEquals(shared + identity, SessionMounts.forRequest(context, request))
            SessionMounts.current = null
            assertFalse(SessionMounts.forRequest(context, request).any { it in identity })
            val disabled = SessionMounts(shared, emptyList())
            SessionMounts.current = disabled
            assertNull(disabled.steamEnvironment)
            assertEquals(shared, SessionMounts.forRequest(context, request))
        }
    }

    @Test fun outsideTheFastPathOnlyOptedInSteamSessionsAddIdentityEvenAtCapacity() {
        SessionState.steamClientArch = "arm64"
        val required = List(ProotFastPath.MAX_BINDS) { "/host/$it:/guest/$it" }
        val binds = required.toMutableList()
        SessionState.mode = SessionService.MODE_DESKTOP
        SessionPrefs.setSteamDeckIdentity(context, true)
        SteamDeckIdentity.addToSession(context, session, runtime, null, binds, fastPath = false)
        assertEquals(required, binds)

        SessionState.mode = SessionService.MODE_STEAM
        SessionPrefs.setSteamDeckIdentity(context, false)
        SteamDeckIdentity.addToSession(context, session, runtime, null, binds, fastPath = false)
        assertEquals(required, binds)

        SessionPrefs.setSteamDeckIdentity(context, true)
        SteamDeckIdentity.addToSession(context, session, runtime, null, binds, fastPath = false)
        assertEquals(required.size + 2, binds.size)
    }

    @Test fun steamCommandKeepsRequiredMountsAndAddsBothIdentityFilesOnlyWhenTheyFit() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionPrefs.setSteamDeckIdentity(context, true)
        val library = SecondaryLibrary.binds(context.filesDir, File(context.filesDir, "library"), listOf("/mnt/lib"))
        val required = library + "/host/layer:/npu"
        val used = LinuxRuntime.binds(context, session, runtime, null, required).size
        val targets = mapOf(
            "arm64" to listOf("/proc/device-tree/compatible", "/proc/device-tree/model"),
            "x86_64" to listOf("/sys/devices/virtual/dmi/id/sys_vendor", "/sys/devices/virtual/dmi/id/product_name"),
        )
        for ((arch, paths) in targets) {
            SessionState.steamClientArch = arch
            for (room in 3 downTo 0) {
                val padding = List(ProotFastPath.MAX_BINDS - used - room) { "/host/$it:/guest/$it" }
                val binds = (padding + required).toMutableList()
                val before = LinuxRuntime.binds(context, session, runtime, null, binds)
                SteamDeckIdentity.addToSession(context, session, runtime, null, binds, fastPath = true)
                val specs = LinuxRuntime.binds(context, session, runtime, null, binds)
                val root = LinuxRuntime.rootDir(context)
                val command = LinuxRuntime.commandWithBinds(context, root, specs, listOf(LinuxRuntime.SESSION_SCRIPT))
                val mounts = command.zipWithNext().filter { it.first == "-b" }.map { it.second }
                val expected = if (room >= 2) paths else emptyList()
                val label = "$arch, remaining slots = $room"
                assertEquals(label, before, mounts.take(before.size))
                assertEquals(label, expected, mounts.drop(before.size).map { it.substringAfterLast(':') })
                assertNotNull(label, ProotFastPath.key(root, specs))
            }
        }
    }
}
