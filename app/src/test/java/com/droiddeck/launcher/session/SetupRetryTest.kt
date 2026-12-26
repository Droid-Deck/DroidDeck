package com.droiddeck.launcher.session

import android.app.Application
import com.droiddeck.launcher.session.Onboarding.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = Application::class)
class SetupRetryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var now = 1_000L
    private var task: Pair<Long, Runnable>? = null
    private val started = ArrayList<Pair<Step, Long>>()
    private var gaveUp = 0
    private var held = false
    private val retry = SetupRetry({ now }, { delay, run -> task = now + delay to run }, { task = null }, { started += it to now }, { gaveUp++ }, { held })

    private fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val (at, run) = task?.takeIf { it.first <= end } ?: break
            task = null
            now = maxOf(now, at)
            run.run()
        }
        now = end
    }

    @Test fun waitsGrowWhileNothingMoves() {
        retry.failed(context, Step.STEAM)
        advance(5_000)
        assertEquals(1, started.size)
        repeat(3) { retry.running(Step.STEAM, false); retry.failed(context, Step.STEAM); advance(1_000) }
        assertEquals(1, started.size)
        assertTrue(retry.waiting())
    }

    @Test fun aFailedRetryIsCountedOnce() {
        retry.failed(context, Step.STEAM)
        advance(5_000)
        retry.running(Step.STEAM, false)
        retry.failed(context, Step.STEAM)
        advance(15_000)
        assertEquals(2, started.size)
        retry.running(Step.STEAM, false)
        retry.failed(context, Step.STEAM)
        advance(30_000)
        assertEquals(3, started.size)
    }

    @Test fun progressStartsTheWaitsOver() {
        repeat(4) { retry.failed(context, Step.RUNTIME); retry.running(Step.RUNTIME, true) }
        retry.failed(context, Step.RUNTIME)
        advance(5_000)
        assertEquals(1, started.size)
    }

    @Test fun aReturningNetworkStartsEveryWaitingStepAtOnce() {
        repeat(5) { retry.failed(context, Step.RUNTIME) }
        retry.failed(context, Step.PROTON)
        started.clear()
        retry.offline()
        retry.networkBack()
        advance(SetupRetry.NETWORK_SETTLE_MS)
        assertEquals(setOf(Step.RUNTIME, Step.PROTON), started.map { it.first }.toSet())
    }

    @Test fun aNetworkThatNeverLeftDoesNotSkipTheWait() {
        repeat(5) { retry.failed(context, Step.RUNTIME) }
        retry.networkBack()
        retry.networkBack()
        started.clear()
        advance(2_000)
        assertTrue(started.size <= 1)
    }

    @Test fun aStartThatWasTurnedDownIsAskedForAgain() {
        retry.failed(context, Step.PROTON)
        advance(60_000)
        assertTrue("${started.size}", started.size >= 3)
    }

    @Test fun itStopsAfterHalfAnHourWithoutProgress() {
        retry.failed(context, Step.STEAM)
        advance(2 * SetupRetry.GIVE_UP_MS)
        assertEquals(1, gaveUp)
        assertFalse(retry.waiting())
        assertEquals(null, task)
        assertTrue("${started.size}", started.size < 15)
    }

    @Test fun setupHeldBackWaitsAndGoesOnWhenThatEnds() {
        held = true
        retry.failed(context, Step.RUNTIME)
        advance(10 * 60_000L)
        assertTrue(started.isEmpty())
        assertTrue(retry.waiting())
        assertTrue(retry.heldBack())
        held = false
        retry.networkBack()
        assertFalse("awake before the next start", retry.heldBack())
        advance(SetupRetry.NETWORK_SETTLE_MS)
        assertEquals(1, started.size)
        assertEquals(0, gaveUp)
    }

    @Test fun batterySaverEndingAfterALongSleepStartsSetupAgain() {
        held = true
        retry.failed(context, Step.STEAM)
        advance(10_000L)
        now += 2 * SetupRetry.GIVE_UP_MS
        held = false
        advance(1L)
        assertEquals(0, gaveUp)
        assertEquals(1, started.size)
    }

    @Test fun setupHeldBackForHalfAnHourGivesUp() {
        held = true
        retry.failed(context, Step.RUNTIME)
        advance(SetupRetry.GIVE_UP_MS + 30_000)
        assertFalse(retry.waiting())
        assertEquals(1, gaveUp)
    }

    @Test fun aStepThatFailedForGoodIsNotStartedAgain() {
        retry.failed(context, Step.PROTON)
        retry.drop(Step.PROTON)
        advance(SetupRetry.GIVE_UP_MS)
        assertTrue(started.isEmpty())
        assertFalse(retry.waiting())
    }

    @Test fun aBriefSwitchToMobileDataDoesNotEndSetup() {
        held = true
        retry.failed(context, Step.RUNTIME)
        advance(2 * 60_000L)
        assertTrue(started.isEmpty())
        held = false
        advance(SetupRetry.HELD_CHECK_MS)
        assertEquals(1, started.size)
        assertEquals(0, gaveUp)
    }
}
