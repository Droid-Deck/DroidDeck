package com.droiddeck.launcher.gpu

import android.content.Context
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LsfgNpuTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun clear() {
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

    @Test fun clearTheHintWhenTheHostMovesOn() {
        val memory = LsfgNpu.State(LsfgNpu.FLOW_MEMORY)
        val ok = LsfgNpu.State(LsfgNpu.OK)
        assertEquals(memory, LsfgNpu.updated(memory, memory))
        assertEquals(LsfgNpu.State.NONE, LsfgNpu.updated(memory, null))
        assertEquals(LsfgNpu.State.NONE, LsfgNpu.updated(memory, LsfgNpu.State.NONE))
        assertEquals(ok, LsfgNpu.updated(memory, ok))
        assertEquals(ok, LsfgNpu.updated(ok, null))
    }

    @Test fun idleClearsBlockedRowsWhileBusyRetainsTheLastAnswer() {
        val blocked = LsfgNpu.State(LsfgNpu.DSP_UNSUITABLE)
        assertEquals(blocked, LsfgNpu.updated(blocked, null))
        assertEquals(LsfgNpu.State.NONE, LsfgNpu.updated(blocked, LsfgNpu.State.NONE))
    }

    @Test fun idleClearsTheCurrentFailureButKeepsItsHistory() {
        val failure = LsfgNpu.State(LsfgNpu.FLOW_MEMORY, "80% flow")
        LsfgNpu.record(context, failure)
        val last = requireNotNull(LsfgNpu.lastCheck(context))
        assertEquals(failure, last.state)
        assertEquals("status 32514 80% flow", LsfgNpu.report(context))

        LsfgNpu.record(context, LsfgNpu.State.NONE)
        assertEquals(last, LsfgNpu.lastCheck(context))
        assertEquals(LsfgNpu.report(LsfgNpu.State.NONE, last), LsfgNpu.report(context))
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
