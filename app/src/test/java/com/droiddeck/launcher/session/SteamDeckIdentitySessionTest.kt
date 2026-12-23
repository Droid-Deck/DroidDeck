package com.droiddeck.launcher.session

import android.app.Application
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.LinuxRuntimeRootPrefixTest
import com.droiddeck.launcher.runtime.ProotFastPath
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
        SessionState.mode = originalMode
        SessionState.steamClientArch = originalArch
        SessionPrefs.setSteamDeckIdentity(context, originalEnabled)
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
