package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs.XwaylandRedraw
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class XwaylandRedrawTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun anAbsentOrUnknownPreferenceUsesAutomaticSelection() {
        assertEquals(XwaylandRedraw.AUTO, SessionPrefs.xwaylandRedraw(app))
        app.getSharedPreferences("session", Context.MODE_PRIVATE)
            .edit().putString("xwaylandRedraw", "unknown").apply()
        assertEquals(XwaylandRedraw.AUTO, SessionPrefs.xwaylandRedraw(app))
    }

    @Test fun theManualOverrideCanBeDisabledAndReturnedToAutomatic() {
        for (mode in listOf(XwaylandRedraw.ON, XwaylandRedraw.OFF, XwaylandRedraw.AUTO)) {
            SessionPrefs.setXwaylandRedraw(app, mode)
            assertEquals(mode, SessionPrefs.xwaylandRedraw(app))
        }
    }

    @Test fun bothDesktopsUseTheCurrentMaliSettingAndOnlyTheKPadGetsAutomaticSelection() {
        val steam = listOf("DD_VKBRIDGE=1", "VKBRIDGE_SOCKET=/server", "DD_VKBRIDGE_FALLBACK_ICD=/panvk")
        val topDir = app.cacheDir
        for (selection in XwaylandRedraw.entries) {
            SessionPrefs.setXwaylandRedraw(app, selection)
            for (device in listOf("TuRnEr", "other")) {
                val main = steam.toMutableList()
                SessionPrefs.xwaylandRedraw(app).addToGuestEnvironment(main, mali = true, device = device)
                val expectedMain = steam.toMutableList().apply {
                    add("DD_XWAYLAND_REDRAW=" + selection.value)
                    if (device == "TuRnEr") add("DD_XWAYLAND_KPAD=1")
                }
                assertEquals(expectedMain, main)
                assertEquals(expectedMain + ("DD_XWAYLAND_TOP_SESSION_DIR=" + topDir.path),
                    bottomDesktopEnvironment(app, steam, topDir, mali = true, device = device))
            }
        }
    }

    @Test fun nonMaliGuestsAndExplicitEnvironmentOverridesKeepTheirSelections() {
        val explicit = listOf("DD_XWAYLAND_REDRAW=off", "DD_XWAYLAND_KPAD=0", "VK_DRIVER_FILES=/other")
        SessionPrefs.setXwaylandRedraw(app, XwaylandRedraw.ON)
        assertEquals(explicit, bottomDesktopEnvironment(app, explicit, app.cacheDir, mali = false, device = "turner"))
        assertEquals(explicit + ("DD_XWAYLAND_TOP_SESSION_DIR=" + app.cacheDir.path),
            bottomDesktopEnvironment(app, explicit, app.cacheDir, mali = true, device = "turner"))
    }
}
