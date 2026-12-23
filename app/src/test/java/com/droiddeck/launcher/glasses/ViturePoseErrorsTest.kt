package com.droiddeck.launcher.glasses

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViturePoseErrorsTest {
    @Test fun carinaStartupCanOutlastTenSamplesAtAnyPollingRate() {
        for (interval in listOf(1L, 2L, 4L)) {
            val errors = ViturePoseErrors(carina = true)
            for (ms in 0L until 2_000L step interval) assertFalse(errors.shouldClose(-3, ms))
            assertTrue(errors.shouldClose(-3, 2_000))
        }
    }

    @Test fun validPoseOrNoDataBreaksTheFailureStreak() {
        for (result in listOf(1L, 0L)) {
            val errors = ViturePoseErrors(carina = true)
            repeat(10) { assertFalse(errors.shouldClose(-3, it.toLong())) }
            assertFalse(errors.shouldClose(result, 100))
            assertFalse(errors.shouldClose(-3, 3_000))
        }
    }

    @Test fun otherUsbAndHandleFailuresKeepTheTenReadLimit() {
        for (carina in listOf(true, false)) {
            for (code in listOf(-2L, -3L, -10L, -11L)) {
                if (carina && code == -3L) continue
                val errors = ViturePoseErrors(carina)
                repeat(9) { assertFalse(errors.shouldClose(code, it.toLong())) }
                assertTrue(errors.shouldClose(code, 9))
            }
        }
    }
}
