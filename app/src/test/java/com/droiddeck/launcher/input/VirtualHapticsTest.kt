package com.droiddeck.launcher.input

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class VirtualHapticsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun defaultsLeaveExistingFeelAlone() {
        ControllerPrefs.prefs(context).edit().clear().commit()
        assertFalse(ControllerPrefs.virtualHapticsEnabled(context))
        assertEquals(0, ControllerPrefs.rumbleLeftMin(context))
        assertEquals(0, ControllerPrefs.rumbleRightMin(context))
        assertEquals(255, ControllerPrefs.rumbleLeftMax(context))
        assertEquals(255, ControllerPrefs.rumbleRightMax(context))
        for (strength in 1..65535) assertEquals((strength * 255L / 65535L).toInt().coerceIn(1, 255), VirtualHaptics.mapRumble(strength, 0, 255))
    }

    @Test fun rumbleRangeLiftsAndMutes() {
        assertEquals(0, VirtualHaptics.mapRumble(0, 80, 255))
        assertEquals(80, VirtualHaptics.mapRumble(1, 80, 200))
        assertEquals(200, VirtualHaptics.mapRumble(65535, 80, 200))
        assertEquals(0, VirtualHaptics.mapRumble(65535, 80, 0))
    }

    @Test fun aClickControlsOverrideAppliesToItsClickOnly() {
        val stick = InputSurfaceElement(InputControl.LS, .1f, .1f, .2f, .2f).copy(hapticAmplitude = 100)
        assertTrue(VirtualHaptics.tuned(stick, click = true))
        assertFalse(VirtualHaptics.tuned(stick, click = false))
        assertEquals(100, VirtualHaptics.effectiveSpec(stick, click = true).amp)
        assertEquals(0, VirtualHaptics.effectiveSpec(stick, click = false).amp)
    }

    @Test fun perButtonValuesRoundTripWithTheLayout() {
        for (name in listOf("input-profiles", "input-surfaces"))
            context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val library = InputLibraries.read(context)
        val tuned = library.copy(layouts = library.layouts.map { layout ->
            layout.copy(elements = layout.elements.map { it.copy(hapticAmplitude = 90, hapticDurationMs = 12) })
        })
        assertEquals(tuned, InputLibraries.decode(InputLibraries.encode(tuned)))
    }
}
