package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.runtime.LinuxRuntime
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
    fun signingOutPausesEverySteamDownload() {
        val deletes = java.util.concurrent.atomic.AtomicBoolean(false)
        val keys = (1..4).map { n ->
            val entry = DownloadEntry(Store.STEAM, "signout$n", "Game $n")
            DownloadQueue.enqueue(context, entry) {
                object : DownloadQueue.DownloadJob {
                    private val cancelled = CountDownLatch(1)

                    override fun run(handle: DownloadQueue.JobHandle): String? {
                        cancelled.await(30, TimeUnit.SECONDS)
                        return null
                    }

                    override fun cancel(deleteFiles: Boolean) {
                        if (deleteFiles) deletes.set(true)
                        cancelled.countDown()
                    }
                }
            }
            entry.key
        }
        try {
            SteamBackend.signOut(context)
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (keys.any { DownloadQueue.entry(it)?.state != DownloadState.PAUSED } && System.nanoTime() < until) Thread.sleep(10)
            assertEquals(List(keys.size) { DownloadState.PAUSED }, keys.map { DownloadQueue.entry(it)?.state })
            assertFalse(deletes.get())
        } finally {
            keys.forEach { DownloadQueue.cancel(context, it) }
        }
    }
}
