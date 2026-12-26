package com.droiddeck.launcher.session

import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionArtifactsCancelTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun recoveryRunsAtFullPriorityOnlyWhileSomethingWaitsForIt() {
        val background = android.os.Process.THREAD_PRIORITY_BACKGROUND
        val normal = android.os.Process.THREAD_PRIORITY_DEFAULT
        val tid = android.os.Process.myTid()
        fun priority() = android.os.Process.getThreadPriority(tid)

        SessionArtifacts.inBackground {
            assertEquals(background, priority())
            SessionArtifacts.hurried {
                SessionArtifacts.hurried { assertEquals(normal, priority()) }
                assertEquals(normal, priority())
            }
            assertEquals(background, priority())
        }
        assertEquals(normal, priority())
        SessionArtifacts.hurried { SessionArtifacts.inBackground { assertEquals(normal, priority()) } }
        SessionArtifacts.inBackground { assertEquals(background, priority()) }
    }

    @Test fun deleteFolderCancelsInFlightScrubAndWaitsBeforeDeleting() {
        val dir = tmp.newFolder("2026-12-04-01-steam")
        File(dir, "a.log").writeText("GET /x?sessionid=abcdef123456 200\n")
        File(dir, "b.log").writeText("GET /y?sessionid=abcdef123456 200\n")

        val enteredReplace = CountDownLatch(1)
        val allowReplaceReturn = CountDownLatch(1)
        val exitedReplace = AtomicBoolean(false)
        val scrubResult = AtomicReference<Boolean>()
        val exitedBeforeDelete = AtomicBoolean(false)

        val scrubber = Thread({
            scrubResult.set(
                SessionArtifacts.scrubAndMark(
                    dir,
                    beforeReplace = {
                        enteredReplace.countDown()
                        allowReplaceReturn.await(5, TimeUnit.SECONDS)
                        exitedReplace.set(true)
                    },
                )
            )
        }, "test-scrub")
        scrubber.start()

        assertTrue(enteredReplace.await(5, TimeUnit.SECONDS))

        val deleteResult = AtomicReference<Boolean>()
        val deleter = Thread({
            deleteResult.set(
                SessionArtifacts.deleteFolder(dir, timeoutMs = 5_000) { target ->
                    exitedBeforeDelete.set(exitedReplace.get())
                    target.deleteRecursively()
                }
            )
        }, "test-delete")
        deleter.start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!SessionArtifacts.isCancelled(dir) && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(SessionArtifacts.isCancelled(dir))
        assertTrue(dir.exists())

        allowReplaceReturn.countDown()
        scrubber.join(5_000)
        deleter.join(5_000)

        assertFalse(scrubber.isAlive)
        assertFalse(deleter.isAlive)
        assertEquals(false, scrubResult.get())
        assertTrue(exitedBeforeDelete.get())
        assertEquals(true, deleteResult.get())
        assertFalse(dir.exists())
        assertFalse(SessionArtifacts.isCancelled(dir))
    }

    @Test fun deleteFolderCancelsPendingCollectionBeforeCollectRuns() {
        val app = RuntimeEnvironment.getApplication()
        val dir = tmp.newFolder("2026-12-04-02-steam")
        File(dir, "session.log").writeText("GET /x?sessionid=abcdef123456 200\n")

        SessionArtifacts.collectionStarted(dir)

        val deleteResult = AtomicReference<Boolean>()
        val deleter = Thread({
            deleteResult.set(SessionArtifacts.deleteFolder(dir, timeoutMs = 5_000) { it.deleteRecursively() })
        }, "test-delete-pending")
        deleter.start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!SessionArtifacts.isCancelled(dir) && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(SessionArtifacts.isCancelled(dir))
        assertTrue(dir.exists())

        SessionArtifacts.collect(app, dir, "session stopped", alreadyStarted = true)
        deleter.join(5_000)

        assertFalse(deleter.isAlive)
        assertEquals(true, deleteResult.get())
        assertFalse(dir.exists())
        assertFalse(SessionArtifacts.isCancelled(dir))
    }

    @Test fun deleteFolderWaitsForAllOverlappingCollectors() {
        val app = RuntimeEnvironment.getApplication()
        val dir = tmp.newFolder("2026-12-04-02b-steam")
        File(dir, "session.log").writeText("hello\n")

        SessionArtifacts.collectionStarted(dir)
        SessionArtifacts.collectionStarted(dir)

        val deleteResult = AtomicReference<Boolean>()
        val deleter = Thread({
            deleteResult.set(SessionArtifacts.deleteFolder(dir, timeoutMs = 5_000) { it.deleteRecursively() })
        }, "test-delete-overlap")
        deleter.start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!SessionArtifacts.isCancelled(dir) && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(SessionArtifacts.isCancelled(dir))

        // First collector finishing must not unblock deletion while the second is still active.
        SessionArtifacts.collect(app, dir, "app crash", alreadyStarted = true)
        Thread.sleep(50)
        assertTrue(deleter.isAlive)
        assertTrue(dir.exists())

        SessionArtifacts.collect(app, dir, "session stopped", alreadyStarted = true)
        deleter.join(5_000)

        assertFalse(deleter.isAlive)
        assertEquals(true, deleteResult.get())
        assertFalse(dir.exists())
        assertFalse(SessionArtifacts.isCancelled(dir))
    }

    @Test fun clearAllCancelsInFlightCollectionAndRemovesFolder() {
        val app = RuntimeEnvironment.getApplication()
        val logRoot = LinuxRuntime.logDir(app)
        val dir = File(logRoot, "2026-12-04-03-steam").apply { mkdirs() }
        File(dir, "session.log").writeText("hello\n")

        SessionArtifacts.collectionStarted(dir)

        val cleared = AtomicReference<Int>()
        val cleaner = Thread({ cleared.set(SessionArtifacts.clearAll(app)) }, "test-clear-all")
        cleaner.start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!SessionArtifacts.isCancelled(dir) && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(SessionArtifacts.isCancelled(dir))
        assertTrue(dir.exists())

        SessionArtifacts.collect(app, dir, "session stopped", alreadyStarted = true)
        cleaner.join(5_000)

        assertFalse(cleaner.isAlive)
        assertEquals(1, cleared.get())
        assertFalse(dir.exists())
        assertFalse(SessionArtifacts.isCancelled(dir))
    }

    @Test fun bridgeFallbackStateUpdatesEvenWithoutFinishingTheReport() {
        val app = RuntimeEnvironment.getApplication()
        val dir = tmp.newFolder()
        val report = File(dir, GraphicsReport.FILE).apply { writeText("header\n") }
        val fallback = File(dir, "vkbridge-fallback").apply { writeText("  system\n\n memory \n") }

        GraphicsReport.recordBridgeFallback(app, dir)
        assertTrue(SessionPrefs.bridgeFellBack(app))
        assertTrue(SessionPrefs.bridgeFellBackForMemory(app))

        assertTrue(fallback.delete())
        GraphicsReport.recordBridgeFallback(app, dir)
        assertFalse(SessionPrefs.bridgeFellBack(app))
        assertFalse(SessionPrefs.bridgeFellBackForMemory(app))
        assertEquals("header\n", report.readText())
    }

    @Test fun graphicsReportFinishAbortsWhenCancelled() {
        assertGraphicsScanStops("app.log", cancelAt = 1, checks = 1)
    }

    @Test fun graphicsReportFinishChecksCancellationInsideAppLogScan() {
        // Initial check, then the scan's first line, then the post-scan guard.
        assertGraphicsScanStops("app.log", cancelAt = 2, checks = 3)
    }

    @Test fun graphicsReportFinishChecksCancellationInsideSessionLogScan() {
        // No app log: initial check and post-app guard, then the session scan and its guard.
        assertGraphicsScanStops("session.log", cancelAt = 3, checks = 4)
    }

    private fun assertGraphicsScanStops(file: String, cancelAt: Int, checks: Int) {
        val dir = tmp.newFolder()
        val report = File(dir, GraphicsReport.FILE).apply { writeText("header\n") }
        File(dir, file).writeText("vkbridge FAIL\n".repeat(20))
        val observed = AtomicInteger(0)

        GraphicsReport.finish(dir) { observed.incrementAndGet() >= cancelAt }

        assertEquals(checks, observed.get())
        assertEquals("header\n", report.readText())
    }

    @Test fun deleteFolderSkipsActiveFolderOnTimeout() {
        val dir = tmp.newFolder("2026-12-04-04-steam")
        File(dir, "session.log").writeText("hello\n")

        SessionArtifacts.collectionStarted(dir)
        val callbackRan = AtomicBoolean(false)
        try {
            val deleted = SessionArtifacts.deleteFolder(dir, timeoutMs = 20) { target ->
                callbackRan.set(true)
                target.deleteRecursively()
            }
            assertFalse(deleted)
            assertFalse(callbackRan.get())
            assertTrue(dir.exists())
            assertTrue(SessionArtifacts.isCancelled(dir))
        } finally {
            SessionArtifacts.collectionDone(dir)
        }
        assertFalse(SessionArtifacts.isCancelled(dir))
    }

    @Test fun deleteFolderCancelsMidStreamScrubAndClosesHandlesBeforeDeleting() {
        val dir = tmp.newFolder("2026-12-04-05-steam")
        val log = File(dir, "session.log")
        log.bufferedWriter().use { out ->
            repeat(2_000) { out.write("line $it GET /x?sessionid=abcdef123456 200\n") }
        }
        val tmpScrub = File(dir, ".session.log.scrub")

        val enteredMidStream = CountDownLatch(1)
        val allowContinue = CountDownLatch(1)
        val scrubResult = AtomicReference<Boolean>()
        val tmpGoneBeforeDelete = AtomicBoolean(false)
        val scrubber = Thread({
            scrubResult.set(
                SessionArtifacts.scrubAndMark(
                    dir,
                    stopWhenSessionStarts = true,
                    sessionStarted = {
                        if (tmpScrub.exists() && enteredMidStream.count > 0) {
                            enteredMidStream.countDown()
                            allowContinue.await(5, TimeUnit.SECONDS)
                        }
                        false
                    },
                )
            )
        }, "test-midstream-scrub")
        scrubber.start()

        assertTrue(enteredMidStream.await(5, TimeUnit.SECONDS))
        assertTrue(tmpScrub.exists())

        val deleteResult = AtomicReference<Boolean>()
        val deleter = Thread({
            deleteResult.set(
                SessionArtifacts.deleteFolder(dir, timeoutMs = 5_000) { target ->
                    tmpGoneBeforeDelete.set(!tmpScrub.exists())
                    target.deleteRecursively()
                }
            )
        }, "test-delete-midstream")
        deleter.start()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!SessionArtifacts.isCancelled(dir) && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertTrue(SessionArtifacts.isCancelled(dir))
        assertTrue(tmpScrub.exists())

        allowContinue.countDown()
        scrubber.join(5_000)
        deleter.join(5_000)

        assertFalse(scrubber.isAlive)
        assertFalse(deleter.isAlive)
        assertEquals(false, scrubResult.get())
        assertTrue(tmpGoneBeforeDelete.get())
        assertEquals(true, deleteResult.get())
        assertFalse(dir.exists())
        assertFalse(SessionArtifacts.isCancelled(dir))
    }
}
