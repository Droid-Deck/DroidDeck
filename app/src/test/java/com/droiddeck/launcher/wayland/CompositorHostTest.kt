package com.droiddeck.launcher.wayland

import org.junit.Assert.assertEquals
import org.junit.Test

class CompositorHostTest {
    @Test fun aPendingRefreshVotePreservesExplicitLimitsAndBlackFrameInsertion() {
        assertEquals(185f, CompositorHost.layerFrameRate(185f, 0, false), 0f)
        assertEquals(30f, CompositorHost.layerFrameRate(185f, 30, false), 0f)
        assertEquals(185f, CompositorHost.layerFrameRate(185f, 30, true), 0f)
        assertEquals(60f, CompositorHost.layerFrameRate(60f, 0, false), 0f)
    }
}
