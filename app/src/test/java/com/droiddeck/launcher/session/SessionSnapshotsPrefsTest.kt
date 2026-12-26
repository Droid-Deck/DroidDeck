package com.droiddeck.launcher.session

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionSnapshotsPrefsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved get() = app.getSharedPreferences("session", Context.MODE_PRIVATE)

    @Before fun clear() { saved.edit().clear().commit() }

    @Test fun adaptiveSuspendIsOptInAndUnknownDelaysStayOff() {
        assertEquals(0, SessionPrefs.adaptiveSuspendDelaySeconds(app))
        assertTrue(SessionPrefs.adaptiveSuspendOnLowMemory(app))
        for (seconds in listOf(60, 120, 300, 600, 0)) {
            SessionPrefs.setAdaptiveSuspendDelaySeconds(app, seconds)
            assertEquals(seconds, SessionPrefs.adaptiveSuspendDelaySeconds(app))
        }
        SessionPrefs.setAdaptiveSuspendOnLowMemory(app, false)
        assertFalse(SessionPrefs.adaptiveSuspendOnLowMemory(app))
        saved.edit().putInt("adaptiveSuspendDelaySeconds", 90).commit()
        assertEquals(0, SessionPrefs.adaptiveSuspendDelaySeconds(app))
        SessionPrefs.setAdaptiveSuspendDelaySeconds(app, -1)
        assertEquals(0, saved.getInt("adaptiveSuspendDelaySeconds", -1))
        assertTrue(SessionPrefs.isSuspendKey("adaptiveSuspendDelaySeconds"))
        assertTrue(SessionPrefs.isSuspendKey("adaptiveSuspendOnLowMemory"))
        assertFalse(SessionPrefs.sessionSnapshots(app))
    }

    @Test fun snapshotsStayOffUntilTurnedOn() {
        assertFalse(SessionPrefs.sessionSnapshots(app))
    }

    @Test fun theChoiceIsKept() {
        SessionPrefs.setSessionSnapshots(app, true)
        assertTrue(SessionPrefs.sessionSnapshots(app))
        SessionPrefs.setSessionSnapshots(app, false)
        assertFalse(SessionPrefs.sessionSnapshots(app))
    }
}
