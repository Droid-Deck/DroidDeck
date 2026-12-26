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
        assertEquals(expected, paths())
        assertFalse(BwrapSpawner.plan(context, request, File(session, "sandbox")).env.containsKey("DD_STEAM_DECK_SESSION"))
        request.put("deckSession", steamEnv(mounts).getString("DD_STEAM_DECK_SESSION"))
        request.put("env", JSONObject())
        assertEquals(expected + "/view/device-tree/model", paths())
        assertFalse(BwrapSpawner.plan(context, request, File(session, "sandbox")).env.containsKey("DD_STEAM_DECK_SESSION"))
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

    @Test fun identitySourcesAreOutsideEverySharedMount() {
        SessionState.mode = SessionService.MODE_STEAM
        SessionPrefs.setSteamDeckIdentity(context, true)
        val shared = LinuxRuntime.binds(context, session, runtime, null, emptyList())
            .map { File(it.substringBefore(":/")).canonicalFile.toPath() }
        for (arch in listOf("arm64", "x86_64")) {
            SessionState.steamClientArch = arch
            val identity = mutableListOf<String>()
            SteamDeckIdentity.addToSession(context, session, runtime, null, identity, fastPath = false)
            assertEquals(2, identity.size)
            for (bind in identity) {
                val source = File(bind.substringBeforeLast(':')).canonicalFile.toPath()
                assertFalse("$source is shared", shared.any { source.startsWith(it) })
            }
        }
    }

    @Test fun optingOutRetiresTheFilesStillNamedByFrozenProcesses() {
        for (mode in listOf(SessionService.MODE_STEAM, SessionService.MODE_DESKTOP, SessionService.MODE_RUN)) {
            checkRetiredOnOptOut(mode)
        }
    }

    private fun checkRetiredOnOptOut(mode: String) {
        SessionState.mode = SessionService.MODE_STEAM
        SessionPrefs.setSteamDeckIdentity(context, true)
        val identity = mutableListOf<String>()
        for (arch in listOf("arm64", "x86_64")) {
            SessionState.steamClientArch = arch
            SteamDeckIdentity.addToSession(context, session, runtime, null, identity, fastPath = false)
        }
        assertEquals(4, identity.size)
        // Windows denies unlinking read-only files even in a writable directory.
        if (File.separatorChar == '\\') identity.forEach { File(it.substringBeforeLast(':')).setWritable(true) }
        SessionState.mode = mode
        SessionPrefs.setSteamDeckIdentity(context, false)
        SteamDeckIdentity.addToSession(context, session, runtime, null, mutableListOf(), fastPath = false)
        for (bind in identity) assertFalse(mode, File(bind.substringBeforeLast(':')).isFile)
    }

    @Test fun thawedProcessesKeepTheirOriginalMounts() {
        val identity = listOf("/steam/model:/proc/device-tree/model")
        val shared = listOf("/proc")
        val original = SessionMounts(shared + identity, identity)
        val request = JSONObject().put("env", steamEnv(original))
        val base = SessionSnapshots.hostDir(context).apply { mkdirs() }
        val slot = SessionSnapshots.newSlot()
        val staged = SessionSnapshots.beginSave(base, slot)
        try {
            File(base, "$slot.new").mkdirs()
            File(base, "$slot.new/set").writeText("frozen")
            val startedAt = System.currentTimeMillis()
            check(SessionMounts.remember(context, slot, startedAt, original.deckSession))
            assertNull(SessionSnapshots.place(base, staged, slot, startedAt, 1, null, null, File(base, "$slot.input")))
        } finally {
            SessionSnapshots.endSave(base, slot)
        }
        val saved = requireNotNull(SessionSnapshots.saved(context, slot))
        assertFalse(File(base, "$slot/meta.json").readText().contains(original.deckSession.toString()))
        assertNull(SessionMounts.restore(context, saved.id, saved.savedAt + 1))
        assertNull(SessionMounts.restore(context, "another", saved.savedAt))
        val restored = SessionMounts.restore(context, saved.id, saved.savedAt)
        SessionMounts.current = SessionMounts(shared + identity, identity, restored)
        assertEquals(shared + identity, SessionMounts.forRequest(context, request))
        SessionMounts.current = SessionMounts(shared, emptyList(), restored)
        assertEquals(shared, SessionMounts.forRequest(context, request))
        SessionSnapshots.purge(context, slot)
        assertNull(SessionMounts.restore(context, saved.id, saved.savedAt))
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
