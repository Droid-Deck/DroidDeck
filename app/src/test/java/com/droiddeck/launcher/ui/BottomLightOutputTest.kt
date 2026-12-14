package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomLightOutputTest {
    @Test fun workaroundIsOnlyForThorsBuiltInDisplays() {
        assertTrue(BottomLightOutput.usePanelDimmer(" AYN Thor ", builtIn = true))
        assertFalse(BottomLightOutput.usePanelDimmer("AYN Thor", builtIn = false))
        assertFalse(BottomLightOutput.usePanelDimmer("Retroid Pocket Duo", builtIn = true))
    }

    @Test fun thorDimsOnlyPresentationContentAndWakesWithoutABrightnessOverride() {
        for ((level, off, opacity) in listOf(
            Triple(-1f, false, 0f),
            Triple(1f, false, 0f),
            Triple(0.4f, false, 0.6f),
            Triple(0.05f, false, 0.95f),
            Triple(0f, true, 1f),
            Triple(-1f, false, 0f),
        )) {
            val output = BottomLightOutput.resolve(panelDimmer = true, level = level, off = off)
            assertNull(output.windowBrightness)
            assertEquals(opacity, output.overlayOpacity, 0.001f)
        }
    }

    @Test fun otherDisplaysKeepWindowBrightnessAndOffOverlay() {
        assertEquals(BottomLightOutput(-1f, 0f), BottomLightOutput.resolve(false, -1f, false))
        assertEquals(BottomLightOutput(0.4f, 0f), BottomLightOutput.resolve(false, 0.4f, false))
        assertEquals(BottomLightOutput(0f, 1f), BottomLightOutput.resolve(false, 0f, true))
    }
}
