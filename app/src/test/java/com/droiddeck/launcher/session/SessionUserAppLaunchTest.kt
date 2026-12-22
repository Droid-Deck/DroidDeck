package com.droiddeck.launcher.session

import android.content.Intent
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class SessionUserAppLaunchTest {
    private val context = RuntimeEnvironment.getApplication()

    @After fun tearDown() {
        SessionState.running = false
        SessionState.stopRequested = false
        SessionState.program = null
        SessionState.mode = SessionService.MODE_STEAM
    }

    private fun saved() = context.getSharedPreferences("user_app_launches", 0).contains("one")

    @Test fun aLaunchStaysSavedUntilTheServiceAcceptsIt() {
        FrontEndActivity.SavedUserAppLaunches.put(context, "one")
        SessionService.start(context, SessionService.MODE_RUN, "/bin/true", userAppLaunch = "one")
        val start: Intent = shadowOf(context).nextStartedService
        assertEquals("one", start.getStringExtra(SessionActivity.EXTRA_USER_APP_LAUNCH))
        val service = Robolectric.buildService(SessionService::class.java).get()

        LinuxRuntimeInstaller.beginMaintenance(context, "").run(null) { service.onStartCommand(start, 0, 1); null }
        assertFalse(SessionState.running)
        assertTrue(saved())

        // the session itself needs the native libraries
        assertThrows(UnsatisfiedLinkError::class.java) { service.onStartCommand(start, 0, 2) }
        assertTrue(SessionState.running)
        assertFalse(saved())
    }
}
