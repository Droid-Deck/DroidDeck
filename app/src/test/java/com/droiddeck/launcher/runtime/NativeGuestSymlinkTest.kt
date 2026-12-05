package com.droiddeck.launcher.runtime

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class)
class NativeGuestSymlinkTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val root = File(context.filesDir, "rootfs")
    @Test fun linksIntoSharedStorageKeepTheirGuestPath() {
        val home = File(root, "root").apply { mkdirs() }
        File(home, "Storage/Download").mkdirs()
        File(root, "root/.local/share/Steam").mkdirs()
        val downloads = File(home, "Downloads").toPath()
        val storage = File(home, "Storage").toPath()
        val steam = File(home, "steam").toPath()
        Files.createSymbolicLink(downloads, Paths.get("/root/Storage/Download"))
        Files.createSymbolicLink(File(home, "share").toPath(), Paths.get("/root/Storage"))
        Files.createSymbolicLink(steam, Paths.get("/root/.local/share/Steam"))
        Files.createSymbolicLink(File(home, "StorageX").toPath(), Paths.get("/root/StorageX"))

        assertEquals(2, NativeGuest.relinkAbsoluteSymlinks(context, root))

        assertEquals(Paths.get("/root/Storage/Download"), Files.readSymbolicLink(downloads))
        assertEquals(Paths.get("/root/Storage"), Files.readSymbolicLink(File(home, "share").toPath()))
        assertEquals(Paths.get(".local/share/Steam"), Files.readSymbolicLink(steam))
        assertEquals(Paths.get("StorageX"), Files.readSymbolicLink(File(home, "StorageX").toPath()))
        assertTrue(Files.isDirectory(storage))
    }

    @Test fun absoluteLinksInAnInstalledRuntimeAreRelinkedOnlyOnce() {
        val bin = File(root, "usr/bin").apply { mkdirs() }
        File(root, "usr/share/tool").mkdirs()
        val tool = File(bin, "tool").toPath()
        Files.createSymbolicLink(tool, Paths.get("/usr/share/tool"))

        assertEquals(1, NativeGuest.relinkAbsoluteSymlinks(context, root))
        assertEquals(Paths.get("../share/tool"), Files.readSymbolicLink(tool))
        assertEquals(0, NativeGuest.relinkAbsoluteSymlinks(context, root))
    }

}
