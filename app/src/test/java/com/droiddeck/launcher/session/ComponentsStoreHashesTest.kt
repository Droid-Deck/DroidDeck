package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.Hashes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ComponentsStoreHashesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun bundle(): Pair<File, File> {
        val base = tmp.newFolder("bundle")
        val dll = File(base, "files/lib/wine/dxvk/d3d11.dll").apply { parentFile!!.mkdirs(); writeText("first build") }
        return base to dll
    }

    @Test fun aKnownFileIsNotReadAgain() {
        val (base, dll) = bundle()
        val rel = "files/lib/wine/dxvk/d3d11.dll"
        val first = ComponentsManager.StoreHashes(base)
        val hash = first.of(rel, dll)
        assertEquals(Hashes.sha256(dll), hash)
        first.save()
        assertTrue(File(base, ".sha256").isFile)

        // Same size and time, other bytes: the saved value answers, which shows the file was not read.
        val time = dll.lastModified()
        dll.writeText("other build")
        assertTrue(dll.setLastModified(time))
        assertEquals(hash, ComponentsManager.StoreHashes(base).of(rel, dll))
    }

    @Test fun aChangedFileIsReadAgain() {
        val (base, dll) = bundle()
        val rel = "files/lib/wine/dxvk/d3d11.dll"
        val first = ComponentsManager.StoreHashes(base)
        val hash = first.of(rel, dll)
        first.save()

        dll.writeText("a longer second build")
        val again = ComponentsManager.StoreHashes(base)
        assertFalse(hash == again.of(rel, dll))
        assertEquals(Hashes.sha256(dll), again.of(rel, dll))

        val time = dll.lastModified()
        dll.writeText("a longer third. build")
        assertTrue(dll.setLastModified(time + 5000))
        assertEquals(Hashes.sha256(dll), ComponentsManager.StoreHashes(base).of(rel, dll))
    }

    @Test fun aDamagedListIsIgnored() {
        val (base, dll) = bundle()
        File(base, ".sha256").writeText("files/lib/wine/dxvk/d3d11.dll\tx\ty\tz\nnonsense\n")
        assertEquals(Hashes.sha256(dll), ComponentsManager.StoreHashes(base).of("files/lib/wine/dxvk/d3d11.dll", dll))
    }
}
