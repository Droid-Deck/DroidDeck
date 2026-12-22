package com.droiddeck.launcher

import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.gpu.SteamVr.Status
import com.droiddeck.launcher.gpu.SteamVr.XrStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrSteamVrWatchTest {
    @Test fun inFlightQuestStartPublishesTheNewestIntentAndKeepsCleanupOnRefusal() {
        val launch = QuestSteamVrLaunch()
        var latest = 100L
        val calls = mutableListOf<Long>()
        val result = launch.publish({ latest }) { requested ->
            calls += requested
            latest = 300L
            if (requested == 100L) XrStart.STARTED else XrStart.BUSY
        }
        assertEquals(listOf(100L, 300L), calls)
        assertEquals(XrStart.BUSY, result)
        assertFalse(launch.shouldWatch(result))
        assertTrue(launch.needsCleanup)
    }

    @Test fun repeatStartTransportFailureKeepsWatchingTheEstablishedOwner() {
        for (failure in listOf(XrStart.FAILED, XrStart.REJECTED)) {
            val first = QuestSteamVrLaunch()
            assertFalse(first.shouldWatch(first.publish({ 100L }) { failure }))
            val launch = QuestSteamVrLaunch()
            assertTrue(launch.shouldWatch(launch.publish({ 100L }) { XrStart.STARTED }))
            assertTrue(launch.shouldWatch(launch.publish({ 200L }) { failure }))
            assertEquals(200L, launch.attemptedNs)
            assertTrue(launch.needsCleanup)
            val watch = XrSteamVrWatch(1_000)
            assertFalse(watch.stopped(2_000, Status.UNAVAILABLE, false))
            assertFalse(watch.stopped(3_000, Status.RUNNING, false))
            assertTrue(watch.stopped(8_000, Status.READY, false))
        }
    }

    @Test fun onlyAnUnpausedRunningReportAcknowledgesTheAcceptedLaunch() {
        val launch = QuestSteamVrLaunch()
        launch.publish({ 100L }) { XrStart.STARTED }
        launch.publish({ 200L }) { XrStart.REJECTED }
        assertEquals(null, launch.runningRequest(Status.READY, paused = false))
        assertEquals(null, launch.runningRequest(Status.RUNNING, paused = true))
        assertEquals(100L, launch.runningRequest(Status.RUNNING, paused = false))
        assertEquals(null, launch.takeUnconfirmed())
        launch.publish({ 300L }) { XrStart.STARTED }
        assertEquals(null, launch.runningRequest(Status.UNAVAILABLE, paused = false))
        assertEquals(300L, launch.takeUnconfirmed())
        assertEquals(null, launch.takeUnconfirmed())
    }

    @Test fun repeatedGuestLockTimeoutsHaveAnOverallDeadlineAndAnAttemptLimit() {
        var now = 0L
        var calls = 0
        val result = SteamVr.awaitXrStart({ now }) {
            calls++
            now += 20_000L
            XrStart.LOCK_TIMEOUT
        }
        assertEquals(XrStart.LOCK_TIMEOUT, result)
        assertEquals(3, calls)
        val launch = QuestSteamVrLaunch()
        calls = 0
        val fast = launch.publish({ 100L }) { calls++; XrStart.LOCK_TIMEOUT }
        assertEquals(XrStart.LOCK_TIMEOUT, fast)
        assertEquals(4, calls)
        assertFalse(launch.needsCleanup)
        assertFalse(launch.shouldWatch(fast))
        launch.publish({ 200L }) { XrStart.STARTED }
        assertTrue(launch.shouldWatch(launch.publish({ 300L }) { XrStart.LOCK_TIMEOUT }))
        assertTrue(launch.needsCleanup)
    }

    @Test fun lockContentionRetainsTheQuestRequestUntilAdmissionOrCancellation() {
        for (result in XrStart.entries.filterNot { it == XrStart.LOCK_TIMEOUT }) {
            var calls = 0
            val launch = QuestSteamVrLaunch()
            assertEquals(result, launch.publish({ 100L }) { requested ->
                assertEquals(100L, requested)
                if (++calls <= 3) XrStart.LOCK_TIMEOUT else result
            })
            assertEquals(4, calls)
            assertEquals(result.needsCleanup, launch.needsCleanup)
        }
    }

    @Test fun androidXrReplaysOnlyANewerLaunchAfterConfirmedOwnerCleanup() {
        assertFalse(XrSteamVrWatch.restartAfterStop(100, 100, confirmed = true, sessionAlive = true))
        assertFalse(XrSteamVrWatch.restartAfterStop(100, 300, confirmed = false, sessionAlive = true))
        assertFalse(XrSteamVrWatch.restartAfterStop(100, 300, confirmed = true, sessionAlive = false))
        assertTrue(XrSteamVrWatch.restartAfterStop(100, 300, confirmed = true, sessionAlive = true))
    }

    @Test
    fun steamVrThatNeverStartsFailsAfterTheStartupWindow() {
        val watch = XrSteamVrWatch(0)
        assertFalse(watch.stopped(29_999, Status.READY, paused = false))
        assertTrue(watch.stopped(30_000, Status.READY, paused = false))
    }

    @Test
    fun steamVrThatStopsFailsAfterTheRunningGrace() {
        val watch = XrSteamVrWatch(0)
        assertFalse(watch.stopped(10_000, Status.RUNNING, paused = false))
        assertFalse(watch.stopped(14_999, Status.UNAVAILABLE, paused = false))
        assertFalse(watch.stopped(20_000, Status.UNAVAILABLE, paused = false))
        assertTrue(watch.stopped(20_001, Status.READY, paused = false))
    }

    @Test
    fun briefPauseDuringLaunchDoesNotShortenTheStartupWindow() {
        val watch = XrSteamVrWatch(0)
        assertFalse(watch.stopped(1_000, Status.UNAVAILABLE, paused = true))
        assertFalse(watch.stopped(2_000, Status.READY, paused = false))
        assertFalse(watch.stopped(29_999, Status.READY, paused = false))
        assertTrue(watch.stopped(30_000, Status.READY, paused = false))
    }

    @Test
    fun aFrozenGuestNeverCountsAsStopped() {
        val watch = XrSteamVrWatch(0)
        assertFalse(watch.stopped(10_000, Status.RUNNING, paused = false))
        for (now in 11_000L..600_000L step 10_000) assertFalse(watch.stopped(now, Status.UNAVAILABLE, paused = true))
    }

    @Test
    fun aResumedGuestGetsTheFullGraceFromItsFirstAnswerAfterTheFreeze() {
        val watch = XrSteamVrWatch(0)
        watch.stopped(10_000, Status.RUNNING, paused = false)
        watch.stopped(300_000, Status.UNAVAILABLE, paused = true)
        assertFalse(watch.stopped(310_000, Status.UNAVAILABLE, paused = false))
        assertFalse(watch.stopped(324_999, Status.UNAVAILABLE, paused = false))
        assertFalse(watch.stopped(325_000, Status.READY, paused = false))
        assertFalse(watch.stopped(339_999, Status.READY, paused = false))
        assertTrue(watch.stopped(340_000, Status.READY, paused = false))
    }

    @Test
    fun steamVrAnsweringAfterAResumeKeepsTheSessionOpen() {
        val watch = XrSteamVrWatch(0)
        watch.stopped(10_000, Status.RUNNING, paused = false)
        watch.stopped(300_000, Status.UNAVAILABLE, paused = true)
        assertFalse(watch.stopped(312_000, Status.RUNNING, paused = false))
        assertFalse(watch.stopped(316_999, Status.UNAVAILABLE, paused = false))
        assertFalse(watch.stopped(322_000, Status.UNAVAILABLE, paused = false))
        assertFalse(watch.stopped(323_000, Status.RUNNING, paused = false))
        assertTrue(watch.stopped(328_000, Status.READY, paused = false))
    }
}
