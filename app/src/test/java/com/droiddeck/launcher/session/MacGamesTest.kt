package com.droiddeck.launcher.session

import com.droiddeck.launcher.gpu.GpuInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MacGamesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun everyAdrenoRunsMacGames() {
        assertTrue(MacGames.supported(GpuInfo.Family.A8XX))
        assertTrue(MacGames.supported(GpuInfo.Family.A7XX))
        assertTrue(MacGames.supported(GpuInfo.Family.A7XX_LOW))
        assertTrue(MacGames.supported(GpuInfo.Family.A6XX))
        assertTrue(MacGames.supported(GpuInfo.Family.ADRENO_UNKNOWN))
        assertFalse(MacGames.supported(GpuInfo.Family.POWERVR))
        assertFalse(MacGames.supported(GpuInfo.Family.MALI_G720))
        assertFalse(MacGames.supported(GpuInfo.Family.NOT_ADRENO))
    }

    @Test
    fun stagesTheRuntimeOnceAndAgainForANewPack() {
        val pack = tmp.newFolder("pack")
        File(pack, "machlator").writeText("one")
        File(pack, "version").writeText("linux-1")
        val target = File(tmp.root, "rootfs/" + MacGames.DIR)
        target.parentFile!!.mkdirs()

        assertTrue(MacGames.stageFrom(pack, target))
        assertEquals("one", File(target, "machlator").readText())
        assertTrue(File(target, "machlator").canExecute())
        assertFalse(File(target, "machlator.staged").exists())

        File(pack, "machlator").writeText("two")
        assertTrue(MacGames.stageFrom(pack, target))
        assertEquals("one", File(target, "machlator").readText())

        File(pack, "version").writeText("linux-2")
        assertTrue(MacGames.stageFrom(pack, target))
        assertEquals("two", File(target, "machlator").readText())
        assertEquals("linux-2 pack", File(target, "version").readText())
    }

    @Test
    fun anotherBuildOfTheSameVersionIsStagedToo() {
        val first = tmp.newFolder("aaaa")
        File(first, "machlator").writeText("one")
        File(first, "version").writeText("0.3.80\n")
        val second = tmp.newFolder("bbbb")
        File(second, "machlator").writeText("two")
        File(second, "version").writeText("0.3.80\n")
        val target = File(tmp.root, "rootfs/" + MacGames.DIR)
        target.parentFile!!.mkdirs()

        assertTrue(MacGames.stageFrom(first, target))
        assertTrue(MacGames.stageFrom(second, target))
        assertEquals("two", File(target, "machlator").readText())
    }

    @Test
    fun aRootfsMovedAwayByARuntimeUpdateIsNotRecreated() {
        val pack = tmp.newFolder("pack")
        File(pack, "machlator").writeText("one")
        File(pack, "version").writeText("linux-1")
        val root = File(tmp.root, "rootfs")

        assertFalse(MacGames.stageFrom(pack, File(root, MacGames.DIR)))
        assertFalse(root.exists())
    }
}
