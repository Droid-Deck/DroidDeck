package com.droiddeck.launcher.session

import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
class WinComponentRevisionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun installed(revision: Int? = null): File = temp.newFolder().also { directory ->
        val meta = JSONObject().put("version", "10.0.40219")
        revision?.let { meta.put("revision", it) }
        File(directory, "component.json").writeText(meta.toString())
    }

    @Test fun legacyComponentsStayInstalledUntilTheCatalogRequestsARepair() {
        val directory = installed()
        assertEquals("10.0.40219", WinComponents.installedVersion(directory, 0))
        assertNull(WinComponents.installedVersion(directory, 1))
    }

    @Test fun repairedComponentsStayInstalledAndAreNotDowngradedByAnOlderCatalog() {
        val directory = installed(2)
        assertEquals("10.0.40219", WinComponents.installedVersion(directory, 2))
        assertEquals("10.0.40219", WinComponents.installedVersion(directory, 1))
        assertNull(WinComponents.installedVersion(directory, 3))
    }

    @Test fun outdatedComponentsRemainDownloadedForOfflineControls() {
        val directory = installed()
        assertNull(WinComponents.installedVersion(directory, 1))
        assertEquals(listOf(directory.name), WinComponents.downloadedIds(directory.parentFile))
    }

    @Test fun enablingDownloadedComponentsRequiresTheCatalogRevision() {
        val context = RuntimeEnvironment.getApplication()
        val id = "vcredist2010_dll"
        val directory = File(LinuxRuntime.rootDir(context), "opt/droiddeck/wincomponents/$id").apply { mkdirs() }
        val metadata = File(directory, "component.json")
        metadata.writeText("""{"version":"10.0.40219"}""")
        val catalog = File(context.filesDir, "wincomponents-catalog.json")
        catalog.writeText("""{"components":[{"name":"$id","revision":1}]}""")
        try {
            assertEquals(listOf(id), WinComponents.downloadedIds(context))
            assertNull(WinComponents.installed(context, id))
            metadata.writeText("""{"version":"10.0.40219","revision":1}""")
            assertEquals("10.0.40219", WinComponents.installed(context, id))
            catalog.delete()
            assertEquals("10.0.40219", WinComponents.installed(context, id))
        } finally {
            directory.deleteRecursively()
            catalog.delete()
        }
    }

    @Test fun packagesWithNativeOnlyDllsAreRedoneOnceAfterTheUpdate() {
        val context = RuntimeEnvironment.getApplication()
        val id = "dotnet40"
        val directory = File(LinuxRuntime.rootDir(context), "opt/droiddeck/wincomponents/$id").apply { mkdirs() }
        val metadata = File(directory, "component.json")
        metadata.writeText("""{"version":"4.0.30319","revision":0}""")
        val catalog = File(context.filesDir, "wincomponents-catalog.json")
        val steps = """[{"action":"install_exe","url":"https://download.microsoft.com/dotNetFx40_Full_x86_x64.exe"},
            {"action":"override_dll","dll":"mscoree","type":"native"}]"""
        catalog.writeText("""{"components":[{"name":"$id","revision":0,"steps":$steps}]}""")
        try {
            assertEquals(0, WinComponents.cached(context)?.first { it.name == id }?.revision)
            assertNull(WinComponents.installed(context, id))
            assertFalse(id in WinComponents.installedIds(context))
            assertEquals(listOf(id), WinComponents.downloadedIds(context))
            metadata.writeText("""{"version":"4.0.30319","revision":0,"native":["mscoree"]}""")
            assertEquals("4.0.30319", WinComponents.installed(context, id))
            assertTrue(id in WinComponents.installedIds(context))
            catalog.writeText("""{"components":[{"name":"$id","revision":1,"steps":$steps}]}""")
            assertNull(WinComponents.installed(context, id))
            catalog.writeText("""{"components":[{"name":"$id","revision":1,
                "snapshot":"https://github.com/Droid-Deck/DroidDeck-Components/releases/download/v1/$id.snapshot.json","steps":$steps}]}""")
            assertNull(WinComponents.installed(context, id))
            assertFalse(id in WinComponents.installedIds(context))
        } finally {
            directory.deleteRecursively()
            catalog.delete()
        }
    }

    @Test fun nativeMarkerOnlyGatesTheDllsTheCatalogAsksFor() {
        val directory = installed(1)
        assertEquals("10.0.40219", WinComponents.installedVersion(directory, 1))
        assertNull(WinComponents.installedVersion(directory, 1, listOf("mscoree")))
        File(directory, "component.json").writeText("""{"version":"4.0.30319","revision":1,"native":["mscoree"]}""")
        assertEquals("4.0.30319", WinComponents.installedVersion(directory, 1, listOf("mscoree")))
        assertNull(WinComponents.installedVersion(directory, 1, listOf("mscoree", "msxml3")))
        assertNull(WinComponents.installedVersion(directory, 2, listOf("mscoree")))
    }

    @Test fun aNewerCopyIsKeptWhenAnOlderCatalogAsksForANativeDll() {
        val directory = installed(2)
        assertEquals("10.0.40219", WinComponents.installedVersion(directory, 1, listOf("mscoree")))
        assertNull(WinComponents.installedVersion(directory, 2, listOf("mscoree")))
    }

    @Test fun aFailedInstallLeavesNoStagingFilesAndKeepsTheInstalledCopy() {
        val context = RuntimeEnvironment.getApplication()
        val id = "staging_probe"
        val store = File(LinuxRuntime.rootDir(context), "opt/droiddeck/wincomponents").apply { mkdirs() }
        val target = File(store, id).apply { mkdirs() }
        File(target, "component.json").writeText("""{"version":"1.0","revision":0}""")
        val c = WinComponents.Component(id, "", "", "ready", emptyList(),
            listOf(WinComponents.Step("copy_dll", JSONObject().put("action", "copy_dll").put("file_name", "x.dll").put("dest", "system32"))))
        try {
            assertEquals("$id: a copy step before any archive", WinComponents.install(context, c, mapOf(id to c)) {})
            assertFalse(File(store, ".$id.new").exists())
            assertEquals("1.0", WinComponents.installedVersion(target, 0))
        } finally {
            com.droiddeck.launcher.core.FileUtils.delete(target)
        }
    }

    @Test fun missingOrInvalidInstallMetadataNeedsInstallation() {
        val directory = temp.newFolder()
        assertNull(WinComponents.installedVersion(directory, 0))
        File(directory, "component.json").writeText("{")
        assertNull(WinComponents.installedVersion(directory, 1))
    }
}
