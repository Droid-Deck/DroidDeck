package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreSizes
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    @Test fun retargetingOneLinkRefreshesBothFolderAndStoreSizes() {
        val link = File(tmp.root, "game")
        val game = InstalledStoreGame(StoreGameSidecar(Store.GOG, "link", "Game", "game.exe"), link)
        val app = RuntimeEnvironment.getApplication()
        FolderSizes.load(app)
        for (size in listOf(11, 22)) {
            val target = tmp.newFolder()
            File(target, "game.exe").writeBytes(ByteArray(size))
            Files.deleteIfExists(link.toPath())
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertEquals(size.toLong(), FolderSizes.request(link).get(5, TimeUnit.SECONDS))
            assertEquals(size.toLong(), StoreSizes.requestDisk(app, game.key, game).get(5, TimeUnit.SECONDS))
            assertEquals(size.toLong(), StoreSizes.resolveDisk(app, game.key, game).get(5, TimeUnit.SECONDS))
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            assertEquals(size.toLong(), FolderSizes.known[link.path])
            assertEquals(size.toLong(), StoreSizes.onDisk[game.key])
        }
    }

    @Test fun libraryBurstQueuesEveryDistinctInstallAndCoalescesDuplicates() {
        val release = CountDownLatch(1)
        val busy = CountDownLatch(2)
        val folder = tmp.newFolder()
        File(folder, "game.exe").writeBytes(ByteArray(9))
        val jobs = try {
            val jobs = (1..160).map { index ->
                InstallSize.submit("burst-$index", folder) { root, cancelled ->
                    busy.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    InstallSize.measure(root, cancelled = cancelled)
                }
            }
            assertTrue(busy.await(5, TimeUnit.SECONDS))
            assertSame(jobs.last(), InstallSize.submit("burst-160", folder) { _, _ -> error("duplicate") })
            jobs
        } finally {
            release.countDown()
        }
        jobs.forEach { assertEquals(9L, it.get(10, TimeUnit.SECONDS)) }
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
