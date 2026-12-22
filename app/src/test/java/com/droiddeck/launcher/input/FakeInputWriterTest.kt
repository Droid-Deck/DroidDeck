package com.droiddeck.launcher.input

import com.droiddeck.launcher.input.FakeInputWriter.ReportSignal
import org.junit.Assert.assertEquals
import org.junit.Test

class FakeInputWriterTest {
    @Test fun onlyDeckOrAnUnspecifiedPadNeedsAnExtraWakeOnButtonChanges() {
        assertEquals(true, ReportSignal.deck(0))
        assertEquals(true, ReportSignal.deck(Int.MIN_VALUE or FakeInputWriter.PAD_TYPE_DECK))
        for (type in FakeInputWriter.PAD_TYPE_STEAM..FakeInputWriter.PAD_TYPE_MOUSE) {
            assertEquals(false, ReportSignal.deck(Int.MIN_VALUE or type))
        }
    }

    @Test fun changesWakeReadersEvenIfSamplingStartsAndStopsBetweenTwoReads() {
        val before = ReportSignal.next(1, false)
        val streaming = ReportSignal.next(before, true)
        assertEquals(-2, streaming)
        assertEquals(streaming, ReportSignal.next(streaming, true))
        assertEquals(3, ReportSignal.next(streaming, false))
    }

    @Test fun aWrappedSignalSkipsTheUnsupportedValue() {
        assertEquals(1, ReportSignal.next(Int.MAX_VALUE, false))
        assertEquals(1, ReportSignal.next(-Int.MAX_VALUE, false))
        assertEquals(0, ReportSignal.next(0, false))
        assertEquals(0, ReportSignal.next(0, true))
    }
}
