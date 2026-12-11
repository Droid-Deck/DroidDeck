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
            SessionDisplay.resolutionOptions(ultrawide).filterNot(SessionDisplay::isFollow).map { SessionDisplay.resolveChoice(ultrawide, it) })
    }

    @Test fun aMonitorStartsAtThePhonesPresetAndKeepsItsOwnChoice() {
        assertEquals(1720 to 720, SessionDisplay.resolveChoice(ultrawide, SessionPrefs.monitorResolution(context, "Ultrawide", "720p")))

        SessionPrefs.setMonitorResolution(context, "Ultrawide", "1080p")
        assertEquals(2580 to 1080, SessionDisplay.resolveChoice(ultrawide, SessionPrefs.monitorResolution(context, "Ultrawide", "720p")))
        assertEquals("720p", SessionPrefs.monitorResolution(context, "TV", "720p"))
    }
}
