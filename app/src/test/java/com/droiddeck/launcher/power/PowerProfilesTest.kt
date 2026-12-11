package com.droiddeck.launcher.power

import org.junit.Assert.assertEquals
import org.junit.Test

class PowerProfilesTest {
    private val on = PowerConfig(enabled = true)
    private val off = PowerConfig(enabled = false)

    @Test fun sleepWinsWhileTheScreenIsOff() {
        assertEquals(PowerScene.SLEEP, PowerProfiles.scene(false, true, "584400", true, true, on))
        assertEquals(PowerScene.SLEEP, PowerProfiles.scene(false, true, null, false, false, off))
    }

    @Test fun aDarkScreenWithoutSleepKeepsTheUsualScene() {
        assertEquals(PowerScene.GAME, PowerProfiles.scene(false, false, "584400", true, false, on))
        assertEquals(PowerScene.NONE, PowerProfiles.scene(false, false, "584400", true, false, off))
    }

    @Test fun aGameGetsItsOwnSettingsOnlyWithPowerOn() {
        assertEquals(PowerScene.GAME, PowerProfiles.scene(true, true, "584400", true, true, on))
        assertEquals(PowerScene.NONE, PowerProfiles.scene(true, true, "584400", true, true, off))
    }

    @Test fun theSteamMenusAreOnlyTouchedWhenAskedAndOnlyInSteam() {
        assertEquals(PowerScene.MENUS, PowerProfiles.scene(true, false, null, true, true, off))
        assertEquals(PowerScene.NONE, PowerProfiles.scene(true, false, null, true, false, on))
        assertEquals(PowerScene.NONE, PowerProfiles.scene(true, false, null, false, true, on))
    }

    @Test fun sleepIsTheLowestStepAndAQuietFanOnlyWhereThereIsAFan() {
        assertEquals(0, PowerProfiles.SLEEP.budget)
        assertEquals(PowerMode.CUSTOM, PowerProfiles.SLEEP.mode)
        assertEquals(FanMode.STOCK, PowerProfiles.SLEEP.fan)
    }
}
