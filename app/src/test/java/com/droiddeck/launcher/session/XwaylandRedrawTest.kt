package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.session.SessionPrefs.XwaylandRedraw
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class XwaylandRedrawTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val temp = TemporaryFolder()

    @Test fun aGuestWithoutDesktopGetsNoDesktopAssets() {
        for (mali in listOf(false, true)) {
            assertEquals(emptyList<Pair<String, String>>(), SessionFiles.desktopAssets(installed = false, mali = mali))
        }
    }

    @Test fun otherDesktopGpusKeepOnlyTheCommonAssets() {
        assertEquals(SessionFiles.DESKTOP_FILES.toList(), SessionFiles.desktopAssets(installed = true, mali = false))
    }

    @Test fun theDefaultSelectionFollowsTheDeviceOnlyForAnInstalledDesktop() {
        assertEquals(emptyList<Pair<String, String>>(), SessionFiles.desktopAssets(installed = false))
        assertEquals(SessionFiles.desktopAssets(installed = true, mali = DeviceSupport.mali()),
            SessionFiles.desktopAssets(installed = true))
    }

    @Test fun maliDesktopAddsSevenMesaFilesAndTheXwaylandServer() {
        val common = SessionFiles.DESKTOP_FILES.toList()
        val files = SessionFiles.desktopAssets(installed = true, mali = true)
        val mesa = "usr/local/lib/droiddeck-x11-mesa-26.0.8/"
        val expected = listOf("libgallium-26.0.8.so", "libgbm.so.1", "libEGL_mesa.so.0",
            "libGLX_mesa.so.0", "dri/zink_dri.so", "gbm/dri_gbm.so", "libdroiddeck-server-env.so")
            .map { mesa + it } + "usr/local/libexec/droiddeck-panvk-x11/Xwayland"
        assertEquals(common.size + 8, files.size)
        assertEquals((common + expected.map { it to it }).toSet(), files.toSet())
    }

    @Test fun anAbsentOrUnknownPreferenceUsesAutomaticSelection() {
        assertEquals(XwaylandRedraw.AUTO, SessionPrefs.xwaylandRedraw(app))
        app.getSharedPreferences("session", Context.MODE_PRIVATE)
            .edit().putString("xwaylandRedraw", "unknown").apply()
        assertEquals(XwaylandRedraw.AUTO, SessionPrefs.xwaylandRedraw(app))
    }

    @Test fun partialUpgradeDisablesOnlyThisLaunchUntilTheWholeBundleIsCurrent() {
        val root = temp.newFolder()
        val apk = File(app.applicationInfo.sourceDir)
        val identity = listOf(apk.path, apk.length(), apk.lastModified()).joinToString(" ")
        val entries = SessionFiles.desktopAssets(installed = true, mali = true)
            .drop(SessionFiles.DESKTOP_FILES.size).map { (_, path) ->
                val file = File(root, path)
                file.parentFile?.mkdirs()
                file.writeText("previous or current")
                check(file.setExecutable(true, false))
                path + "\t" + listOf(file.length(), file.lastModified(), file.canExecute()).joinToString(" ")
            }
        val ledger = File(root, "usr/local/.droiddeck-staged")
        fun write(header: String, lines: List<String>) = ledger.writeText((listOf(header) + lines).joinToString("\n"))
        val parent = listOf("DD_VKBRIDGE=1", "DD_XWAYLAND_REDRAW=on")
        SessionPrefs.setXwaylandRedraw(app, XwaylandRedraw.ON)
        fun launch(bottom: Boolean): List<String> {
            val env = if (bottom) bottomDesktopEnvironment(app, parent, root, mali = true, device = "turner")
                else parent.toMutableList()
            SessionFiles.guardMaliRedraw(app, root, env)
            check("DD_VKBRIDGE=1" in env)
            return env.filter { it.startsWith("DD_XWAYLAND_REDRAW=") }
        }
        val off = listOf("DD_XWAYLAND_REDRAW=off")
        assertEquals(off, launch(false))
        write("previous APK", entries)
        assertEquals(off, launch(true))
        for (missing in entries) {
            write(identity, entries - missing)
            assertEquals(off, launch(false))
            assertEquals(off, launch(true))
        }
        write(identity, entries)
        for (bottom in listOf(false, true)) assertEquals(listOf("DD_XWAYLAND_REDRAW=on"), launch(bottom))
        // A conflicting custom or inherited assignment must not re-enable a disabled route.
        SessionPrefs.setXwaylandRedraw(app, XwaylandRedraw.OFF)
        for (bottom in listOf(false, true)) assertEquals(off, launch(bottom))
        SessionPrefs.setXwaylandRedraw(app, XwaylandRedraw.ON)
        File(root, entries.first().substringBefore('\t')).appendText("changed")
        assertEquals(off, launch(false))
        assertEquals(XwaylandRedraw.ON, SessionPrefs.xwaylandRedraw(app))
    }

    @Test fun theManualOverrideCanBeDisabledAndReturnedToAutomatic() {
        for (mode in listOf(XwaylandRedraw.ON, XwaylandRedraw.OFF, XwaylandRedraw.AUTO)) {
            SessionPrefs.setXwaylandRedraw(app, mode)
            assertEquals(mode, SessionPrefs.xwaylandRedraw(app))
        }
    }

    @Test fun bothDesktopsUseTheCurrentMaliSettingAndOnlyTheKPadGetsAutomaticSelection() {
        val steam = listOf("DD_VKBRIDGE=1", "VKBRIDGE_SOCKET=/server", "DD_VKBRIDGE_FALLBACK_ICD=/panvk")
        val topDir = app.cacheDir
        for (selection in XwaylandRedraw.entries) {
            SessionPrefs.setXwaylandRedraw(app, selection)
            for (device in listOf("TuRnEr", "other")) {
                val main = steam.toMutableList()
                SessionPrefs.xwaylandRedraw(app).addToGuestEnvironment(main, mali = true, device = device)
                val expectedMain = steam.toMutableList().apply {
                    add("DD_XWAYLAND_REDRAW=" + selection.value)
                    if (device == "TuRnEr") add("DD_XWAYLAND_KPAD=1")
                }
                assertEquals(expectedMain, main)
                assertEquals(expectedMain + ("DD_XWAYLAND_TOP_SESSION_DIR=" + topDir.path),
                    bottomDesktopEnvironment(app, steam, topDir, mali = true, device = device))
            }
        }
    }

    @Test fun nonMaliGuestsAndExplicitEnvironmentOverridesKeepTheirSelections() {
        val explicit = listOf("DD_XWAYLAND_REDRAW=off", "DD_XWAYLAND_KPAD=0", "VK_DRIVER_FILES=/other")
        SessionPrefs.setXwaylandRedraw(app, XwaylandRedraw.ON)
        assertEquals(explicit, bottomDesktopEnvironment(app, explicit, app.cacheDir, mali = false, device = "turner"))
        assertEquals(explicit + ("DD_XWAYLAND_TOP_SESSION_DIR=" + app.cacheDir.path),
            bottomDesktopEnvironment(app, explicit, app.cacheDir, mali = true, device = "turner"))
    }
}
