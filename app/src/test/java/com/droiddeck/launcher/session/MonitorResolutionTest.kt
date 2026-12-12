package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class MonitorResolutionTest {
    private val ultrawide = 3440 to 1440
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun theMonitorRowOffersPresetsAtTheMonitorsShape() {
        assertEquals(listOf(1720 to 720, 2150 to 900, 2580 to 1080, 3440 to 1440),
            SessionDisplay.resolutionOptions(ultrawide, SessionPrefs.SHAPE_EXACT).filterNot(SessionDisplay::isFollow)
                .map { SessionDisplay.resolveChoice(ultrawide, it, shape = SessionPrefs.SHAPE_EXACT) })
    }

    @Test fun aMonitorNarrowerThanWidescreenKeepsItsShape() {
        assertEquals(1152 to 720, SessionDisplay.resolveChoice(1600 to 1000, "720p", shape = SessionPrefs.SHAPE_EXACT))
    }

    @Test fun aMonitorStartsAtThePhonesPresetAndKeepsItsOwnChoice() {
        assertEquals(1720 to 720, SessionDisplay.resolveChoice(ultrawide, SessionPrefs.monitorResolution(context, "Ultrawide", "720p"), shape = SessionPrefs.SHAPE_EXACT))

        SessionPrefs.setMonitorResolution(context, "Ultrawide", "1080p")
        assertEquals(2580 to 1080, SessionDisplay.resolveChoice(ultrawide, SessionPrefs.monitorResolution(context, "Ultrawide", "720p"), shape = SessionPrefs.SHAPE_EXACT))
        assertEquals("720p", SessionPrefs.monitorResolution(context, "TV", "720p"))
    }
}
