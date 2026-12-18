package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LayerStepTest {
    @Test fun theTabsRunFromOverviewToGames() {
        assertEquals(listOf(COMP_OVERVIEW_TAB, GPU_TAB, PROTON_TAB, COMP_GAMES_TAB), PAGE_TABS)
    }

    @Test fun rbStepsRightAndWraps() {
        assertEquals(GPU_TAB, layerStep(COMP_OVERVIEW_TAB, 1))
        assertEquals(COMP_OVERVIEW_TAB, layerStep(COMP_GAMES_TAB, 1))
    }

    @Test fun lbStepsLeftAndWraps() {
        assertEquals(COMP_GAMES_TAB, layerStep(COMP_OVERVIEW_TAB, -1))
        assertEquals(GPU_TAB, layerStep(PROTON_TAB, -1))
    }

    @Test fun anOpenComponentStepsFromTheProtonTab() {
        assertEquals(PROTON_TAB, pageTab("dxvk"))
        assertEquals(COMP_GAMES_TAB, layerStep("vkd3d", 1))
        assertEquals(GPU_TAB, layerStep("fex", -1))
        assertEquals(PROTON_TAB, pageTab(FEX_TAB))
    }

    @Test fun anUnknownTabStartsFromOverview() {
        assertEquals(GPU_TAB, layerStep("tab-from-an-older-build", 1))
    }
}
