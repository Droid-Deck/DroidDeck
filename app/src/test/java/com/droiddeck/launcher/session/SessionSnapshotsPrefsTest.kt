package com.droiddeck.launcher.session

import android.content.Context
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
