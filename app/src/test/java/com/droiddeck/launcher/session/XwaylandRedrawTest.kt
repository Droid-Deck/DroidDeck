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
}
