package com.droiddeck.launcher.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import com.droiddeck.launcher.SessionActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AdaptiveSuspendReturnTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun onlyOneReturningActivityCanTakeTheThaw() {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            SessionState.autoThawSlot = "saved"
            val readers = List(2) { pool.submit<String?> { start.await(); SessionState.consumeAutoThawSlot() } }
            start.countDown()
            assertEquals(listOf("saved"), readers.mapNotNull { it.get(5, TimeUnit.SECONDS) })
            assertNull(SessionState.consumeAutoThawSlot())
        } finally {
            pool.shutdownNow()
            SessionState.autoThawSlot = null
        }
    }

    @Test fun notificationRelaunchesAnIdleOrFailedSessionScreen() {
        try {
            for (phase in listOf(SessionPhase.IDLE, SessionPhase.FAILED)) {
                SessionState.phase = phase
                val controller = Robolectric.buildActivity(SessionActivity::class.java)
                val activity = controller.get()
                controller.newIntent(HibernationNotification.restoreIntent(activity, "saved"))
                assertTrue(phase.name, activity.isFinishing)
                val launch = shadowOf(activity).nextStartedActivity
                assertEquals(SessionActivity::class.java.name, launch.component?.className)
                assertTrue(launch.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false))
                assertEquals("saved", launch.getStringExtra(SessionService.EXTRA_SNAPSHOT_SLOT))
            }
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }
    }

    @Test fun notificationResumesTheLatestSlotAndOnlyItsDiscardOrANewSessionCancelsIt() {
        val manager = app.getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel(SessionService.CHANNEL_ID, "Session", NotificationManager.IMPORTANCE_LOW))
        val saved = SessionSnapshots.Saved("first", 1L, 2, "42", "Sonic Mania", 3L, null, auto = true)
        HibernationNotification.show(app, saved)
        HibernationNotification.cancelAll(app)
        assertTrue(manager.activeNotifications.isEmpty())
        HibernationNotification.show(app, saved.copy(id = "second"))
        assertTrue(SessionSnapshots.purge(app, "first"))
        val posted = manager.activeNotifications.single()
        assertEquals("second", posted.tag)
        val notification = posted.notification
        assertEquals("Sonic Mania suspended to storage", notification.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertFalse(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(SessionActivity::class.java.name, intent.component?.className)
        assertEquals(SessionService.MODE_STEAM, intent.getStringExtra(SessionService.EXTRA_MODE))
        assertTrue(intent.getBooleanExtra(SessionService.EXTRA_RESTORE_SNAPSHOT, false))
        assertEquals("second", intent.getStringExtra(SessionService.EXTRA_SNAPSHOT_SLOT))
        assertTrue(SessionSnapshots.purge(app, "second"))
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
