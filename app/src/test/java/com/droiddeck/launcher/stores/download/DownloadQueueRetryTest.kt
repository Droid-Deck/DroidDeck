package com.droiddeck.launcher.stores.download

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.*
import com.droiddeck.launcher.stores.xbox.XboxInstallReceipt
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DownloadQueueRetryTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun cleanRows() { DownloadQueue.dismissFinished(); StoreSizes.known.clear() }

    private fun awaitFailure(key: String, error: String) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            val entry = DownloadQueue.entry(key)
            if (entry?.state == DownloadState.FAILED && entry.error == error) return
            Thread.sleep(10)
        }
        fail("Expected failed real job: ${DownloadQueue.entry(key)}")
    }

    @Test fun storageRetryRechecksThenRunsTheRealBackendAndNormalRetryStillWorks() {
        StoreInstallRoot.internalRoot(app).mkdirs()
        ShadowStatFs.registerStats(StoreInstallRoot.internalRoot(app).path, 1024, 100, 100)
        val item = CatalogItem(Store.GOG, "preflight-retry", "Preflight retry", imageUrl = null, sizeBytes = Long.MAX_VALUE)
        val runs = AtomicInteger()
        var lastTarget: File? = null
        val previous = StoresState.backend(Store.GOG)
        val backend = object : StoreBackend {
            override val store = Store.GOG
            override fun signIn(context: Context) {}
            override fun signOut(context: Context) {}
            override fun syncLibrary(context: Context, force: Boolean) {}
            override fun loadShelves(context: Context, force: Boolean) {}
            override fun uninstall(context: Context, game: InstalledStoreGame) {}
            override fun install(context: Context, item: CatalogItem, root: File) {
                lastTarget = root
                DownloadQueue.enqueue(context, DownloadEntry(item.store, item.id, item.title)) {
                    object : DownloadQueue.DownloadJob {
                        override fun run(handle: DownloadQueue.JobHandle): String? {
                            throw IllegalStateException("backend-${runs.incrementAndGet()}")
                        }
                        override fun cancel(deleteFiles: Boolean) {}
                    }
                }
            }
        }
        StoresState.register(backend)
        try {
            StoresState.install(app, item)
            assertEquals(DownloadState.FAILED, DownloadQueue.entry(item.key)?.state)
            DownloadQueue.retry(app, item.key)
            assertEquals(DownloadState.FAILED, DownloadQueue.entry(item.key)?.state)
            assertEquals(0, runs.get())
            StoreSizes.known[item.key] = 1
            DownloadQueue.retry(app, item.key)
            awaitFailure(item.key, "backend-1")
            DownloadQueue.retry(app, item.key)
            awaitFailure(item.key, "backend-2")
            DownloadQueue.clear(app, item.key)
            assertNull(DownloadQueue.entry(item.key))

            val card = File(app.filesDir, "retry-card").apply { mkdirs() }
            SessionPrefs.setGameStorage(app, card.path, "Card")
            val target = File(card, "Games")
            val folder = File(StoreInstallRoot.storeDir(target, item.store), StoreInstallRoot.folderName(item.title, item.id)).apply { mkdirs() }
            StoreInstalls.begin(folder, item.store, item.id, item.title, null, null)
            StoreSizes.known[item.key] = Long.MAX_VALUE
            StoresState.unfinished = StoreInstallRoot.unfinished(app)
            DownloadQueue.holdPaused(item.key)
            StoresState.requestInstall(app, item)
            assertEquals(target, lastTarget)
            assertEquals(DownloadState.PAUSED, DownloadQueue.entry(item.key)?.state)
            assertEquals(2, runs.get())
            val saved = File(app.filesDir, "store-queue.json")
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var correctSavedRoot = false
            while (!correctSavedRoot && System.nanoTime() < until) {
                correctSavedRoot = runCatching {
                    val rows = JSONArray(saved.readText())
                    (0 until rows.length()).any { i ->
                        val row = rows.getJSONObject(i)
                        row.getJSONObject("item").getString("id") == item.id &&
                            row.getString("root") == target.absolutePath && row.getBoolean("paused")
                    }
                }.getOrDefault(false)
                if (!correctSavedRoot) Thread.sleep(10)
            }
            assertTrue("Paused saved queue must remember the existing card root", correctSavedRoot)
            DownloadQueue.clear(app, item.key)
        } finally {
            if (previous != null) StoresState.register(previous)
            SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
            StoresState.unfinished = emptyList()
        }
    }

    @Test fun xboxCheckpointPersistsTheAcceptedJobsStartBoundary() {
        val item = CatalogItem(Store.XBOX, "xbox-checkpoint", "Xbox checkpoint", imageUrl = null)
        val entry = DownloadEntry(item.store, item.id, item.title)
        val attempt = XboxInstallReceipt.Attempt(started = false)
        fun savedStarted(): Boolean {
            val rows = JSONArray(File(app.filesDir, "store-queue.json").readText())
            return (0 until rows.length()).map(rows::getJSONObject)
                .single { it.getJSONObject("item").getString("id") == item.id }
                .optBoolean("xboxStarted")
        }
        fun enqueue(candidate: XboxInstallReceipt.Attempt) {
            DownloadQueue.enqueue(app, entry, { SavedQueue.remember(app, item, null, candidate) }) {
                object : DownloadQueue.DownloadJob {
                    override fun run(handle: DownloadQueue.JobHandle): String? = error("Paused job must not run")
                    override fun cancel(deleteFiles: Boolean) {}
                }
            }
        }

        DownloadQueue.holdPaused(entry.key)
        try {
            enqueue(attempt)
            DownloadQueue.checkpointXboxStart()
            assertFalse(savedStarted())

            enqueue(XboxInstallReceipt.Attempt(started = false))
            attempt.begin(installed = false) { fail("No old receipt to retire") }
            DownloadQueue.checkpointXboxStart()
            assertTrue(savedStarted())
        } finally {
            DownloadQueue.clear(app, entry.key)
        }
    }

    @Test fun preflightClearRemovesTheRowWithoutRunningItsRetry() {
        val entry = DownloadEntry(Store.AMAZON, "clear-preflight", "Clear")
        DownloadQueue.recordFailed(app, entry, "storage") { fail("Clear must not retry") }
        DownloadQueue.clear(app, entry.key)
        assertNull(DownloadQueue.entry(entry.key))
    }

    @Test fun heldPausedBackendRestoresAndResumesWithoutAPlaceholder() {
        val entry = DownloadEntry(Store.GOG, "restored-paused", "Paused")
        val ran = CountDownLatch(1)
        DownloadQueue.holdPaused(entry.key)
        DownloadQueue.enqueue(app, entry) {
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    ran.countDown()
                    throw IllegalStateException("restored")
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
        }
        assertEquals(DownloadState.PAUSED, DownloadQueue.entry(entry.key)?.state)
        assertEquals(1L, ran.count)
        DownloadQueue.resume(app, entry.key)
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        awaitFailure(entry.key, "restored")
    }

    @Test fun cancellingOrPausingARunningJobUpdatesSavedQueueImmediately() {
        val saved = File(app.filesDir, "store-queue.json")
        fun savedRow(id: String): org.json.JSONObject? = runCatching {
            val rows = JSONArray(saved.readText())
            (0 until rows.length()).map(rows::getJSONObject).firstOrNull { it.optJSONObject("item")?.optString("id") == id }
        }.getOrNull()
        fun awaitCondition(check: () -> Boolean): Boolean {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < until) {
                if (check()) return true
                Thread.sleep(10)
            }
            return false
        }

        val cancelItem = CatalogItem(Store.GOG, "running-cancel-saved", "Running cancel", imageUrl = null)
        val cancelStarted = CountDownLatch(1)
        val cancelRelease = CountDownLatch(1)
        DownloadQueue.enqueue(app, DownloadEntry(cancelItem.store, cancelItem.id, cancelItem.title), { SavedQueue.remember(app, cancelItem, null) }) {
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    cancelStarted.countDown()
                    cancelRelease.await()
                    return null
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
        }
        try {
            assertTrue(cancelStarted.await(5, TimeUnit.SECONDS))
            assertTrue(awaitCondition { savedRow(cancelItem.id) != null })
            DownloadQueue.cancel(app, cancelItem.key)
            assertTrue("Cancelled running job must be removed from SavedQueue before worker exits",
                awaitCondition { savedRow(cancelItem.id) == null })
            // A late pause while the cancelled job is still unwinding must be rejected and not re-save PAUSED.
            assertFalse(DownloadQueue.pause(cancelItem.key))
            cancelRelease.countDown()
            assertTrue(awaitCondition { DownloadQueue.entry(cancelItem.key)?.state == DownloadState.CANCELLED })
            assertNull(savedRow(cancelItem.id))
        } finally {
            cancelRelease.countDown()
            awaitCondition { DownloadQueue.entry(cancelItem.key)?.state != DownloadState.RUNNING }
            DownloadQueue.clear(app, cancelItem.key)
        }

        val pauseItem = CatalogItem(Store.GOG, "running-pause-saved", "Running pause", imageUrl = null)
        val pauseStarted = CountDownLatch(1)
        val pauseRelease = CountDownLatch(1)
        DownloadQueue.enqueue(app, DownloadEntry(pauseItem.store, pauseItem.id, pauseItem.title), { SavedQueue.remember(app, pauseItem, null) }) {
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    pauseStarted.countDown()
                    pauseRelease.await()
                    return null
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
        }
        try {
            assertTrue(pauseStarted.await(5, TimeUnit.SECONDS))
            assertTrue(awaitCondition { savedRow(pauseItem.id)?.optBoolean("paused") == false })
            assertTrue(DownloadQueue.pause(pauseItem.key))
            assertTrue("Paused running job must be marked paused in SavedQueue before worker exits",
                awaitCondition { savedRow(pauseItem.id)?.optBoolean("paused") == true })
            // Cancelling a paused entry after the worker has exited must remove it from SavedQueue, not re-save PAUSED.
            pauseRelease.countDown()
            assertTrue(awaitCondition { DownloadQueue.entry(pauseItem.key)?.state == DownloadState.PAUSED })
            DownloadQueue.cancel(app, pauseItem.key)
            assertTrue("Cancelling a paused entry must remove it from SavedQueue",
                awaitCondition { savedRow(pauseItem.id) == null })
            assertEquals(DownloadState.CANCELLED, DownloadQueue.entry(pauseItem.key)?.state)
        } finally {
            pauseRelease.countDown()
            awaitCondition { DownloadQueue.entry(pauseItem.key)?.state != DownloadState.RUNNING }
            DownloadQueue.clear(app, pauseItem.key)
        }

        val pauseThenCancelItem = CatalogItem(Store.GOG, "running-pause-then-cancel", "Pause then cancel", imageUrl = null)
        val ptcStarted = CountDownLatch(1)
        val ptcRelease = CountDownLatch(1)
        DownloadQueue.enqueue(app, DownloadEntry(pauseThenCancelItem.store, pauseThenCancelItem.id, pauseThenCancelItem.title), { SavedQueue.remember(app, pauseThenCancelItem, null) }) {
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    ptcStarted.countDown()
                    ptcRelease.await()
                    return null
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
        }
        try {
            assertTrue(ptcStarted.await(5, TimeUnit.SECONDS))
            assertTrue(awaitCondition { savedRow(pauseThenCancelItem.id)?.optBoolean("paused") == false })
            DownloadQueue.pause(pauseThenCancelItem.key)
            assertTrue(awaitCondition { savedRow(pauseThenCancelItem.id)?.optBoolean("paused") == true })
            // Cancelling before the worker exits must clear pauseRequested so it drops from SavedQueue and finalizes as CANCELLED.
            DownloadQueue.cancel(app, pauseThenCancelItem.key)
            assertTrue("Cancelling a pausing job must remove it from SavedQueue",
                awaitCondition { savedRow(pauseThenCancelItem.id) == null })
            ptcRelease.countDown()
            assertTrue(awaitCondition { DownloadQueue.entry(pauseThenCancelItem.key)?.state == DownloadState.CANCELLED })
            assertNull(savedRow(pauseThenCancelItem.id))
        } finally {
            ptcRelease.countDown()
            awaitCondition { DownloadQueue.entry(pauseThenCancelItem.key)?.state != DownloadState.RUNNING }
            DownloadQueue.clear(app, pauseThenCancelItem.key)
        }

        val earlyPauseItem = CatalogItem(Store.GOG, "running-early-pause", "Early pause", imageUrl = null)
        val inFactory = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val observedCancelledInRun = AtomicBoolean(false)
        val jobCancelled = AtomicBoolean(false)
        DownloadQueue.enqueue(app, DownloadEntry(earlyPauseItem.store, earlyPauseItem.id, earlyPauseItem.title), { SavedQueue.remember(app, earlyPauseItem, null) }) {
            inFactory.countDown()
            releaseFactory.await()
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    observedCancelledInRun.set(jobCancelled.get() && handle.isCancelled)
                    return null
                }
                override fun cancel(deleteFiles: Boolean) {
                    if (!deleteFiles) jobCancelled.set(true)
                }
            }
        }
        try {
            assertTrue(inFactory.await(5, TimeUnit.SECONDS))
            assertTrue(DownloadQueue.pause(earlyPauseItem.key))
            releaseFactory.countDown()
            assertTrue(awaitCondition { DownloadQueue.entry(earlyPauseItem.key)?.state == DownloadState.PAUSED })
            assertTrue("Job paused before assignment must receive cancel(deleteFiles = false) before run()", observedCancelledInRun.get())
        } finally {
            releaseFactory.countDown()
            awaitCondition { DownloadQueue.entry(earlyPauseItem.key)?.state != DownloadState.RUNNING }
            DownloadQueue.clear(app, earlyPauseItem.key)
        }
    }

    @Test fun earlyCancelledStoreInstallersDoNotCreateInstallingRecord() {
        val base = File(app.cacheDir, "early-cancel-installers-${System.nanoTime()}").apply { mkdirs() }
        try {
            fun place(item: CatalogItem, folder: File) = com.droiddeck.launcher.stores.StoreJobFolder(app, item, folder)
            val ubisoft = CatalogItem(Store.UBISOFT, "ub-1", "Ubi", imageUrl = null)
            val rockstar = CatalogItem(Store.ROCKSTAR, "rs-1", "R*", imageUrl = null)
            val jobs = listOf(
                "amazon" to { f: File -> com.droiddeck.launcher.stores.amazon.AmazonInstaller(app, CatalogItem(Store.AMAZON, "amz-1", "Amz", imageUrl = null), f) },
                "ea" to { f: File -> com.droiddeck.launcher.stores.ea.EaInstaller(app, CatalogItem(Store.EA, "ea-1", "EA", imageUrl = null), f) },
                "epic" to { f: File -> com.droiddeck.launcher.stores.epic.EpicInstaller(app, CatalogItem(Store.EPIC, "ep-1", "Epic", imageUrl = null), f) },
                "ubisoft" to { f: File -> com.droiddeck.launcher.stores.ubisoft.UbisoftInstaller(app, ubisoft, place(ubisoft, f)) },
                "rockstar" to { f: File -> com.droiddeck.launcher.stores.rockstar.RockstarInstaller(app, rockstar, place(rockstar, f)) },
                "itch" to { f: File -> com.droiddeck.launcher.stores.itch.ItchInstaller(app, CatalogItem(Store.ITCH, "it-1", "Itch", imageUrl = null), f) },
            )
            for ((name, make) in jobs) {
                val folder = File(base, name)
                val job = make(folder)
                job.cancel(deleteFiles = false)
                val result = job.run(DownloadQueue.JobHandle("$name:1", AtomicBoolean(true)))
                assertNull("$name must return null when cancelled before run", result)
                assertFalse("$name must not create folder/sidecar when cancelled before run", folder.exists())
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test fun aJobCancelledBeforeItExistsKnowsItsFilesAreDiscarded() {
        fun discarded(id: String, stop: (String) -> Unit): Boolean? {
            val entry = DownloadEntry(Store.GOG, id, id)
            val seen = java.util.concurrent.LinkedBlockingQueue<Boolean>()
            DownloadQueue.enqueue(app, entry) {
                stop(entry.key)
                object : DownloadQueue.DownloadJob {
                    override fun run(handle: DownloadQueue.JobHandle): String? { seen += DownloadQueue.isDiscarded(handle.key); return null }
                    override fun cancel(deleteFiles: Boolean) {}
                }
            }
            return seen.poll(5, TimeUnit.SECONDS)
        }
        assertEquals(true, discarded("cancelled-before-job") { DownloadQueue.cancel(app, it) })
        assertEquals(false, discarded("paused-before-job") { assertTrue(DownloadQueue.pause(it)) })
    }
}
