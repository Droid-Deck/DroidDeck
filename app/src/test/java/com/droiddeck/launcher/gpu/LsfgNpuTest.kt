package com.droiddeck.launcher.gpu

import android.content.Context
import com.droiddeck.launcher.wayland.WaylandCompositor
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

    @Test fun busyKeepsTheRefusalUntilIdleOrANewAnswer() {
        val memory = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
        val ok = LsfgNpu.State(LsfgNpu.OK)
        assertEquals(memory, LsfgNpu.updated(memory, memory))
        assertEquals(memory, LsfgNpu.updated(memory, null))
        assertEquals(LsfgNpu.State.NONE, LsfgNpu.updated(memory, LsfgNpu.State.NONE))
        assertEquals(ok, LsfgNpu.updated(memory, ok))
        assertEquals(ok, LsfgNpu.updated(ok, null))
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
        assertNull(LsfgNpu.check(context, liveFlow = 80, probeIfIdle = false))
        assertEquals(LsfgNpu.State.NONE, LsfgNpu.updated(LsfgNpu.State.NONE, null))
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

    @Test fun idleClearsBlockedRowsWhileBusyRetainsTheLastAnswer() {
        val blocked = LsfgNpu.State(LsfgNpu.DSP_UNSUITABLE)
        assertEquals(blocked, LsfgNpu.updated(blocked, null))
        assertEquals(LsfgNpu.State.NONE, LsfgNpu.updated(blocked, LsfgNpu.State.NONE))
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
