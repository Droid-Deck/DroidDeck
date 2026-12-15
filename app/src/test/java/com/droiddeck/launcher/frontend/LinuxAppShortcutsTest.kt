package com.droiddeck.launcher.frontend

import android.content.Intent
import android.app.Activity
import android.content.pm.ShortcutManager
import android.net.Uri
import android.os.Build
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.AppImageManager
import com.droiddeck.launcher.runtime.FlatpakManager
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.UserApps
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LinuxAppShortcutsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val root = LinuxRuntime.rootDir(context)
    private val token = "0123456789abcdef0123456789abcdef"

    @Before fun setUpRuntime() {
        write("usr/bin/gamescope")
        write(LinuxRuntime.SESSION_SCRIPT.drop(1))
        write("opt/android-host/proot")
        write("opt/android-host/loader")
    }

    @Test fun canonicalTargetsHaveAnExplicitLaunchIntentWithoutExtras() {
        val keys = listOf("script:demo", "appimage:code-2", "flatpak:org.example.Code-OSS")
        for (appKey in keys) {
            val target = LinuxAppShortcuts.Target(appKey, token)
            assertEquals(target, LinuxAppShortcuts.parse(target.uri))
            assertEquals("linux-app:$token", target.shortcutId)
            val launch = LinuxAppShortcuts.launchIntent(context, Uri.parse(target.uri))
            assertTrue(LinuxAppShortcuts.accepts(launch))
            assertFalse(LinuxAppShortcuts.accepts(Intent(Intent.ACTION_SEND, launch.data)))
            assertEquals(FrontEndActivity::class.java.name, launch.component?.className)
            assertNull(launch.extras)
        }
    }

    @Test fun pinUsesTheRegisteredNameAndStableId() {
        write("${UserApps.GUEST_DIR.drop(1)}/demo/entry", "start.sh")
        write("${UserApps.GUEST_DIR.drop(1)}/demo/name", "Demo app")
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        runBlocking { LinuxAppShortcuts.pin(activity, "script:demo") }

        val shortcut = activity.getSystemService(ShortcutManager::class.java).pinnedShortcuts.single()
        val target = targetFor("script:demo")
        assertEquals(target.shortcutId, shortcut.id)
        assertEquals("Demo app", shortcut.shortLabel.toString())
        assertEquals(target.uri, shortcut.intent!!.dataString)
    }

    @Test fun malformedOrCommandBearingLinksAreRejected() {
        val prefix = "droiddeck://app/"
        listOf(null, "", "droiddeck://game/123", "droiddeck://app:12/script:demo/$token",
            "${prefix}script:../$token", "${prefix}script:%2e%2e/$token", "${prefix}appimage:code/",
            "${prefix}flatpak:x/-$token", "${prefix}script:demo/$token?cmd=echo",
            "${prefix}script:demo/$token#run", "${prefix}script:demo/$token/", "${prefix}sh:demo/$token",
        ).forEach { assertNull(it, LinuxAppShortcuts.parse(it)) }
    }

    @Test fun resolvesUpdatedAppImageAndRejectsMissingOrReusedRegistration() {
        val dir = AppImageManager.dir(context, "editor")
        File(dir, "app/AppRun").apply { parentFile!!.mkdirs(); writeText("placeholder") }
        val target = targetFor("appimage:editor")
        assertEquals(target, targetFor("appimage:editor"))
        File(dir, "name").writeText("Updated editor")
        File(dir, "arch").writeText("x86_64")
        val app = (LinuxAppShortcuts.resolve(context, target) as LinuxAppShortcuts.Resolution.Ready).app
        assertEquals("Updated editor", app.name)
        assertEquals("x86_64", app.arch)
        assertEquals(AppImageManager.LAUNCHER, app.program)
        assertEquals(listOf("${AppImageManager.GUEST_DIR}/editor"), app.args)

        dir.deleteRecursively()
        assertUnavailable(R.string.linux_app_shortcut_missing, target)
        File(dir, "app/AppRun").apply { parentFile!!.mkdirs(); writeText("replacement") }
        assertNotEquals(target, targetFor("appimage:editor"))
        assertUnavailable(R.string.linux_app_shortcut_missing, target)
    }

    @Test fun validatesScriptExecutableAndFlatpakLaunchArguments() {
        write("${UserApps.GUEST_DIR.drop(1)}/demo/entry", "start.sh")
        val script = targetFor("script:demo")
        assertUnavailable(R.string.user_apps_file_gone, script)
        write("${UserApps.GUEST_DIR.drop(1)}/demo/files/start.sh")
        val app = (LinuxAppShortcuts.resolve(context, script) as LinuxAppShortcuts.Resolution.Ready).app
        assertEquals(UserApps.SCRIPT_LAUNCHER, app.program)

        write(FlatpakManager.FLATPAK.drop(1))
        val arch = if (Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") "x86_64" else "aarch64"
        write("root/.local/share/flatpak/app/org.example.Editor/$arch/stable/active/export/share/applications/org.example.Editor.desktop",
            "[Desktop Entry]\nName=Editor\n")
        val flatpak = targetFor("flatpak:org.example.Editor")
        val editor = (LinuxAppShortcuts.resolve(context, flatpak) as LinuxAppShortcuts.Resolution.Ready).app
        assertEquals("Editor", editor.name)
        assertEquals(FlatpakManager.LAUNCHER, editor.program)
        assertEquals(listOf("org.example.Editor"), editor.args)
        File(root, "usr/bin/gamescope").delete()
        assertUnavailable(R.string.user_apps_runtime_required, flatpak)
    }

    @Test fun resolvesAppRunThroughRelativeAndGuestAbsoluteSymlinks() {
        val appDir = File(AppImageManager.dir(context, "linked"), "app").toPath()
        Files.createDirectories(appDir.resolve("usr/bin"))
        val appRun = appDir.resolve("AppRun")
        val editor = appDir.resolve("usr/bin/editor")
        Files.createSymbolicLink(appRun, Paths.get("usr/bin/editor"))
        Files.createSymbolicLink(editor, Paths.get("/opt/shortcut-test/editor"))
        write("opt/shortcut-test/editor")

        val target = targetFor("appimage:linked")
        assertTrue(LinuxAppShortcuts.resolve(context, target) is LinuxAppShortcuts.Resolution.Ready)

        File(root, "opt/shortcut-test/editor").delete()
        assertUnavailable(R.string.user_apps_file_gone, target)

        Files.delete(editor)
        Files.createSymbolicLink(editor, Paths.get("../../AppRun"))
        assertUnavailable(R.string.user_apps_file_gone, target)
    }

    @Test fun ignoresRecentsAndCrossProcessReplaysButKeepsFreshShortcutTaps() {
        val target = LinuxAppShortcuts.Target("script:demo", token)
        fun launch() = LinuxAppShortcuts.launchIntent(context, Uri.parse(target.uri))

        val fresh = launch()
        assertFalse(LinuxAppShortcuts.discardReplay(fresh, restored = false, savedProcess = null, process = "current"))
        assertTrue(LinuxAppShortcuts.accepts(fresh))
        assertFalse(LinuxAppShortcuts.discardReplay(fresh, restored = true, savedProcess = "current", process = "current"))

        val fromRecents = launch().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertTrue(LinuxAppShortcuts.discardReplay(fromRecents, restored = false, savedProcess = null, process = "current"))
        assertFalse(LinuxAppShortcuts.accepts(fromRecents))
        assertNull(fromRecents.data)

        val restored = launch()
        assertTrue(LinuxAppShortcuts.discardReplay(restored, restored = true, savedProcess = "old", process = "current"))
        assertFalse(LinuxAppShortcuts.accepts(restored))
    }

    @Test fun flatpakRemovalInvalidatesTheOldTokenWithoutClearingTheCustomName() {
        val id = "org.example.Editor"
        val key = "flatpak:$id"
        val path = "${UserApps.GUEST_DIR.drop(1)}/.flatpak/$id/name"
        write(path, "My editor")
        val old = LinuxAppShortcuts.Target(key, requireNotNull(UserApps.shortcutToken(context, key, create = true)))
        val pending = LinuxAppShortcuts.sessionIntent(Intent(), old)
        assertTrue(LinuxAppShortcuts.canDispatch(context, pending))

        UserApps.discardFlatpakShortcut(context, id)
        assertEquals("My editor", File(root, path).readText())
        val fresh = LinuxAppShortcuts.Target(key, requireNotNull(UserApps.shortcutToken(context, key, create = true)))
        assertFalse(LinuxAppShortcuts.canDispatch(context, pending))
        assertTrue(LinuxAppShortcuts.canDispatch(context, LinuxAppShortcuts.sessionIntent(Intent(), fresh)))
    }

    private fun targetFor(key: String): LinuxAppShortcuts.Target {
        check(UserApps.list(context).count { it.key == key } == 1)
        return LinuxAppShortcuts.Target(key, requireNotNull(UserApps.shortcutToken(context, key, create = true)))
    }

    private fun assertUnavailable(message: Int, target: LinuxAppShortcuts.Target) {
        assertEquals(LinuxAppShortcuts.Resolution.Unavailable(message), LinuxAppShortcuts.resolve(context, target))
    }

    private fun write(path: String, contents: String = "") {
        File(root, path).apply { parentFile!!.mkdirs(); writeText(contents) }
    }
}
