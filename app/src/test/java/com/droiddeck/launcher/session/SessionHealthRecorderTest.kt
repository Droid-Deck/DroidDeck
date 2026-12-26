package com.droiddeck.launcher.session

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import com.droiddeck.launcher.session.SessionHealthRecorder.Outcome
import com.droiddeck.launcher.session.SessionHealthRecorder.Run
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionHealthRecorderTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test fun stopsAreNeutralAndOnlyLongCleanRunsClearTheHint() {
        val run = Run("42", 1_000)
        assertNull(run.outcome(2_000, 137, true))
        assertNull(run.outcome(2_000, 0, true))
        assertEquals(Outcome.KILLED, run.outcome(2_000, 137, false))
        assertEquals(Outcome.ABNORMAL, run.outcome(80_000, 1, false))
        assertEquals(Outcome.EARLY, run.outcome(30_999, 0, false))
        assertNull(run.outcome(31_000, 0, false))
        assertNull(run.outcome(60_999, 0, false))
        assertEquals(Outcome.HEALTHY, run.outcome(61_000, 0, false))
    }

    @Test fun lowFramesAndHeatMustPersistDuringPlay() {
        fun sample(fps: Int, severe: Boolean = false, limit: Int = 0, pause: Boolean = false): Run {
            val run = Run("42", 0)
            for (i in 1..7) run.sample(5_000L * i, 5L * fps * i, severe, !pause || i != 4, limit)
            return run
        }
        assertEquals(Outcome.SLOW, sample(21).outcome(65_000, 0, false))
        assertEquals(Outcome.HOT, sample(40, severe = true).outcome(65_000, 0, false))
        assertEquals(Outcome.KILLED, sample(20).outcome(65_000, 137, false))
        assertEquals(Outcome.HEALTHY, sample(22).outcome(65_000, 0, false))
        assertEquals(Outcome.HEALTHY, sample(0, severe = true).outcome(65_000, 0, false))
        assertEquals(Outcome.HEALTHY, sample(20, limit = 20).outcome(65_000, 0, false))
        assertEquals(Outcome.HEALTHY, sample(18, pause = true).outcome(65_000, 0, false))
    }

    private fun finish(scope: String, status: Int, duration: Long = 60_000, stopped: Boolean = false) {
        SessionHealthRecorder.finish(app, SessionHealthRecorder.start(app, scope, 0), status, stopped, duration)
    }

    @Test fun dismissalAppliesToOneRunAndANewHealthyRunClearsTheWarning() {
        finish("42", 137)
        assertEquals(Outcome.KILLED, SessionHealthRecorder.last(app, "42"))
        SessionHealthRecorder.dismiss(app, "42", memory = false)
        assertNull(SessionHealthRecorder.last(app, "42"))
        finish("42", 137)
        finish("42", 0, stopped = true)
        finish("42", 0, 45_000)
        assertEquals(Outcome.KILLED, SessionHealthRecorder.last(app, "42"))
        finish("42", 0)
        assertNull(SessionHealthRecorder.last(app, "42"))
    }

    @Test fun resetsClearHealthAndDismissalsForTheRightScope() {
        for (scope in listOf("42", "43")) {
            finish(scope, 0, 12_000)
            SessionHealthRecorder.dismiss(app, scope, memory = true)
        }
        GameProfileManager.reset(app, "42")
        assertNull(SessionHealthRecorder.last(app, "42"))
        assertFalse(SessionHealthRecorder.memoryDismissed(app, "42"))
        assertEquals(Outcome.EARLY, SessionHealthRecorder.last(app, "43"))
        assertTrue(SessionHealthRecorder.memoryDismissed(app, "43"))
        SettingsReset.resetAll(app, gameProfiles = false)
        assertNull(SessionHealthRecorder.last(app, "43"))
        assertFalse(SessionHealthRecorder.memoryDismissed(app, "43"))
    }

    @Test fun recoversOnlyThePreviousLaunchersMemoryKill() {
        SessionHealthRecorder.start(app, "42", 0)
        SessionHealthRecorder.recover(app)
        assertNull(SessionHealthRecorder.last(app, "42"))
        SessionHealthRecorder.prefs(app).edit().putInt("pid", 12345).apply()
        val am = app.getSystemService(ActivityManager::class.java)
        shadowOf(am).addApplicationExitInfo(ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(app.packageName).setPid(12345).setReason(ApplicationExitInfo.REASON_LOW_MEMORY)
            .setTimestamp(System.currentTimeMillis()).build())
        SessionHealthRecorder.recover(app)
        assertEquals(Outcome.KILLED, SessionHealthRecorder.last(app, "42"))
        SessionHealthRecorder.dismiss(app, "42", memory = false)
        SessionHealthRecorder.recover(app)
        assertNull(SessionHealthRecorder.last(app, "42"))
    }
}
