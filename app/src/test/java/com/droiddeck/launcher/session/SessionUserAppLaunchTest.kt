package com.droiddeck.launcher.session

import android.os.Looper
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        SessionState.phase = SessionPhase.IDLE
        SessionState.stopRequested = false
        SessionState.program = null
        SessionState.mode = SessionService.MODE_STEAM
    }

    private fun saved() = context.getSharedPreferences("user_app_launches", 0).contains("one")

    /** Asks for a start during maintenance, runs [meanwhile] and lets the maintenance end. */
    private fun startDuringMaintenance(meanwhile: () -> Unit = {}) {
        FrontEndActivity.SavedUserAppLaunches.put(context, "one")
        SessionState.phase = SessionPhase.IDLE
        val maintenance = LinuxRuntimeInstaller.beginMaintenance(context, "")
        SessionState.phase = SessionPhase.STARTING_GUEST
        SessionService.start(context, SessionService.MODE_RUN, "/bin/true", userAppLaunch = "one")
        val start = shadowOf(context).nextStartedService
        val service = Robolectric.buildService(SessionService::class.java).get()
        maintenance.run(null) {
            service.onStartCommand(start, 0, 1)
            assertNotNull(shadowOf(service).lastForegroundNotification)
            assertFalse(SessionState.running)
            assertTrue(saved())
            meanwhile()
            null
        }
        Thread.getAllStackTraces().keys.filter { it.name == "session-after-maintenance" }.forEach { it.join(10_000) }
    }

    @Test fun aStartDuringMaintenanceFollowsIt() {
        startDuringMaintenance()
        // the session itself needs the native libraries
        assertThrows(Throwable::class.java) { shadowOf(Looper.getMainLooper()).idle() }
        assertTrue(SessionState.running)
        assertFalse(saved())
    }

    @Test fun aStartGivenUpDuringMaintenanceDoesNotFollowIt() {
        startDuringMaintenance { SessionState.phase = SessionPhase.IDLE }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(SessionState.running)
        assertTrue(saved())
    }
}
