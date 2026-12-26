package com.droiddeck.launcher.session

import android.content.ComponentCallbacks2
import android.os.Looper
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class SessionSleepRequestTest {
    private lateinit var service: SessionService
    private val work = ArrayDeque<Runnable>()
    private val executor = object : AbstractExecutorService() {
        override fun execute(command: Runnable) { work.addLast(command) }
        override fun shutdown() {}
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = false
    }

    @Before fun setUp() {
        service = Robolectric.buildService(SessionService::class.java).get()
        SessionState.running = true
        SessionState.stopRequested = false
        SessionState.suspended = false
        SessionState.suspending = false
        SessionState.resuming = false
        SessionState.resumeFailed = false
        SessionState.savingSnapshot = false
        SessionState.automaticSnapshot = false
        SessionState.firstFrameSeen = false
        SessionState.snapshotsOn = false
        SessionState.snapshotFailure = null
        SessionState.mode = SessionService.MODE_RUN
        ReflectionHelpers.setField(service, "suspendPolicy", SessionPrefs.SUSPEND_NEVER)
        ReflectionHelpers.setField(service, "suspendController", SessionSuspendController(
            sessionRoot = { -1 }, helperRoots = { emptyList() },
            suspendAudio = {}, resumeAudio = {}, executor = executor,
        ))
    }

    @After fun tearDown() {
        ReflectionHelpers.getField<ExecutorService>(service, "downloadMonitorExecutor").shutdown()
        SessionPaths.take()
        SessionState.firstFrameSeen = false
        SessionState.stopRequested = false
        SessionState.suspending = false
        SessionState.resuming = false
        SessionState.savingSnapshot = false
        SessionState.automaticSnapshot = false
        SessionState.snapshotsOn = false
        SessionState.resumeFailed = false
        SessionState.snapshotFailure = null
        SessionState.running = false
        SessionState.suspended = false
        SessionState.mode = SessionService.MODE_STEAM
        shadowOf(Looper.getMainLooper()).idle()
        work.clear()
    }

    private fun startHiddenSave() {
        ReflectionHelpers.setField(service, "activityVisible", false)
        SessionState.suspended = true
        SessionState.snapshotsOn = true
        service.saveSnapshot(automatic = true)
        finishHiddenSave()
    }

    private fun finishHiddenSave() {
        assertTrue(SessionState.savingSnapshot)
        work.removeFirst().run()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (SessionState.savingSnapshot) {
            check(System.nanoTime() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
    }

    private fun armHibernation(delaySeconds: Int = 60) {
        SessionPaths.beginOrCurrent(service)
        check(SessionPaths.file(SessionSnapshots.NO_RELAY)!!.createNewFile())
        SessionPrefs.setSuspendPolicy(service, SessionService.MODE_STEAM, SessionPrefs.SUSPEND_MANUAL)
        SessionState.firstFrameSeen = true
        SessionState.mode = SessionService.MODE_STEAM
        SessionState.suspended = true
        SessionState.snapshotsOn = true
        ReflectionHelpers.setField(service, "activityVisible", false)
        ReflectionHelpers.setField(service, "nativeSleepReady", true)
        changeDelay(delaySeconds)
        assertNotNull(ReflectionHelpers.getField<Runnable?>(service, "adaptiveTimer"))
    }

    private fun changeDelay(seconds: Int) {
        SessionPrefs.setAdaptiveSuspendDelaySeconds(service, seconds)
        val intent = shadowOf(service.application).nextStartedService
        assertEquals("com.droiddeck.launcher.SUSPEND_POLICY_CHANGED", intent.action)
        service.onStartCommand(intent, 0, 1)
    }

    private fun completeRefusal() {
        finishHiddenSave()
        work.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(service.autoSaveBlockedThisSession)
        assertTrue(SessionState.suspended)
        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        shadowOf(Looper.getMainLooper()).idleFor(90, TimeUnit.SECONDS)
        assertTrue(work.isEmpty())
    }

    @Test fun switchingOffCancelsAnArmedTimerImmediately() {
        armHibernation()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(30, TimeUnit.SECONDS)
        changeDelay(0)
        assertNull(ReflectionHelpers.getField<Runnable?>(service, "adaptiveTimer"))
        clock.idleFor(90, TimeUnit.SECONDS)
        assertTrue(work.isEmpty())
        assertFalse(SessionState.savingSnapshot)
    }

    @Test fun changingTheDelayStartsANewCountdown() {
        armHibernation(600)
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(30, TimeUnit.SECONDS)
        changeDelay(60)
        clock.idleFor(59, TimeUnit.SECONDS)
        assertTrue(work.isEmpty())
        clock.idleFor(1, TimeUnit.SECONDS)
        completeRefusal()
    }

    @Test fun screenOffCancelsAndPollingDoesNotPostponeTheNewDeadline() {
        armHibernation()
        val clock = shadowOf(Looper.getMainLooper())
        clock.idleFor(30, TimeUnit.SECONDS)
        ReflectionHelpers.setField(service, "screenOn", false)
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        clock.idleFor(90, TimeUnit.SECONDS)
        assertTrue(work.isEmpty())
        ReflectionHelpers.setField(service, "screenOn", true)
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        clock.idleFor(59, TimeUnit.SECONDS)
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        assertTrue(work.isEmpty())
        clock.idleFor(1, TimeUnit.SECONDS)
        completeRefusal()
    }

    @Test fun criticalPressureStartsOneSaveBeforeTheTimer() {
        armHibernation()
        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue(work.isEmpty())
        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        assertEquals(1, work.size)
        completeRefusal()
    }

    @Test fun theSaveLockCoversTheRefreezeAndItsMainThreadCompletion() {
        SessionPaths.beginOrCurrent(service)
        check(SessionPaths.file(SessionSnapshots.NO_RELAY)!!.createNewFile())
        startHiddenSave()
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        assertTrue(SessionState.suspending)
        work.removeFirst().run()
        assertTrue(lock.isHeld)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(SessionState.suspending)
        assertFalse(lock.isHeld)
        assertTrue(SessionState.suspended)
    }

    @Test fun headlessGuestLossIsReportedWithoutSubmittingAnotherFreeze() {
        val controller = ReflectionHelpers.getField<SessionSuspendController>(service, "suspendController")
        ReflectionHelpers.setField(controller, "guestLost", true)
        val failures = SessionState.resumeFailures
        startHiddenSave()
        assertTrue(controller.guestLost)
        assertTrue(SessionState.resumeFailed)
        assertEquals(failures + 1, SessionState.resumeFailures)
        assertTrue(service.autoSaveBlockedThisSession)
        assertTrue(work.isEmpty())
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test fun cancelledFreezePreservesAndRetriesANewerSteamRequest() {
        ReflectionHelpers.setField(service, "steamSleepToken", "old-request")
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        assertEquals(1, work.size)
        ReflectionHelpers.setField(service, "freezeCancelled", true)
        ReflectionHelpers.setField(service, "steamSleepToken", "new-request")
        work.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("new-request", ReflectionHelpers.getField<String>(service, "steamSleepToken"))
        assertEquals(1, work.size)
        assertFalse(ReflectionHelpers.getField(service, "suspendAttemptFailed"))
    }

    @Test fun cancelledFreezeCompletesItsOwnRequestWithoutRetryingIt() {
        ReflectionHelpers.setField(service, "steamSleepToken", "old-request")
        ReflectionHelpers.callInstanceMethod<Void>(service, "updateSuspendPolicy")
        ReflectionHelpers.setField(service, "freezeCancelled", true)
        work.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, ReflectionHelpers.getField<String?>(service, "steamSleepToken"))
        assertEquals(0, work.size)
        assertFalse(ReflectionHelpers.getField(service, "suspendAttemptFailed"))
    }
}
