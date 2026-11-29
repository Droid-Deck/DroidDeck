package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnipEnvironmentTest {
    @Test fun sysmemSettingAppliesToGames() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=sysmem"), TurnipEnvironment.gameEnvironment(null, false, true, emptyList()))
    }

    @Test fun disablingSysmemKeepsTheDriverDefault() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG="), TurnipEnvironment.gameEnvironment(null, false, false, emptyList()))
    }

    @Test fun overrideWinsOverTheSetting() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=nolrz"), TurnipEnvironment.gameEnvironment("nolrz", false, true, emptyList()))
    }

    @Test fun sysmemDriverForcesSysmem() {
        assertEquals(listOf("DROIDDECK_GAME_TU_DEBUG=sysmem"), TurnipEnvironment.gameEnvironment(null, true, false, emptyList()))
    }

    @Test fun gameEnvironmentOverrideWins() {
        assertEquals(emptyList<String>(), TurnipEnvironment.gameEnvironment(null, false, true, listOf("TU_DEBUG=nolrz")))
    }

    @Test fun sysmemDefaultsOffOnAdreno730And8xx() {
        val a830 = com.droiddeck.launcher.gpu.GpuInfo("Adreno 830", 830, com.droiddeck.launcher.gpu.GpuInfo.Family.A8XX, "SM8750", false)
        val a740 = com.droiddeck.launcher.gpu.GpuInfo("Adreno 740", 740, com.droiddeck.launcher.gpu.GpuInfo.Family.A7XX, "SM8550", false)
        val a720 = com.droiddeck.launcher.gpu.GpuInfo("Adreno 720", 720, com.droiddeck.launcher.gpu.GpuInfo.Family.A7XX_LOW, "SM7550", false)
        val a650 = com.droiddeck.launcher.gpu.GpuInfo("Adreno 650", 650, com.droiddeck.launcher.gpu.GpuInfo.Family.A6XX, "SM8250", false)
        org.junit.Assert.assertFalse(SessionPrefs.defaultTuSysmem(a830))
        org.junit.Assert.assertFalse(SessionPrefs.defaultTuSysmem(a740))
        org.junit.Assert.assertTrue(SessionPrefs.defaultTuSysmem(a720))
        org.junit.Assert.assertTrue(SessionPrefs.defaultTuSysmem(a650))
    }
}
