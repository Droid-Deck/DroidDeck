package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XboxBackCompatAssignTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "components").deleteRecursively()
        LinuxRuntime.rootDir(context).deleteRecursively()
        ComponentsManager.importPackage(context, wcp("a.src", "A"), "dxvk-a.wcp")
        ComponentsManager.importPackage(context, wcp("b.src", "B"), "dxvk-b.wcp")
    }

    @Test fun aChoiceMadeDuringTheDownloadIsKept() {
        ComponentsManager.setGameComponent(context, "10", "dxvk", "dxvk-b.wcp")
        var marked = false
        val result = ComponentsManager.assignGameComponent(context, "10", "dxvk", "dxvk-a.wcp", "unused", expected = null) { marked = true }
        assertEquals(ComponentsManager.Assigned.CHANGED, result)
        assertEquals("dxvk-b.wcp", ComponentsManager.gameComponents(context, "10")["dxvk"])
        assertFalse(marked)
    }

    @Test fun anUnchangedComponentIsSetAndMarked() {
        var marked = false
        val result = ComponentsManager.assignGameComponent(context, "10", "dxvk", "dxvk-a.wcp", "unused", expected = null) { marked = true }
        assertEquals(ComponentsManager.Assigned.SET, result)
        assertEquals("dxvk-a.wcp", ComponentsManager.gameComponents(context, "10")["dxvk"])
        assertTrue(marked)
        val newer = ComponentsManager.assignGameComponent(context, "10", "dxvk", "dxvk-b.wcp", "unused", expected = "dxvk-a.wcp")
        assertEquals(ComponentsManager.Assigned.SET, newer)
        assertEquals("dxvk-b.wcp", ComponentsManager.gameComponents(context, "10")["dxvk"])
    }

    private fun wcp(fileName: String, version: String): File {
        val out = File(context.cacheDir, fileName)
        val profile = JSONObject().put("type", "DXVK-Linux").put("versionName", version).put("description", "DXVK $version")
            .toString().toByteArray(Charsets.UTF_8)
        val dll = "dxvk-dll-$version".toByteArray(Charsets.UTF_8)
        TarArchiveOutputStream(ZstdOutputStream(BufferedOutputStream(FileOutputStream(out)))).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.putArchiveEntry(TarArchiveEntry("profile.json").apply { size = profile.size.toLong() })
            tar.write(profile)
            tar.closeArchiveEntry()
            tar.putArchiveEntry(TarArchiveEntry("files/lib/wine/dxvk/aarch64-windows/d3d11.dll").apply { size = dll.size.toLong() })
            tar.write(dll)
            tar.closeArchiveEntry()
        }
        return out
    }
}
