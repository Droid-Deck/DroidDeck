package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnipEnvironmentTest {
    @Test fun noExplicitOverrideLeavesSessionGpuDefaultInPlace() {
        assertEquals(emptyList<String>(), TurnipEnvironment.gameEnvironment(null, emptyList()))
    }

    @Test fun overrideIsPassedToGames() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=nolrz"), TurnipEnvironment.gameEnvironment("nolrz", emptyList()))
    }

    @Test fun persistedSysmemIsPassedToVenusGames() {
        val venusTuDebug = SessionService.tuDebugFor(null, tuSysmem = true, driverName = "", gpuModel = 0)
        assertEquals("sysmem", venusTuDebug)
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=sysmem"), TurnipEnvironment.gameEnvironment(venusTuDebug, emptyList()))
    }

    @Test fun gameEnvironmentOverrideWins() {
        assertEquals(emptyList<String>(), TurnipEnvironment.gameEnvironment(null, listOf("TU_DEBUG=nolrz")))
    }
}
