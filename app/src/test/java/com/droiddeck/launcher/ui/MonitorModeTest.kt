package com.droiddeck.launcher.ui

import android.hardware.display.DisplayManager
import android.view.Display
import android.view.SurfaceHolder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDisplay
import org.robolectric.shadows.ShadowDisplayManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 34], manifest = Config.NONE, shadows = [MonitorModeTest.ModeDisplay::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MonitorModeTest {
    @Test fun listsEveryModeLargestAndFastestFirst() {
        val uw60 = mode(1, 3440, 1440, 60.000004f)
        val uw120 = mode(2, 3440, 1440, 120.00001f)
        val hd60 = mode(3, 1920, 1080, 59.94f)
        val display = display(uw60, arrayOf(hd60, uw60, uw120))

        assertEquals(listOf("3440 × 1440 @ 120 Hz", "3440 × 1440 @ 60 Hz", "1920 × 1080 @ 59.94 Hz"),
            MonitorMode.modes(display).map(MonitorMode::label))
    }

    @Test fun monitorResolutionsTakeTheMonitorsShape() {
        val ultrawide = 3440 to 1440
        val d = com.droiddeck.launcher.session.SessionDisplay
        assertEquals(listOf(1720 to 720, 2150 to 900, 2580 to 1080, 3440 to 1440),
            d.resolutionOptions(ultrawide).filterNot(d::isFollow).map { d.resolveChoice(ultrawide, it) })
        assertEquals(1280 to 720, d.resolveChoice(1920 to 1080, d.DEFAULT_RESOLUTION))
    }

    @Test fun aSavedModeMapsToItsIdAndAMissingOneToNoPreference() {
        val uw60 = mode(1, 3440, 1440, 60f)
        val uw120 = mode(2, 3440, 1440, 120f)
        val display = display(uw60, arrayOf(uw60, uw120))

        assertEquals(uw120.modeId, MonitorMode.id(display, "3440 × 1440 @ 120 Hz"))
        assertEquals(0, MonitorMode.id(display, "3840 × 2160 @ 60 Hz"))
        assertEquals(0, MonitorMode.id(display, null))
    }

    @Test fun theChosenModeIsRequestedOnTheWindowAndCanBeCleared() {
        val uw60 = mode(1, 3440, 1440, 60f)
        val uw120 = mode(2, 3440, 1440, 120f)
        val screen = BottomGameScreen(activity, display(uw60, arrayOf(uw60, uw120)), callback, { false }, { false }, uw120.modeId)
            .apply { create() }

        assertEquals(uw120.modeId, screen.window!!.attributes.preferredDisplayModeId)
        screen.requestMode(0)
        assertEquals(0, screen.window!!.attributes.preferredDisplayModeId)
    }

    private val activity get() = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()

    private val callback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
    }

    private fun mode(id: Int, width: Int, height: Int, hz: Float): Display.Mode =
        ShadowDisplayManager.ModeBuilder.modeBuilder(id)
            .setWidth(width).setHeight(height).setRefreshRate(hz).build()

    private fun display(current: Display.Mode, modes: Array<Display.Mode>): Display {
        val id = ShadowDisplayManager.addDisplay("w1920dp-h1080dp")
        val display = RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java).getDisplay(id)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        Shadow.extract<ModeDisplay>(display).apply {
            this.current = current
            supported = modes
        }
        return display
    }

    @Implements(Display::class)
    class ModeDisplay : ShadowDisplay() {
        lateinit var current: Display.Mode
        var supported = emptyArray<Display.Mode>()

        @Implementation protected fun getMode(): Display.Mode = current
        @Implementation protected fun getSupportedModes(): Array<Display.Mode> = supported
    }
}
