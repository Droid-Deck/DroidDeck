package com.droiddeck.launcher.session

import android.content.Intent
import android.os.Looper
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import org.junit.After
import org.junit.Assert.assertEquals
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

    private fun saved(id: String = "one") = context.getSharedPreferences("user_app_launches", 0).contains(id)

    /** Asks for a start during maintenance, runs [meanwhile] and lets the maintenance end. */
    private fun startDuringMaintenance(meanwhile: (SessionService) -> Unit = {}): SessionService {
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
            meanwhile(service)
            null
        }
        Thread.getAllStackTraces().keys.filter { it.name == "session-after-maintenance" }.forEach { it.join(10_000) }
        return service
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
        assertFalse(saved())
    }

    @Test fun stopInTheNotificationGivesUpAStartThatWaits() {
        val service = startDuringMaintenance {
            it.onStartCommand(Intent(context, SessionService::class.java).setAction(SessionService.ACTION_STOP), 0, 2)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(SessionState.running)
        assertFalse(saved())
        assertTrue(SessionState.stopRequested)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun aStartThatWaitsGoesWithItsTask() {
        val service = startDuringMaintenance { it.onTaskRemoved(null) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(SessionState.running)
        assertFalse(saved())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun theLastOfTwoStartsDuringMaintenanceFollowsIt() {
        FrontEndActivity.SavedUserAppLaunches.put(context, "two")
        startDuringMaintenance {
            SessionService.start(context, SessionService.MODE_RUN, "/bin/false", userAppLaunch = "two")
            it.onStartCommand(shadowOf(context).nextStartedService, 0, 2)
            assertFalse(saved())
            assertTrue(saved("two"))
        }
        assertThrows(Throwable::class.java) { shadowOf(Looper.getMainLooper()).idle() }
        assertEquals("/bin/false", SessionState.program)
        assertFalse(saved("two"))
    }
}
