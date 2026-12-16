package com.droiddeck.launcher.wayland

import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Test

class CompositorHostTest {
    @Test fun aPendingRefreshVotePreservesExplicitLimitsAndBlackFrameInsertion() {
        assertEquals(185f, SessionPrefs.layerFrameRate(0, 185f, false), 0f)
        assertEquals(30f, SessionPrefs.layerFrameRate(30, 185f, false), 0f)
        assertEquals(185f, SessionPrefs.layerFrameRate(30, 185f, true), 0f)
        assertEquals(60f, SessionPrefs.layerFrameRate(0, 60f, false), 0f)
    }
}
