package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
            SessionDisplay.monitorChoices(ultrawide).map { SessionDisplay.externalMonitorSize(ultrawide, it) })
    }

    @Test fun onlyFittingMonitorPresetsAndNativeDefaultAreOffered() {
        val panel = 1280 to 720
        assertEquals(listOf(SessionDisplay.MONITOR_DEFAULT), SessionDisplay.monitorChoices(panel))
        assertEquals(listOf("720p", "900p", "1080p", SessionDisplay.MONITOR_DEFAULT), SessionDisplay.monitorChoices(ultrawide))
        for (invalid in listOf("1920x1080", "follow/2", "1080p", SessionDisplay.MATCH_SCREEN)) {
            assertEquals(SessionDisplay.MONITOR_DEFAULT, SessionDisplay.monitorSelection(panel, invalid))
            assertEquals(panel, SessionDisplay.externalMonitorSize(panel, invalid))
        }
    }

    @Test fun aMonitorNarrowerThanWidescreenKeepsItsShape() {
        assertEquals(1152 to 720, SessionDisplay.externalMonitorSize(1600 to 1000, "720p"))
    }

    @Test fun eachMonitorStartsAtNativeAndKeepsItsOwnChoice() {
        assertNull(SessionPrefs.monitorResolution(context, "Ultrawide"))
        assertEquals(ultrawide, SessionDisplay.externalMonitorSize(ultrawide,
            SessionPrefs.monitorResolution(context, "Ultrawide")))

        SessionPrefs.setMonitorResolution(context, "Ultrawide", "1080p")
        assertEquals(2580 to 1080, SessionDisplay.externalMonitorSize(ultrawide,
            SessionPrefs.monitorResolution(context, "Ultrawide")))
        assertNull(SessionPrefs.monitorResolution(context, "TV"))
        assertEquals(1920 to 1080, SessionDisplay.externalMonitorSize(1920 to 1080,
            SessionPrefs.monitorResolution(context, "TV")))
        SessionPrefs.setMonitorResolution(context, "Ultrawide", null)
        assertNull(SessionPrefs.monitorResolution(context, "Ultrawide"))
        assertEquals(ultrawide, SessionDisplay.externalMonitorSize(ultrawide,
            SessionPrefs.monitorResolution(context, "Ultrawide")))
    }

    @Test fun rotatedMonitorUsesOrientedNativeSizeAndPresets() {
        assertEquals(1440 to 3440, SessionDisplay.externalMonitorSize(1440 to 3440, null))
        assertEquals(720 to 1720, SessionDisplay.externalMonitorSize(1440 to 3440, "720p"))
    }

    @Test fun returningToPhoneOrBuiltInScreenDoesNotRetainMonitorSize() {
        val previous = SessionDisplay.Output(2580 to 1080)
        val phone = SessionDisplay.Output(1280 to 720)
        val unavailable = SessionDisplay.followOutput(640, 360)
        assertNull(unavailable)
        assertEquals(phone, SessionDisplay.attachedOutput(unavailable, previous, true, true) { phone })
        assertEquals(previous, SessionDisplay.attachedOutput(unavailable, previous, true, false) { phone })
        val live = SessionDisplay.Output(640 to 480)
        assertEquals(live, SessionDisplay.attachedOutput(live, previous, true, true) { phone })
    }

    @Test fun gamesLeftAtSteamsDefaultGetTheMonitorsShape() {
        assertEquals("1608x720 1720x720", SessionDisplay.monitorGameSizes(2412 to 1080, ultrawide))
        assertEquals("1584x720 1280x720", SessionDisplay.monitorGameSizes(3168 to 1440, 1920 to 1080))
        assertEquals("1608x720 1280x720", SessionDisplay.monitorGameSizes(2412 to 1080, 1280 to 720))
        assertEquals("1600x720 1280x800", SessionDisplay.monitorGameSizes(2400 to 1080, 1920 to 1200))
        assertEquals("- 1720x720", SessionDisplay.monitorGameSizes(1280 to 720, ultrawide))
        assertNull(SessionDisplay.monitorGameSizes(2412 to 1080, 1440 to 3440))
    }

    @Test fun identicalFriendlyNamesDoNotCollapseDistinctProductsOrModeInventories() {
        val name = "HDMI Screen"
        val modes = listOf(3440 to 1440, 1920 to 1080)
        val other = listOf(1920 to 1080, 1280 to 720)
        assertNotEquals(SessionDisplay.monitorKey(name, "ABC", "1", modes),
            SessionDisplay.monitorKey(name, "ABC", "2", modes))
        assertEquals(SessionDisplay.monitorKey(name, "ABC", "1", modes),
            SessionDisplay.monitorKey("Monitor", "ABC", "1", other))
        assertNotEquals(SessionDisplay.monitorKey(name, null, null, modes),
            SessionDisplay.monitorKey(name, null, null, other))
        assertEquals(SessionDisplay.monitorKey(name, null, null, modes),
            SessionDisplay.monitorKey(name, null, null, modes.reversed()))
    }
}
