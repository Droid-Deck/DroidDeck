package com.droiddeck.launcher

import com.droiddeck.launcher.gpu.SteamVr.Status
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrSteamVrWatchTest {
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
        assertTrue(watch.stopped(15_000, Status.UNAVAILABLE, paused = false))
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
        assertTrue(watch.stopped(325_000, Status.UNAVAILABLE, paused = false))
    }

    @Test
    fun steamVrAnsweringAfterAResumeKeepsTheSessionOpen() {
        val watch = XrSteamVrWatch(0)
        watch.stopped(10_000, Status.RUNNING, paused = false)
        watch.stopped(300_000, Status.UNAVAILABLE, paused = true)
        assertFalse(watch.stopped(312_000, Status.RUNNING, paused = false))
        assertFalse(watch.stopped(316_999, Status.UNAVAILABLE, paused = false))
        assertTrue(watch.stopped(317_000, Status.UNAVAILABLE, paused = false))
    }
}
