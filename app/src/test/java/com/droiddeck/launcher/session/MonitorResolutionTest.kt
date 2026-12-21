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
            SessionDisplay.resolutionOptions(ultrawide, SessionPrefs.SHAPE_EXACT).filterNot(SessionDisplay::isFollow)
                .map { SessionDisplay.resolveChoice(ultrawide, it, shape = SessionPrefs.SHAPE_EXACT) })
    }

    @Test fun onlyMonitorPresetsAndNativeSizeCanBecomeExplicitOverrides() {
        val panel = 1280 to 720
        val inherited = "1920x1080"
        assertEquals(1920 to 1080, SessionDisplay.externalMonitorSize(panel, panel, null, inherited))
        assertEquals(listOf(SessionDisplay.MATCH_SCREEN), SessionDisplay.monitorChoices(panel))
        assertEquals(listOf("720p", "900p", "1080p", SessionDisplay.MATCH_SCREEN), SessionDisplay.monitorChoices(ultrawide))
    }

    @Test fun aMonitorNarrowerThanWidescreenKeepsItsShape() {
        assertEquals(1152 to 720, SessionDisplay.resolveChoice(1600 to 1000, "720p", shape = SessionPrefs.SHAPE_EXACT))
    }

    @Test fun aMonitorStartsAtThePhonesPresetAndKeepsItsOwnChoice() {
        val surface = 1720 to 720
        assertNull(SessionPrefs.monitorResolution(context, "Ultrawide"))
        assertEquals(1720 to 720, SessionDisplay.externalMonitorSize(ultrawide, surface,
            SessionPrefs.monitorResolution(context, "Ultrawide"), "720p"))

        SessionPrefs.setMonitorResolution(context, "Ultrawide", "1080p")
        assertEquals(2580 to 1080, SessionDisplay.externalMonitorSize(ultrawide, surface,
            SessionPrefs.monitorResolution(context, "Ultrawide"), "720p"))
        assertNull(SessionPrefs.monitorResolution(context, "TV"))
        SessionPrefs.setMonitorResolution(context, "Ultrawide", null)
        assertNull(SessionPrefs.monitorResolution(context, "Ultrawide"))
    }

    @Test fun inheritedFollowUsesTheActualSurfaceAndMinimumSizeGuard() {
        assertEquals(860 to 360, SessionDisplay.externalMonitorSize(ultrawide, 1720 to 720, null, "follow/2"))
        assertNull(SessionDisplay.externalMonitorSize(ultrawide, 640 to 360, null, "follow"))
        assertEquals(2580 to 1080, SessionDisplay.externalMonitorSize(ultrawide, 1720 to 720, "1080p", "follow/2"))
        assertEquals(720 to 1720, SessionDisplay.externalMonitorSize(1440 to 3440, 720 to 1720, null, "720p"))
    }

    @Test fun returningToPhoneWithAnUndersizedSurfaceDoesNotRetainMonitorSize() {
        val previous = 2580 to 1080
        val phone = 1280 to 720
        val unavailable = SessionDisplay.followSize(640, 360)
        assertNull(unavailable)
        assertEquals(phone, SessionDisplay.attachedOutputSize(unavailable, previous, true, true) { phone })
        assertEquals(previous, SessionDisplay.attachedOutputSize(unavailable, previous, true, false) { phone })
        assertEquals(640 to 480, SessionDisplay.attachedOutputSize(640 to 480, previous, true, true) { phone })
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
