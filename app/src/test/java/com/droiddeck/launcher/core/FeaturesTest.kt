package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeaturesTest {
    @Test
    fun `every feature is on outside the Play build`() {
        val f = Features(playStore = false)
        assertTrue(f.customGames && f.selfUpdate && f.bundledApkInstall && f.linuxDesktop && f.decky && f.agent && f.selfAdb && f.allFilesAccess)
        assertTrue(listOf("desktop", "updates", "decky", "agent", "games", "stores").none { f.tabOff(it) })
    }

    @Test
    fun `the Play build turns off what Play policy disallows`() {
        val f = Features(playStore = true)
        assertFalse(f.customGames || f.selfUpdate || f.bundledApkInstall || f.linuxDesktop || f.decky || f.agent || f.selfAdb || f.allFilesAccess)
        assertEquals(listOf("desktop", "updates", "decky", "agent"), listOf("desktop", "updates", "decky", "agent", "games", "stores", "setup").filter { f.tabOff(it) })
    }
}
