package com.droiddeck.launcher.session

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionPrefsZeroCopyTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun standaloneGamesUseTheSteamPresentationSetting() {
        SessionPrefs.setZeroCopy(app, SessionService.MODE_STEAM, false)

        assertFalse(SessionPrefs.zeroCopy(app, SessionService.MODE_RUN))
        assertTrue(SessionPrefs.zeroCopy(app, SessionService.MODE_DESKTOP))

        SessionPrefs.setZeroCopy(app, SessionService.MODE_RUN, true)

        assertTrue(SessionPrefs.zeroCopy(app, SessionService.MODE_STEAM))
        assertTrue(SessionPrefs.zeroCopy(app, SessionService.MODE_RUN))
    }

    @Test fun producerFencesDefaultOnOnlyWhereTheKernelCannotExportThem() {
        assertTrue(SessionPrefs.producerAcquireFences(app, "5.15.123-android13-8-gafd857749d1f"))
        assertFalse(SessionPrefs.producerAcquireFences(app, "6.1.75-android14-11"))
        assertFalse(SessionPrefs.producerAcquireFences(app, "6.6.82-android15-8"))

        SessionPrefs.setProducerAcquireFences(app, false)
        assertFalse(SessionPrefs.producerAcquireFences(app, "5.15.123-android13-8-gafd857749d1f"))

        SessionPrefs.setProducerAcquireFences(app, true)
        assertTrue(SessionPrefs.producerAcquireFences(app, "6.6.82-android15-8"))
    }

    @Test fun aRawRunKeyCannotDisagreeWithTheSteamSetting() {
        app.getSharedPreferences("session", Context.MODE_PRIVATE)
            .edit().putBoolean("zeroCopy.run", false).commit()
        SessionPrefs.setZeroCopy(app, SessionService.MODE_STEAM, true)

        assertTrue(SessionPrefs.zeroCopy(app, SessionService.MODE_RUN))
    }
}
