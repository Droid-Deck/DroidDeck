package com.droiddeck.launcher.session

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CoreAllocationPrefsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val saved get() = app.getSharedPreferences("session", Context.MODE_PRIVATE)

    @Before fun clear() { saved.edit().clear().commit() }

    @Test fun absentPreferencesLeaveEveryCoreToTheScheduler() {
        assertFalse(SessionPrefs.clientCpusOverride(app))
        assertEquals("", SessionPrefs.clientCpus(app))
        assertEquals("", SessionPrefs.gameCpus(app))
    }

    @Test fun savedChoicesAreKept() {
        SessionPrefs.setClientCpusOverride(app, true)
        SessionPrefs.setClientCpus(app, "7")
        SessionPrefs.setGameCpus(app, "3,4,5,6")
        assertTrue(SessionPrefs.clientCpusOverride(app))
        assertEquals("7", SessionPrefs.clientCpus(app))
        assertEquals("3,4,5,6", SessionPrefs.gameCpus(app))
    }

    @Test fun sustainedCoresIsolates4GhzPrimeClusterWhenSixPerformanceCoresExist() {
        val sm8750 = mapOf(0 to 3.53, 1 to 3.53, 2 to 3.53, 3 to 3.53, 4 to 3.53, 5 to 3.53, 6 to 4.47, 7 to 4.47)
        assertEquals("0,1,2,3,4,5", com.droiddeck.launcher.core.CpuCores.sustainedCores(sm8750))

        val sm8550 = mapOf(0 to 2.02, 1 to 2.02, 2 to 2.02, 3 to 2.80, 4 to 2.80, 5 to 2.80, 6 to 2.80, 7 to 3.20)
        assertEquals("", com.droiddeck.launcher.core.CpuCores.sustainedCores(sm8550))
    }
}
