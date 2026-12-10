package com.droiddeck.launcher.session

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Test

class ThermalGovernorTest {
    @Test fun escalatesImmediatelyAndCoolsDownWithHysteresis() {
        var tier = ThermalGovernor.Tier.NORMAL
        var elevated = 0L

        val (warm, t1) = ThermalGovernor.stepTier(tier, PowerManager.THERMAL_STATUS_LIGHT, 1_000L, elevated)
        assertEquals(ThermalGovernor.Tier.WARM, warm)
        assertEquals(60, warm.refreshCapHz)
        tier = warm; elevated = t1

        val (crit, t2) = ThermalGovernor.stepTier(tier, PowerManager.THERMAL_STATUS_CRITICAL, 2_000L, elevated)
        assertEquals(ThermalGovernor.Tier.CRITICAL, crit)
        assertEquals(60, crit.refreshCapHz)
        tier = crit; elevated = t2

        // Before cooldown expires, stay at CRITICAL even if thermal status drops to NONE.
        val (held, t3) = ThermalGovernor.stepTier(tier, PowerManager.THERMAL_STATUS_NONE, 10_000L, elevated)
        assertEquals(ThermalGovernor.Tier.CRITICAL, held)
        assertEquals(elevated, t3)

        // After COOLDOWN_MS, step down one tier at a time (CRITICAL -> HOT).
        val (cooled, _) = ThermalGovernor.stepTier(tier, PowerManager.THERMAL_STATUS_NONE, 2_000L + ThermalGovernor.COOLDOWN_MS, elevated)
        assertEquals(ThermalGovernor.Tier.HOT, cooled)
    }

    @Test fun minNonZeroCombinesThermalAndMirrorCaps() {
        assertEquals(0, ThermalGovernor.minNonZero(0, 0))
        assertEquals(60, ThermalGovernor.minNonZero(0, 60))
        assertEquals(60, ThermalGovernor.minNonZero(60, 0))
        assertEquals(48, ThermalGovernor.minNonZero(60, 48))
    }

    @Test fun staleSessionGenerationCannotStopNewerGovernor() {
        assertEquals(false, ThermalGovernor.ownsStop(owner = 1L to 1, currentOwner = 1L to 2))
        assertEquals(false, ThermalGovernor.ownsStop(owner = 1L to 1, currentOwner = 2L to 1))
        assertEquals(true, ThermalGovernor.ownsStop(owner = 2L to 1, currentOwner = 2L to 1))
        assertEquals(true, ThermalGovernor.ownsStop(owner = null, currentOwner = 2L to 1))
        assertEquals(true, ThermalGovernor.ownsStop(owner = 1L to 1, currentOwner = null))
    }
}
