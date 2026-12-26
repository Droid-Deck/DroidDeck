package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class SteamStoreDiscardTest {
    private val context = RuntimeEnvironment.getApplication()
    private val guest = "/root/.local/share/Steam"
    private val common get() = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/common")

    @Before
    fun clean() {
        File(LinuxRuntime.rootDir(context), "root/.local/share").deleteRecursively()
        File(context.filesDir, SteamStore.JOURNAL).deleteRecursively()
        common.mkdirs()
    }

    private fun game(name: String) = File(common, name).apply { mkdirs(); File(this, "game.exe").writeText("x") }

    @Test
    fun aCancelledDownloadRemovesTheFolderItMade() {
        val folder = File(common, "Game")
        assertTrue(SteamStore.claimFolder(context, 7, guest, folder))
        game("Game")
        SteamStore.discardPartial(context, 7, guest)
        assertFalse(folder.exists())
    }

    @Test
    fun aFolderThatWasThereBeforeTheDownloadStays() {
        val folder = game("Game")
        val created = SteamStore.claimFolder(context, 7, guest, folder)
        assertFalse(created)
        SteamStore.discardPartial(context, 7, guest)
        assertTrue(File(folder, "game.exe").isFile)
    }

    @Test
    fun aPlanThatNamesAnotherFolderDoesNotPutThatFolderAtRisk() {
        assertTrue(SteamStore.claimFolder(context, 7, guest, File(common, "Old name")))
        val made = game("Old name")
        val present = game("New name")
        val created = SteamStore.claimFolder(context, 7, guest, present)
        assertFalse(created)
        SteamStore.discardPartial(context, 7, guest)
        assertTrue(File(present, "game.exe").isFile)
        assertFalse(made.exists())
    }

    @Test
    fun aFolderThatReplacedTheDownloadsOwnStaysUnderTheSameName() {
        val folder = File(common, "Game")
        assertTrue(SteamStore.claimFolder(context, 7, guest, folder))
        val staging = File(common.parentFile, "downloading/7").apply { mkdirs() }
        folder.deleteRecursively()
        game("Game")
        assertFalse(SteamStore.claimFolder(context, 7, guest, folder))
        SteamStore.discardPartial(context, 7, guest)
        assertTrue(File(folder, "game.exe").isFile)
        assertFalse(staging.exists())
    }

    @Test
    fun aRecordWithoutTheFoldersIdentityKeepsTheFolder() {
        val folder = File(common, "Game")
        assertTrue(SteamStore.claimFolder(context, 7, guest, folder))
        File(context.filesDir, "${SteamStore.JOURNAL}/7").listFiles()!!.single { it.name.startsWith("created-") }.writeText("Game")
        SteamStore.discardPartial(context, 7, guest)
        assertTrue(folder.isDirectory)
    }

    /** A resumed job cancelled before it has planned anything, while another job's sign-in holds the engine. */
    @Test
    fun aResumedDownloadCancelledBeforeItPlansStillRemovesItsFolder() {
        val folder = File(common, "Game")
        assertTrue(SteamStore.claimFolder(context, 7, guest, folder))
        game("Game")
        val job = SteamInstallJob(context, 7, guest)
        val result = java.util.concurrent.atomic.AtomicReference<Result<String?>>()
        SteamEngine.lock.lock()
        try {
            val worker = Thread { result.set(runCatching { job.run(DownloadQueue.JobHandle("steam:7", AtomicBoolean(false))) }) }
            worker.start()
            Thread.sleep(500)
            assertTrue(worker.isAlive)
            job.cancel(deleteFiles = true)
            worker.join(5_000)
            assertFalse(worker.isAlive)
        } finally {
            SteamEngine.lock.unlock()
        }
        assertNull(result.get().getOrThrow())
        assertFalse(folder.exists())
    }

    @Test
    fun aFolderThatCannotBeCreatedFailsTheDownloadAndLeavesNoRecord() {
        val blocked = File(common, "file").apply { writeText("x") }
        assertThrows(java.io.IOException::class.java) { SteamStore.claimFolder(context, 7, guest, File(blocked, "Game")) }
        assertFalse(File(context.filesDir, "${SteamStore.JOURNAL}/7").listFiles().orEmpty().any { it.name.startsWith("created-") })
    }

    /** Jobs that run until cancelled, whether their worker had made them yet or not when the sign-out came. */
    @Test
    fun signingOutPausesEveryDownloadThatSignsInToSteam() {
        val deletes = AtomicBoolean(false)
        fun enqueue(id: String, running: CountDownLatch, cancelled: CountDownLatch): String {
            val entry = DownloadEntry(Store.STEAM, id, "Game $id")
            DownloadQueue.enqueue(context, entry) {
                object : DownloadQueue.DownloadJob {
                    override fun run(handle: DownloadQueue.JobHandle): String? {
                        running.countDown()
                        cancelled.await(30, TimeUnit.SECONDS)
                        return null
                    }

                    override fun cancel(deleteFiles: Boolean) {
                        if (deleteFiles) deletes.set(true)
                        cancelled.countDown()
                    }
                }
            }
            return entry.key
        }
        // A port's local job carries the Steam label but never signs in; it is running when the sign-out comes.
        val portRunning = CountDownLatch(1)
        val portCancelled = CountDownLatch(1)
        val port = enqueue("recomps-copy-signout", portRunning, portCancelled)
        assertTrue(portRunning.await(5, TimeUnit.SECONDS))
        val installs = (1..4).map { enqueue("$it", CountDownLatch(1), CountDownLatch(1)) }
        try {
            SteamBackend.signOut(context)
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (installs.any { DownloadQueue.entry(it)?.state != DownloadState.PAUSED } && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(List(installs.size) { DownloadState.PAUSED }, installs.map { DownloadQueue.entry(it)?.state })
            assertEquals(1L, portCancelled.count)
            assertEquals(DownloadState.RUNNING, DownloadQueue.entry(port)?.state)
            assertFalse(deletes.get())
        } finally {
            (installs + port).forEach { DownloadQueue.cancel(context, it) }
        }
    }

    @Test
    fun onlyDownloadsThatWaitForAConnectionArePausedForASession() {
        val running = CountDownLatch(1)
        val change = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val entry = DownloadEntry(Store.STEAM, "51", "Waiting")
        DownloadQueue.enqueue(context, entry) {
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    running.countDown()
                    change.await(10, TimeUnit.SECONDS)
                    if (stopped.count > 0) handle.waitingForNetwork()
                    stopped.await(30, TimeUnit.SECONDS)
                    return null
                }

                override fun cancel(deleteFiles: Boolean) = stopped.countDown()
            }
        }
        fun until(done: () -> Boolean): Boolean {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < end) {
                if (done()) return true
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            return false
        }
        try {
            assertTrue(running.await(5, TimeUnit.SECONDS))
            assertTrue(until { SteamStore.downloading() })
            assertFalse(SteamStore.pauseWaiting())
            assertEquals(1L, stopped.count)
            change.countDown()
            assertTrue(until { SteamStore.pauseWaiting() })
            assertTrue(until { !SteamStore.downloading() })
            assertEquals(DownloadState.PAUSED, DownloadQueue.entry(entry.key)?.state)
        } finally {
            DownloadQueue.cancel(context, entry.key)
        }
    }

    @Test
    fun aRestoreThatASignOutOvertookIsQueuedPaused() {
        val item = CatalogItem(Store.STEAM, "41", "Restored", imageUrl = null, extra = mapOf("library" to guest))
        SteamStore.restore(context, item)
        SteamBackend.signOut(context)
        val key = SteamStore.key(41)
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (DownloadQueue.entry(key)?.state != DownloadState.PAUSED && System.nanoTime() < until) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(DownloadState.PAUSED, DownloadQueue.entry(key)?.state)
        } finally {
            DownloadQueue.cancel(context, key)
        }
    }
}
