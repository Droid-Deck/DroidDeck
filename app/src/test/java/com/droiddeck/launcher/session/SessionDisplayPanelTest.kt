package com.droiddeck.launcher.session

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplay
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], manifest = Config.NONE)
class SessionDisplayPanelTest {
    private fun panel(width: Int, height: Int): Display {
        val display = ShadowDisplay.getDefaultDisplay()
        ShadowDisplayManager.setSupportedModes(
            display.displayId,
            ShadowDisplayManager.ModeBuilder.modeBuilder(0)
                .setWidth(width).setHeight(height).setRefreshRate(120f).build(),
        )
        shadowOf(display).setRealWidth(width)
        shadowOf(display).setRealHeight(height)
        return display
    }

    private fun override(display: Display, width: Int, height: Int) {
        shadowOf(display).setRealWidth(width)
        shadowOf(display).setRealHeight(height)
    }

    @Test fun matchScreenFollowsTheNativePanelWithoutADisplaySizeOverride() {
        val display = panel(2640, 1080)

        assertEquals(2640 to 1080, SessionDisplay.panelSize(display))
        assertEquals(1080 to 2640, SessionDisplay.panelSize(display, portrait = true))
        assertEquals(2640 to 1080, SessionDisplay.panelSize(RuntimeEnvironment.getApplication()))
    }

    @Test fun matchScreenFollowsADisplaySizeOverrideInsteadOfThePhysicalMode() {
        val display = panel(2640, 1080)
        override(display, 1920, 1080)

        assertEquals(1920 to 1080, SessionDisplay.panelSize(display))
        assertEquals(1080 to 1920, SessionDisplay.panelSize(display, portrait = true))
        assertEquals(1920 to 1080, SessionDisplay.panelSize(RuntimeEnvironment.getApplication()))
    }

    @Test fun orientedPanelFollowsTheOverriddenSizeAndRotation() {
        val display = panel(1080, 2640)
        override(display, 1080, 1920)

        assertEquals(1080 to 1920, SessionDisplay.orientedPanelSize(display))

        override(display, 1920, 1080)

        assertEquals(1920 to 1080, SessionDisplay.orientedPanelSize(display))
    }

    @Test fun anUnreportedDisplaySizeFallsBackToThePhysicalMode() {
        val display = panel(2640, 1080)
        override(display, 0, 0)

        assertEquals(2640 to 1080, SessionDisplay.panelSize(display))
    }
}
