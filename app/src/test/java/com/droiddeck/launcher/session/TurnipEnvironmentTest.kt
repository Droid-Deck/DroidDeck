package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnipEnvironmentTest {
    @Test fun sysmemSettingDoesNotForceGames() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG="), TurnipEnvironment.gameEnvironment(null, false, emptyList()))
    }

    @Test fun overrideWinsOverDefault() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=nolrz"), TurnipEnvironment.gameEnvironment("nolrz", false, emptyList()))
    }

    @Test fun sysmemDriverForcesSysmem() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=sysmem"), TurnipEnvironment.gameEnvironment(null, true, emptyList()))
    }

    @Test fun gameEnvironmentOverrideWins() {
        assertEquals(emptyList<String>(), TurnipEnvironment.gameEnvironment(null, false, listOf("TU_DEBUG=nolrz")))
    }
}
