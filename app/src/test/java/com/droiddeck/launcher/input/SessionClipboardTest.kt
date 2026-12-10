package com.droiddeck.launcher.input

import android.content.ClipboardManager
import android.content.Context
import android.os.FileObserver
import android.os.Looper
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [SessionClipboardTest.CompositorShadow::class])
class SessionClipboardTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun clearGuestQueueRemovesOtherSessionsAndKeepsTheCurrentOne() {
        val previous = SessionClipboard.guestFile(context, "old").parentFile!!
        val current = SessionClipboard.guestFile(context, "new").parentFile!!
        previous.mkdirs()
        current.mkdirs()
        File(previous, "text.queue.1.ready").writeText("old")
        File(current, "text.queue.1.ready").writeText("same session")
        SessionClipboard.clearGuestQueue(context, "new")
        assertFalse(previous.exists())
        assertEquals(listOf("text.queue.1.ready"), current.listFiles()!!.map { it.name })
    }

    @Test fun guestQueuesOfDifferentSessionsAreSeparateDirectories() {
        assertNotEquals(
            SessionClipboard.guestFile(context, "a").parentFile,
            SessionClipboard.guestFile(context, "b").parentFile,
        )
    }

    @Test fun readyFilesPresentAtStartupAreFoundInOrder() {
        val guestFile = SessionClipboard.guestFile(context, "session")
        val dir = guestFile.parentFile!!
        dir.mkdirs()
        listOf("text.queue.2.1.ready", "text.queue.1.1.ready", "text.queue.3.1.pending", "text.queue.0.1.ready.5.claimed", "other.queue.1.ready")
            .forEach { File(dir, it).writeText("x") }
        assertEquals(
            listOf("text.queue.1.1.ready", "text.queue.2.1.ready"),
            SessionClipboard.readyGuestFiles(guestFile).map { it.name },
        )
    }

    @Test fun resumeBeforeSessionIdAssignedBindsTheQueueOnceTheIdArrives() {
        val sessionId = "bound-later"
        val queued = File(SessionClipboard.guestFile(context, sessionId).parentFile!!, "text.queue.1.1.ready")
        queued.parentFile!!.mkdirs()
        queued.writeText("from desktop")
        SessionState.sessionId = null
        SessionState.mode = SessionService.MODE_DESKTOP
        val clipboard = SessionClipboard(context) { true }
        clipboard.start()
        try {
            assertTrue(queued.exists())
            SessionState.sessionId = sessionId
            shadowOf(Looper.getMainLooper()).idle()
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val deadline = System.currentTimeMillis() + 5000
            while (manager.primaryClip?.getItemAt(0)?.text?.toString() != "from desktop" && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            assertFalse(queued.exists())
            assertEquals("from desktop", manager.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    private fun awaitClaimed(dir: File) {
        val deadline = System.currentTimeMillis() + 5000
        while (dir.listFiles()!!.none { it.name.endsWith(".claimed") } && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitQueueDrained(dir: File) {
        fun busy() = dir.listFiles()!!.any { it.name.endsWith(".claimed") || it.name.endsWith(".ready") }
        val deadline = System.currentTimeMillis() + 5000
        while (busy() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertFalse(busy())
    }

    private class Away(val dir: File, val manager: ClipboardManager, val clipboard: SessionClipboard) {
        var focus = true
    }

    private fun startAway(sessionId: String): Away {
        val dir = SessionClipboard.guestFile(context, sessionId).parentFile!!
        dir.mkdirs()
        SessionState.sessionId = sessionId
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        lateinit var away: Away
        away = Away(dir, manager, SessionClipboard(context) { away.focus })
        away.clipboard.start()
        shadowOf(Looper.getMainLooper()).idle()
        away.clipboard.stop()
        File(dir, "text.queue.1.1.ready").writeText("from desktop")
        away.focus = false
        away.clipboard.start()
        awaitClaimed(dir)
        assertTrue(dir.listFiles()!!.any { it.name.endsWith(".claimed") })
        assertEquals("phone", manager.primaryClip?.getItemAt(0)?.text?.toString())
        return away
    }

    private fun androidText(manager: ClipboardManager) = manager.primaryClip?.getItemAt(0)?.text?.toString()

    private fun runDeferredCopy(androidChangesWhileAway: Boolean): String? {
        val away = startAway(if (androidChangesWhileAway) "focus-newer" else "focus-same")
        try {
            if (androidChangesWhileAway) away.manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
            away.focus = true
            away.clipboard.refresh()
            assertTrue(away.dir.listFiles()!!.none { it.name.endsWith(".claimed") })
            return androidText(away.manager)
        } finally {
            away.clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun copyArrivingWithoutFocusIsDeliveredWhenFocusReturns() {
        assertEquals("from desktop", runDeferredCopy(androidChangesWhileAway = false))
    }

    @Test fun copyArrivingWithoutFocusDoesNotOverwriteANewerAndroidCopy() {
        assertEquals("newer", runDeferredCopy(androidChangesWhileAway = true))
    }

    @Test fun unknownGenerationFromFirstUnfocusedStartDoesNotReplaceAndroidText() {
        val id = "unfocused-start"
        val dir = SessionClipboard.guestFile(context, id).parentFile!!
        dir.mkdirs()
        File(dir, "text.queue.1.1.ready").writeText("desktop before focus")
        SessionState.sessionId = id
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        var focus = false
        val clipboard = SessionClipboard(context) { focus }
        clipboard.start()
        try {
            awaitClaimed(dir)
            assertTrue(dir.listFiles()!!.any { it.name.endsWith(".claimed") })
            manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
            focus = true
            clipboard.refresh()
            awaitQueueDrained(dir)
            assertEquals("newer", androidText(manager))
        } finally {
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun staleDesktopCopyCannotSatisfyAnArmedGameFieldCapture() {
        val away = startAway("game-capture")
        var captured: String? = null
        try {
            away.clipboard.captureGuest(5000) { captured = it }
            away.manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
            away.focus = true
            away.clipboard.refresh()
            awaitQueueDrained(away.dir)
            assertNull(captured)
            assertEquals("newer", androidText(away.manager))
        } finally {
            away.clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun pausedDesktopCopyDoesNotOverwriteANewerAndroidCopyOnResume() {
        val away = startAway("paused")
        val ready = File(away.dir, "text.queue.1.1.ready")
        try {
            away.clipboard.stop()
            assertTrue(ready.exists())
            away.manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
            away.focus = true
            away.clipboard.start()
            awaitQueueDrained(away.dir)
            assertEquals("newer", androidText(away.manager))
        } finally {
            away.clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun pausedDesktopCopyIsRejectedWhenAndroidClipboardIsClearedBeforeResume() {
        val away = startAway("paused-cleared")
        val ready = File(away.dir, "text.queue.1.1.ready")
        try {
            away.clipboard.stop()
            assertTrue(ready.exists())
            away.manager.clearPrimaryClip()
            assertNull(androidText(away.manager))
            away.focus = true
            away.clipboard.start()
            awaitQueueDrained(away.dir)
            assertNull(androidText(away.manager))
        } finally {
            away.clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun copyQueuedWhileObserverIsStoppedDoesNotReplaceANewerAndroidCopyAfterRecreation() {
        val sessionId = "queued-during-recreation"
        val file = File(SessionClipboard.guestFile(context, sessionId).parentFile!!, "text.queue.1.1.ready")
        file.parentFile!!.mkdirs()
        SessionState.sessionId = sessionId
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        val queueState = SessionClipboard.DesktopQueueState()
        val before = SessionClipboard(context, queueState = queueState) { true }
        before.start()
        before.stop()
        val clipboard = SessionClipboard(context, queueState = queueState) { true }
        try {
            file.writeText("copy from desktop while paused")
            manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
            clipboard.start()
            awaitQueueDrained(file.parentFile!!)
            assertEquals("newer", androidText(manager))
        } finally {
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun pauseDuringASecondReadDoesNotDiscardTheCopyAfterDirectDelivery() {
        val sessionId = "pause-after-direct-delivery"
        val dir = SessionClipboard.guestFile(context, sessionId).parentFile!!
        dir.mkdirs()
        File(dir, "text.queue.1.1.ready").writeText("first")
        File(dir, "text.queue.2.1.ready").writeText("second")
        SessionState.sessionId = null
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        val allowFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val allowSecond = CountDownLatch(1)
        val reads = AtomicInteger()
        val clipboard = SessionClipboard(context, readGuestText = { file ->
            when (reads.incrementAndGet()) {
                1 -> allowFirst.await(5, TimeUnit.SECONDS)
                2 -> {
                    secondStarted.countDown()
                    allowSecond.await(5, TimeUnit.SECONDS)
                }
            }
            file.takeIf { it.exists() }?.let(GuestClipboardTextReader::read)
        }) { true }

        clipboard.start()
        try {
            SessionState.sessionId = sessionId
            shadowOf(Looper.getMainLooper()).idle()
            allowFirst.countDown()
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("first", androidText(manager))
            clipboard.stop()
            clipboard.start()
            awaitQueueDrained(dir)
            assertEquals("second", androidText(manager))
        } finally {
            allowFirst.countDown()
            allowSecond.countDown()
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun stoppingDuringAReadKeepsTheOriginalClipboardBaseline() {
        verifyNewAndroidCopyDuringARead(pause = true)
    }

    @Test fun liveQueueReadDoesNotReplaceANewerAndroidCopy() {
        verifyNewAndroidCopyDuringARead(pause = false)
    }

    private fun verifyNewAndroidCopyDuringARead(pause: Boolean) {
        val sessionId = if (pause) "stop-during-read" else "live-read"
        val ready = File(SessionClipboard.guestFile(context, sessionId).parentFile!!, "text.queue.1.1.ready")
        ready.parentFile!!.mkdirs()
        ready.writeText("copy from desktop")
        SessionState.sessionId = null
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        val firstReadStarted = CountDownLatch(1)
        val resumeFirstRead = CountDownLatch(1)
        val reads = AtomicInteger()
        val clipboard = SessionClipboard(context, readGuestText = { file ->
            if (reads.incrementAndGet() == 1) {
                firstReadStarted.countDown()
                resumeFirstRead.await(5, TimeUnit.SECONDS)
            }
            file.takeIf { it.exists() }?.let(GuestClipboardTextReader::read)
        }) { true }

        clipboard.start()
        try {
            SessionState.sessionId = sessionId
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(firstReadStarted.await(5, TimeUnit.SECONDS))
            if (pause) {
                clipboard.stop()
                assertTrue(ready.exists())
            }
            manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
            if (pause) clipboard.start() else resumeFirstRead.countDown()
            awaitQueueDrained(ready.parentFile!!)
            assertEquals("newer", androidText(manager))
        } finally {
            resumeFirstRead.countDown()
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun replayUsesTheAndroidSelectionAppliedByThePrecedingCopy() {
        val sessionId = "batch-after-direct-delivery"
        val dir = SessionClipboard.guestFile(context, sessionId).parentFile!!
        dir.mkdirs()
        SessionState.sessionId = sessionId
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        val secondStarted = CountDownLatch(1)
        val allowSecond = CountDownLatch(1)
        var focus = true
        val clipboard = SessionClipboard(context, readGuestText = { file ->
            if (file.name.startsWith("text.queue.2.")) {
                secondStarted.countDown()
                allowSecond.await(5, TimeUnit.SECONDS)
            }
            file.takeIf { it.exists() }?.let(GuestClipboardTextReader::read)
        }) { focus }
        val looper = shadowOf(Looper.getMainLooper())

        clipboard.start()
        clipboard.stop()
        listOf("first", "second").forEachIndexed { index, text ->
            File(dir, "text.queue.${index + 1}.1.ready").writeText(text)
        }
        clipboard.start()
        try {
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            looper.idle()
            assertEquals("first", androidText(manager))
            focus = false
            val third = File(dir, "text.queue.3.1.ready")
            third.writeText("third")
            ReflectionHelpers.getField<FileObserver>(clipboard, "guestObserver").onEvent(FileObserver.MOVED_TO, third.name)
            allowSecond.countDown()
            val pending = ReflectionHelpers.getField<List<*>>(clipboard, "deferredGuestCopies")
            val deadline = System.currentTimeMillis() + 5000
            while (pending.size < 2 && System.currentTimeMillis() < deadline) {
                looper.idle()
                Thread.sleep(20)
            }
            assertEquals(2, pending.size)
            focus = true
            clipboard.refresh()
            assertEquals("third", androidText(manager))
        } finally {
            allowSecond.countDown()
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun anEventAlreadyWaitingForTheReaderKeepsItsEarlierGeneration() {
        verifyEventWaitingForReader(pause = false, androidChanges = true)
    }

    @Test fun anUnclaimedEventRetainsItsGenerationAcrossAStop() {
        verifyEventWaitingForReader(pause = true, androidChanges = true)
    }

    @Test fun anUnclaimedEventRemainsDeliverableWhenAndroidIsUnchangedAcrossAStop() {
        verifyEventWaitingForReader(pause = true, androidChanges = false)
    }

    private fun verifyEventWaitingForReader(pause: Boolean, androidChanges: Boolean) {
        val sessionId = "queued-behind-a-read"
        val dir = SessionClipboard.guestFile(context, sessionId).parentFile!!
        dir.mkdirs()
        File(dir, "text.queue.1.1.ready").writeText("first")
        SessionState.sessionId = null
        SessionState.mode = SessionService.MODE_DESKTOP
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "phone"))
        val firstStarted = CountDownLatch(1)
        val allowFirst = CountDownLatch(1)
        val clipboard = SessionClipboard(context, readGuestText = { file ->
            if (file.name.startsWith("text.queue.1.")) {
                firstStarted.countDown()
                allowFirst.await(5, TimeUnit.SECONDS)
            }
            file.takeIf { it.exists() }?.let(GuestClipboardTextReader::read)
        }) { true }
        val looper = shadowOf(Looper.getMainLooper())

        clipboard.start()
        try {
            SessionState.sessionId = sessionId
            looper.idle()
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            val second = File(dir, "text.queue.2.1.ready")
            second.writeText("second")
            ReflectionHelpers.getField<FileObserver>(clipboard, "guestObserver").onEvent(FileObserver.MOVED_TO, second.name)
            if (androidChanges) {
                manager.setPrimaryClip(android.content.ClipData.newPlainText("t", "newer"))
                clipboard.refresh()
            }
            if (pause) {
                clipboard.stop()
                assertTrue(second.exists())
                clipboard.start()
            }
            allowFirst.countDown()
            awaitQueueDrained(dir)
            assertEquals(if (androidChanges) "newer" else "second", androidText(manager))
        } finally {
            allowFirst.countDown()
            clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Test fun twoPausedDesktopCopiesEndWithTheLaterOneOnResume() {
        val away = startAway("paused-two")
        try {
            away.clipboard.stop()
            val pending = File(away.dir, "text.queue.1.2.pending")
            pending.writeText("second from desktop")
            assertTrue(pending.renameTo(File(away.dir, "text.queue.1.2.ready")))
            away.clipboard.start()
            val claimDeadline = System.currentTimeMillis() + 5000
            while (away.dir.listFiles()!!.count { it.name.endsWith(".claimed") } < 2 && System.currentTimeMillis() < claimDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, away.dir.listFiles()!!.count { it.name.endsWith(".claimed") })
            assertTrue(away.dir.listFiles()!!.none { it.name.endsWith(".ready") })
            assertEquals("phone", androidText(away.manager))
            away.clipboard.stop()
            away.focus = true
            away.clipboard.start()
            awaitQueueDrained(away.dir)
            assertEquals("second from desktop", androidText(away.manager))
        } finally {
            away.clipboard.stop()
            SessionState.sessionId = null
        }
    }

    @Implements(value = WaylandCompositor::class, isInAndroidSdk = false)
    class CompositorShadow {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun nativeSetClipboardText(utf8: ByteArray?) {}
        }
    }
}
