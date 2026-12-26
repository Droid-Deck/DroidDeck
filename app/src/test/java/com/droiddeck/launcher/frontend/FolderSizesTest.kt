package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreSizes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FolderSizesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun storeSize(root: File): Long? {
        val game = InstalledStoreGame(StoreGameSidecar(Store.GOG, "42", "Game", "game.exe"), root)
        return StoreSizes.resolveDisk(RuntimeEnvironment.getApplication(), game.key, game).get(5, TimeUnit.SECONDS)
    }

    @Test fun linkedRootCountsOnlyRegularFilesInsideTheInstallation() {
        val root = tmp.newFolder()
        val link = Files.createSymbolicLink(File(tmp.root, "game").toPath(), root.toPath()).toFile()
        val unrelated = tmp.newFolder()
        File(unrelated, "extra").writeBytes(ByteArray(100))
        File(root, "game.exe").writeBytes(ByteArray(31))
        File(root, ".droiddeck.json").writeText("metadata")
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "other").toPath(), unrelated.toPath())
        assertEquals(31L, InstallSize.measure(link))
        assertEquals(31L, storeSize(link))
    }

    @Test fun movedInstallDoesNotReuseAnotherRootsMeasurement() {
        val before = tmp.newFolder()
        val after = tmp.newFolder()
        File(before, "game.exe").writeBytes(ByteArray(1))
        File(after, "game.exe").writeBytes(ByteArray(2))
        assertEquals(1L, storeSize(before))
        assertEquals(2L, storeSize(after))
    }

    @Test fun failuresDoNotCachePartialTotals() {
        val root = tmp.newFolder()
        File(root, "game.exe").writeBytes(ByteArray(10))
        val child = File(root, "data").apply { mkdir() }
        File(child, "content").writeBytes(ByteArray(20))
        val permissions = Files.getPosixFilePermissions(child.toPath())
        try {
            Files.setPosixFilePermissions(child.toPath(), emptySet())
            org.junit.Assume.assumeFalse(Files.isReadable(child.toPath()))
            assertNull(InstallSize.measure(root))
            assertNull(storeSize(root))
        } finally {
            Files.setPosixFilePermissions(child.toPath(), permissions)
        }
        assertEquals(30L, storeSize(root))
    }

    @Test fun emptyDirectoryIsDistinctFromMissingCancelledAndOverBudget() {
        val root = tmp.newFolder()
        assertEquals(0L, InstallSize.measure(root))
        assertNull(InstallSize.measure(File(root, "missing")))
        File(root, "game.exe").writeBytes(ByteArray(10))
        assertNull(InstallSize.measure(root, maxEntries = 1))
        assertNull(InstallSize.measure(root, maxMillis = 0))
        var calls = 0
        assertNull(InstallSize.measure(root) { ++calls > 1 })
        assertEquals(10L, InstallSize.measure(root))
    }
}
