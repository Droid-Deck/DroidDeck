package com.droiddeck.launcher.gpu

import android.content.Context
import com.droiddeck.launcher.wayland.WaylandCompositor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LsfgNpuTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun clear() {
        LsfgNpu.resetReport()
        context.getSharedPreferences("lsfg_npu", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun onlyTheEnginesOwnAnswerEnables() {
        assertTrue(LsfgNpu.State(LsfgNpu.OK).usable)
        assertFalse(LsfgNpu.State.NONE.usable)
        assertFalse(LsfgNpu.State(LsfgNpu.NO_DSP).usable)
        assertFalse(LsfgNpu.State(LsfgNpu.DLL_REFUSED).usable)
        assertFalse(LsfgNpu.State(99, "a state a later engine added").usable)
    }

    @Test fun suggestOnlyTheNextLowerFlow() {
        assertEquals(80, LsfgNpu.lowerFlow(100))
        assertEquals(60, LsfgNpu.lowerFlow(80))
        assertNull(LsfgNpu.lowerFlow(60))
    }

    @Test fun aFlowFailureDoesNotBlockTheSwitchOrCountAsSuccess() {
        val memory = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
        assertFalse(memory.usable)
        assertNull(LsfgNpu.blocked(context, memory))
        for (status in listOf(5, 0x7f04)) {
            assertEquals(context.getString(com.droiddeck.launcher.R.string.lsfg_npu_failed),
                LsfgNpu.blocked(context, LsfgNpu.State(status)))
        }
    }

    @Test fun busyKeepsTheRefusalUntilIdleOrANewAnswer() = runBlocking {
        val poll = LsfgNpu.Poll(80)
        val memory = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
        val ok = LsfgNpu.State(LsfgNpu.OK)
        poll.next(context) { memory }
        poll.next(context) { null }
        assertEquals(memory, poll.current)
        poll.next(context) { ok }
        poll.next(context) { null }
        assertEquals(ok, poll.current)
        poll.next(context) { memory }
        poll.next(context) {
            if (it == 80) LsfgNpu.State.NONE else {
                assertEquals(LsfgNpu.State.NONE, poll.current)
                assertTrue(LsfgNpu.report(context).startsWith("no current result; last check "))
                null
            }
        }
        assertEquals(LsfgNpu.State.NONE, poll.current)
        assertEquals(memory, LsfgNpu.lastCheck(context)?.state)
        assertTrue(LsfgNpu.report(context).startsWith("no current result; last check "))
    }

    @Test fun idleReusesCapabilityAndRetiresOnlyTheLiveWarning() = runBlocking {
        for (status in listOf(LsfgNpu.OK, LsfgNpu.DSP_UNSUITABLE, LsfgNpu.DLL_REFUSED)) {
            val poll = LsfgNpu.Poll(80)
            val capability = LsfgNpu.State(status)
            val memory = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
            var probes = 0
            var live = LsfgNpu.State.NONE
            suspend fun step() = poll.next(context) { flow ->
                if (flow == 80) live else {
                    assertEquals(-1, flow)
                    probes++
                    capability
                }
            }
            repeat(2) {
                step()
                assertEquals(capability, poll.current)
            }
            live = memory
            step()
            assertEquals(memory, poll.current)
            val last = requireNotNull(LsfgNpu.lastCheck(context))
            live = LsfgNpu.State.NONE
            repeat(2) { step() }
            assertEquals(capability, poll.current)
            assertEquals(1, probes)
            assertEquals(last, LsfgNpu.lastCheck(context))
            assertEquals(LsfgNpu.report(LsfgNpu.State.NONE, last), LsfgNpu.report(context))
        }
    }

    @Test fun aBusyFallbackRetriesOnIdleEvenAfterManyLivePolls() = runBlocking {
        val poll = LsfgNpu.Poll(60)
        val ready = LsfgNpu.State(LsfgNpu.OK)
        repeat(20) { poll.next(context) { null } }
        var probes = 0
        repeat(3) {
            poll.next(context) { flow ->
                if (flow == 60) LsfgNpu.State.NONE else if (++probes == 1) null else ready
            }
        }
        assertEquals(2, probes)
        assertEquals(ready, poll.current)
        assertFalse(poll.finished)
    }

    @Test fun exhaustingTheProbeBudgetDoesNotStopLivePolling() = runBlocking {
        val poll = LsfgNpu.Poll(80)
        var probes = 0
        repeat(20) {
            poll.next(context) { flow ->
                if (flow == 80) LsfgNpu.State.NONE else {
                    probes++
                    null
                }
            }
        }
        assertEquals(15, probes)
        assertFalse(poll.finished)
        val memory = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
        poll.next(context) { memory }
        assertEquals(memory, poll.current)
    }

    @Test fun aLateCapabilityResultCannotSurviveAProfileChange() = runBlocking {
        val poll = LsfgNpu.Poll(80)
        poll.next(context) { flow ->
            if (flow == 80) LsfgNpu.State.NONE else {
                LsfgNpu.resetReport()
                LsfgNpu.State(LsfgNpu.OK)
            }
        }
        assertEquals(LsfgNpu.State.NONE, poll.current)
        assertNull(LsfgNpu.lastCheck(context))
        poll.next(context) { error("Obsolete poll queried a new profile") }
    }

    @Test fun standaloneChecksStopOnAnAnswerOrAfterFifteenAttempts() = runBlocking {
        val busy = LsfgNpu.Poll(0)
        repeat(15) {
            assertFalse(busy.finished)
            busy.next(context) { null }
        }
        assertTrue(busy.finished)
        busy.next(context) { error("Exceeded the probe budget") }
        val ready = LsfgNpu.Poll(0)
        ready.next(context) { LsfgNpu.State(LsfgNpu.OK) }
        assertTrue(ready.finished)
        val absent = LsfgNpu.Poll(80)
        absent.next(context) { if (it == 80) LsfgNpu.State.NONE else LsfgNpu.State(LsfgNpu.NO_TRANSPORT) }
        assertTrue(absent.finished)
    }

    @Test fun switchingModelsRetiresTheLiveFailureAndRejectsLateProbes() = runBlocking {
        FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_31)
        val poll = LsfgNpu.Poll(80)
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        poll.next(context) { failure }
        val last = requireNotNull(LsfgNpu.lastCheck(context))
        FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_31)
        assertEquals(poll.generation, LsfgNpu.reportGeneration)
        poll.next(context) {
            FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_4)
            LsfgNpu.State(LsfgNpu.OK)
        }
        assertNull(LsfgNpu.check(context, 80))
        assertNull(LsfgNpu.check(context, 0))
        assertEquals(LsfgNpu.report(LsfgNpu.State.NONE, last), LsfgNpu.report(context))
        val gpuGeneration = LsfgNpu.reportGeneration
        FrameGen.setLsfgModel(context, FrameGen.LSFG_MODEL_31)
        assertFalse(LsfgNpu.record(context, failure, poll.generation))
        assertFalse(LsfgNpu.record(context, failure, gpuGeneration))
        assertEquals(last, LsfgNpu.lastCheck(context))
        val fresh = LsfgNpu.Poll(80)
        fresh.next(context) { null }
        assertEquals(LsfgNpu.State.NONE, fresh.current)
        fresh.next(context) { LsfgNpu.State(LsfgNpu.OK) }
        assertTrue(fresh.current.usable)
    }

    @Test fun changingFlowKeepsOnlyTheOriginalLastCheckWhileTheNewPipelineIsBusy() {
        FrameGen.setLsfgFlowPercent(context, 80)
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        val previous = LsfgNpu.reportGeneration
        assertTrue(LsfgNpu.record(context, failure, previous))
        val last = requireNotNull(LsfgNpu.lastCheck(context))

        FrameGen.setLsfgFlowPercent(context, 80)
        assertEquals(previous, LsfgNpu.reportGeneration)
        assertEquals("status 32514 80% flow", LsfgNpu.report(context))

        FrameGen.setLsfgFlowPercent(context, 60)
        assertNull(LsfgNpu.check(context, liveFlow = 80))
        assertEquals(LsfgNpu.report(LsfgNpu.State.NONE, last), LsfgNpu.report(context))
        assertFalse(LsfgNpu.record(context, failure, previous))
        assertEquals(last, LsfgNpu.lastCheck(context))

        val newFailure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "60% flow")
        assertTrue(LsfgNpu.record(context, newFailure, LsfgNpu.reportGeneration))
        assertEquals("status 32514 60% flow", LsfgNpu.report(context))
    }

    @Test fun returningToTheSameFlowRejectsAnEarlierPollEvenWithoutACachedResult() {
        FrameGen.setLsfgFlowPercent(context, 80)
        val previous = LsfgNpu.reportGeneration
        FrameGen.setLsfgFlowPercent(context, 60)
        FrameGen.setLsfgFlowPercent(context, 80)
        val late = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        assertFalse(LsfgNpu.record(context, late, previous))
        assertEquals("not checked", LsfgNpu.report(context))
    }

    @Test fun idleClearsBlockedRowsWhileBusyRetainsTheLastAnswer() = runBlocking {
        val poll = LsfgNpu.Poll(80)
        val blocked = LsfgNpu.State(LsfgNpu.DSP_UNSUITABLE)
        poll.next(context) { blocked }
        poll.next(context) { null }
        assertEquals(blocked, poll.current)
        poll.next(context) { if (it == 80) LsfgNpu.State.NONE else null }
        assertEquals(LsfgNpu.State.NONE, poll.current)
    }

    @Test fun idleClearsTheCurrentFailureButKeepsItsHistory() {
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        LsfgNpu.record(context, failure, LsfgNpu.reportGeneration)
        val last = requireNotNull(LsfgNpu.lastCheck(context))
        assertEquals(failure, last.state)
        assertEquals("status 32514 80% flow", LsfgNpu.report(context))

        LsfgNpu.record(context, LsfgNpu.State.NONE, LsfgNpu.reportGeneration)
        assertEquals(last, LsfgNpu.lastCheck(context))
        assertEquals(LsfgNpu.report(LsfgNpu.State.NONE, last), LsfgNpu.report(context))
    }

    @Implements(WaylandCompositor::class, isInAndroidSdk = false, callThroughByDefault = false)
    class ShadowCompositor {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
        }
    }

    @Implements(LsfgNative::class, isInAndroidSdk = false)
    class ShadowLsfg {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun nativeNpuGameChanged() = Unit
        }
    }

    @Config(shadows = [ShadowCompositor::class, ShadowLsfg::class])
    @Test fun switchingGamesKeepsTheRefusalOnlyAsATimestampedLastCheck() {
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        val previous = LsfgNpu.reportGeneration
        assertTrue(LsfgNpu.record(context, failure, previous))
        val last = requireNotNull(LsfgNpu.lastCheck(context))
        val mode = FrameGen.Mode(FrameGen.ENGINE_LSFG, npu = true)
        val prepared = FrameGen.PreparedApply(mode, LsfgNative.STATUS_OK, "/cache")
        assertNull(FrameGen.applyPrepared(context, prepared, 90f, profileChanged = false))
        assertEquals("status 32514 80% flow", LsfgNpu.report(context))

        assertNull(FrameGen.applyPrepared(context, prepared, 90f, profileChanged = true))
        assertFalse(LsfgNpu.record(context, failure, previous))
        assertEquals(last, LsfgNpu.lastCheck(context))
        assertEquals(LsfgNpu.report(LsfgNpu.State.NONE, last), LsfgNpu.report(context))

        assertTrue(LsfgNpu.record(context, failure, LsfgNpu.reportGeneration))
        assertEquals("status 32514 80% flow", LsfgNpu.report(context))

        val off = FrameGen.PreparedApply(FrameGen.Mode.OFF)
        assertNull(FrameGen.applyPrepared(context, off, 90f, profileChanged = true))
        assertTrue(LsfgNpu.report(context).startsWith("no current result; last check "))
    }

    @Test fun lateChecksCannotOverwriteTheNewGamesResultOrHistory() {
        val previous = LsfgNpu.reportGeneration
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        LsfgNpu.resetReport()
        assertFalse(LsfgNpu.record(context, failure, previous))
        assertEquals("not checked", LsfgNpu.report(context))

        val ready = LsfgNpu.State(LsfgNpu.OK, "Ready")
        assertTrue(LsfgNpu.record(context, ready, LsfgNpu.reportGeneration))
        val last = requireNotNull(LsfgNpu.lastCheck(context))
        assertFalse(LsfgNpu.record(context, failure, previous))
        assertFalse(LsfgNpu.record(context, LsfgNpu.State.NONE, previous))
        assertEquals(last, LsfgNpu.lastCheck(context))
        assertEquals("status 0 Ready", LsfgNpu.report(context))
    }

    @Test fun neverCheckedSaysSo() {
        assertNull(LsfgNpu.lastCheck(context))
        assertEquals("not checked", LsfgNpu.report(LsfgNpu.State.NONE, null))
    }

    @Test fun theLastAnswerOutlivesTheProcess() {
        val failed = LsfgNpu.State(LsfgNpu.NO_DSP_LIBRARY, "The DSP library was not found or could not be loaded (0x80000406).")
        LsfgNpu.remember(context, LsfgNpu.Check(failed, 1_765_800_000_000L))
        val last = LsfgNpu.lastCheck(context)
        assertEquals(LsfgNpu.Check(failed, 1_765_800_000_000L), last)
        val report = LsfgNpu.report(LsfgNpu.State.NONE, last)
        assertTrue(report, report.startsWith("no current result; last check "))
        assertTrue(report, report.endsWith(": status 3 The DSP library was not found or could not be loaded (0x80000406)."))
    }

    @Test fun thisRunsAnswerWinsOverAnOlderOne() {
        val old = LsfgNpu.Check(LsfgNpu.State(LsfgNpu.NO_DSP, "No compute DSP answered (0xe)."), 1L)
        val now = LsfgNpu.State(LsfgNpu.OK, "Ready: HVX 0x600, 8 MB of VTCM.")
        assertEquals("status 0 Ready: HVX 0x600, 8 MB of VTCM.", LsfgNpu.report(now, old))
    }

    @Test fun anEmptyDetailLeavesOnlyTheStatus() {
        LsfgNpu.remember(context, LsfgNpu.Check(LsfgNpu.State(LsfgNpu.NO_TRANSPORT), 0L))
        assertEquals(LsfgNpu.State(LsfgNpu.NO_TRANSPORT), LsfgNpu.lastCheck(context)?.state)
        assertTrue(LsfgNpu.report(LsfgNpu.State.NONE, LsfgNpu.lastCheck(context)).endsWith(": status 1"))
    }
}
