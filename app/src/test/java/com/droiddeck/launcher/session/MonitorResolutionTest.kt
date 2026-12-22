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

    @Test fun aFourKMonitorStartsAt1440LinesAndOffersNative() {
        val tv = 3840 to 2160
        assertEquals(2560 to 1440, SessionDisplay.externalMonitorSize(tv, null))
        assertEquals(1440 to 2560, SessionDisplay.externalMonitorSize(2160 to 3840, null))
        assertEquals(listOf(1280 to 720, 1600 to 900, 1920 to 1080, 2560 to 1440, tv),
            SessionDisplay.monitorChoices(tv).map { SessionDisplay.externalMonitorSize(tv, it) })
        assertEquals(tv, SessionDisplay.externalMonitorSize(tv, SessionDisplay.MATCH_SCREEN))
    }

    @Test fun theModeTakesTheOrientationTheMonitorShows() {
        assertEquals(ultrawide, SessionDisplay.monitorSize(ultrawide, 3440 to 1440))
        assertEquals(ultrawide, SessionDisplay.monitorSize(1440 to 3440, 3440 to 1440))
        assertEquals(1440 to 3440, SessionDisplay.monitorSize(ultrawide, 1440 to 3440))
        assertEquals(3840 to 2160, SessionDisplay.monitorSize(3840 to 2160, 1920 to 1080))
        assertEquals(ultrawide, SessionDisplay.monitorSize(ultrawide, 0 to 0))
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
        val previous = 2580 to 1080
        val phone = 1280 to 720
        val unavailable = SessionDisplay.followSize(640, 360)
        assertNull(unavailable)
        assertEquals(phone, SessionDisplay.attachedOutputSize(unavailable, previous, true, true) { phone })
        assertEquals(previous, SessionDisplay.attachedOutputSize(unavailable, previous, true, false) { phone })
        assertEquals(640 to 480, SessionDisplay.attachedOutputSize(640 to 480, previous, true, true) { phone })
        val nextMonitor = SessionDisplay.externalMonitorSize(1920 to 1080, null)
        assertEquals(nextMonitor, SessionDisplay.attachedOutputSize(nextMonitor, previous, true, true) { phone })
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
