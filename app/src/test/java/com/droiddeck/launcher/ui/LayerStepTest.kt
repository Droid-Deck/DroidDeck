package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LayerStepTest {
    @Test fun theStackRunsFromTheGpuDriversDownThroughTheProton() {
        assertEquals(listOf(GPU_TAB, FEX_TAB, PROTON_TAB, "dxvk", "vkd3d"), LAYERS)
    }

    @Test fun rbStepsDownAndWraps() {
        assertEquals("dxvk", layerStep(PROTON_TAB, 1))
        assertEquals(FEX_TAB, layerStep(GPU_TAB, 1))
        assertEquals(PROTON_TAB, layerStep(FEX_TAB, 1))
        assertEquals("vkd3d", layerStep("dxvk", 1))
        assertEquals(GPU_TAB, layerStep("vkd3d", 1))
    }

    @Test fun lbStepsUpAndWraps() {
        assertEquals("vkd3d", layerStep(GPU_TAB, -1))
        assertEquals(FEX_TAB, layerStep(PROTON_TAB, -1))
        assertEquals(GPU_TAB, layerStep(FEX_TAB, -1))
    }

    @Test fun anUnknownLayerStartsFromTheTop() {
        assertEquals(FEX_TAB, layerStep("tab-from-an-older-build", 1))
        assertEquals(FEX_TAB, layerStep("fex", 1))
    }
}
