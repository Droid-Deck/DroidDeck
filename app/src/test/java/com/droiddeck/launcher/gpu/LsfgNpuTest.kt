package com.droiddeck.launcher.gpu

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LsfgNpuTest {
    @Test fun onlyTheEnginesOwnAnswerEnables() {
        assertTrue(LsfgNpu.State(LsfgNpu.OK).usable)
        assertFalse(LsfgNpu.State.NONE.usable)
        assertFalse(LsfgNpu.State(LsfgNpu.NO_DSP).usable)
        assertFalse(LsfgNpu.State(LsfgNpu.DLL_REFUSED).usable)
        assertFalse(LsfgNpu.State(99, "a state a later engine added").usable)
    }
}
