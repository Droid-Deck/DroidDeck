package com.droiddeck.launcher.input

import android.view.Surface
import com.droiddeck.launcher.session.SessionService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PadMotionTest {
    @Test fun nonGameSteamUiCoversStartupDesktopAndBigPicture() {
        assertTrue(PadMotion.isNonGameSteamUi(SessionService.MODE_STEAM, null))
        assertTrue(PadMotion.isNonGameSteamUi(SessionService.MODE_STEAM, 0L))
        assertTrue(PadMotion.isNonGameSteamUi(SessionService.MODE_STEAM, PadMotion.STEAM_UI_APP))
        assertFalse(PadMotion.isNonGameSteamUi(SessionService.MODE_STEAM, 413150L))
        assertFalse(PadMotion.isNonGameSteamUi(SessionService.MODE_STEAM, 3221225472L))
        assertFalse(PadMotion.isNonGameSteamUi(SessionService.MODE_RUN, null))
        assertFalse(PadMotion.isNonGameSteamUi(SessionService.MODE_DESKTOP, 0L))
    }

    @Test fun steamDesktopInterfaceKeepsMotionBecauseItReportsNoFocusedApp() {
        val plan = PadMotion.planFor(
            imuMode = 0x18,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = null,
            steamUi = "desktop",
        )
        assertTrue(plan.wantGyro)
        assertTrue(plan.wantAccel)
        assertEquals(PadMotion.SAMPLING_US, plan.samplingUs)
    }

    @Test fun pausesSensorsInIdleSteamUiAndStartup() {
        for (focusedApp in listOf(null, 0L, PadMotion.STEAM_UI_APP)) {
            for (imuMode in listOf(-1, 0, 0x18)) {
                val plan = PadMotion.planFor(
                    imuMode = imuMode,
                    remoteWanted = false,
                    touchWanted = false,
                    sessionMode = SessionService.MODE_STEAM,
                    focusedApp = focusedApp,
                )
                assertEquals("focusedApp=$focusedApp imuMode=$imuMode", PadMotion.MotionPlan.OFF, plan)
            }
        }
    }

    @Test fun touchGyroInSteamUiUsesBatchedBackgroundMenuPlan() {
        val plan = PadMotion.planFor(
            imuMode = 0x18,
            remoteWanted = false,
            touchWanted = true,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = PadMotion.STEAM_UI_APP,
        )
        assertTrue(plan.wantGyro)
        assertTrue(plan.wantAccel)
        assertEquals(PadMotion.MENU_SAMPLING_US, plan.samplingUs)
        assertEquals(PadMotion.MENU_BATCH_US, plan.maxReportLatencyUs)
        assertFalse(plan.highPriority)
    }

    @Test fun remotePlayRunsAtFullGameRateEvenWhenSteamUiHasFocus() {
        val plan = PadMotion.planFor(
            imuMode = 0x18,
            remoteWanted = true,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = PadMotion.STEAM_UI_APP,
        )
        assertTrue(plan.wantGyro)
        assertTrue(plan.wantAccel)
        assertEquals(PadMotion.SAMPLING_US, plan.samplingUs)
        assertEquals(0, plan.maxReportLatencyUs)
        assertTrue(plan.highPriority)
    }

    @Test fun gameRespectsImuModeSensorBitmask() {
        val gyroOnly = PadMotion.planFor(
            imuMode = ImuModes.GYRO_BIT,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = 413150L,
        )
        assertTrue(gyroOnly.wantGyro)
        assertFalse(gyroOnly.wantAccel)
        assertEquals(PadMotion.SAMPLING_US, gyroOnly.samplingUs)
        assertEquals(0, gyroOnly.maxReportLatencyUs)
        assertTrue(gyroOnly.highPriority)

        val accelOnly = PadMotion.planFor(
            imuMode = ImuModes.ACCEL_BIT,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = 413150L,
        )
        assertFalse(accelOnly.wantGyro)
        assertTrue(accelOnly.wantAccel)

        val orientation = PadMotion.planFor(
            imuMode = 0x04,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = 413150L,
        )
        assertTrue(orientation.wantGyro)
        assertTrue(orientation.wantAccel)
    }

    @Test fun unknownModeStillWorksForFocusedGameAndDirectRun() {
        val steamGame = PadMotion.planFor(
            imuMode = -1,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = 413150L,
        )
        assertTrue(steamGame.wantGyro)
        assertTrue(steamGame.wantAccel)
        assertEquals(PadMotion.SAMPLING_US, steamGame.samplingUs)
        assertTrue(steamGame.highPriority)

        val directRun = PadMotion.planFor(
            imuMode = -1,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_RUN,
            focusedApp = null,
        )
        assertTrue(directRun.wantGyro)
        assertTrue(directRun.wantAccel)
        assertEquals(PadMotion.SAMPLING_US, directRun.samplingUs)
        assertTrue(directRun.highPriority)
    }

    @Test fun gameWithNoGyroRequestedPausesSensors() {
        val plan = PadMotion.planFor(
            imuMode = 0,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = 413150L,
        )
        assertEquals(PadMotion.MotionPlan.OFF, plan)
    }

    @Test fun missingRequestedSensorReturnsOff() {
        val plan = PadMotion.planFor(
            imuMode = ImuModes.GYRO_BIT,
            remoteWanted = false,
            touchWanted = false,
            sessionMode = SessionService.MODE_STEAM,
            focusedApp = 413150L,
            hasGyro = false,
            hasAccel = true,
        )
        assertEquals(PadMotion.MotionPlan.OFF, plan)
    }

    private fun deck(turn: Int, vararg values: Float) =
        ShortArray(3).also { PadMotion.deckAxes(floatArrayOf(*values), turn, 100f, it) }.toList()

    private fun counts(vararg values: Int) = values.map { it.toShort() }

    @Test fun turningAroundTheScreenNormalIsTheDecksThirdAxisInEveryRotation() {
        for (turn in Surface.ROTATION_0..Surface.ROTATION_270) assertEquals(counts(0, 0, 300), deck(turn, 0f, 0f, 3f))
    }

    @Test fun gravityOfADeviceLyingFaceUpIsOnTheDecksThirdAxis() {
        assertEquals(counts(0, 0, 981), deck(Surface.ROTATION_90, 0f, 0f, 9.81f))
    }

    @Test fun gravityOfAnUprightDeviceIsOnTheDecksSecondAxisWhicheverSideIsUp() {
        assertEquals(counts(0, 981, 0), deck(Surface.ROTATION_0, 0f, 9.81f, 0f))
        assertEquals(counts(0, 981, 0), deck(Surface.ROTATION_90, 9.81f, 0f, 0f))
        assertEquals(counts(0, 981, 0), deck(Surface.ROTATION_180, 0f, -9.81f, 0f))
        assertEquals(counts(0, 981, 0), deck(Surface.ROTATION_270, -9.81f, 0f, 0f))
    }

    @Test fun pitchStaysOnTheFirstAxis() {
        assertEquals(counts(200, 0, 0), deck(Surface.ROTATION_0, 2f, 0f, 0f))
        assertEquals(counts(200, 0, 0), deck(Surface.ROTATION_90, 0f, -2f, 0f))
        assertEquals(counts(200, 0, 0), deck(Surface.ROTATION_180, -2f, 0f, 0f))
        assertEquals(counts(200, 0, 0), deck(Surface.ROTATION_270, 0f, 2f, 0f))
    }

    @Test fun valuesOutsideTheReportRangeAreHeldAtItsEnds() {
        assertEquals(counts(32767, -32768, 0), deck(Surface.ROTATION_0, 1000f, -1000f, 0f))
    }
}
