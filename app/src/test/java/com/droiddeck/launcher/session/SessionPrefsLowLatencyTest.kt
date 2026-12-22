package com.droiddeck.launcher.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionPrefsLowLatencyTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun defaultsToOffWithoutASavedChoice() {
        assertFalse(SessionPrefs.lowLatency(app))
    }

    @Test fun respectsAnExplicitChoice() {
        SessionPrefs.setLowLatency(app, true)
        assertTrue(SessionPrefs.lowLatency(app))

        SessionPrefs.setLowLatency(app, false)
        assertFalse(SessionPrefs.lowLatency(app))
    }
}
