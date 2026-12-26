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
    fun anInterruptedReplacementIsNotTakenForTheOldBuild() {
        val first = tmp.newFolder("aaaa")
        File(first, "machlator").writeText("one")
        File(first, "version").writeText("0.4.58-1\n")
        val second = tmp.newFolder("bbbb")
        File(second, "machlator").writeText("two")
        File(second, "version").writeText("0.6.19-1\n")
        val target = File(tmp.root, "rootfs/" + MacGames.DIR)
        target.parentFile!!.mkdirs()
        assertTrue(MacGames.stageFrom(first, target))

        val runtime = File(target, "machlator")
        assertTrue(runtime.delete())
        assertTrue(File(runtime, "busy").mkdirs())
        assertFalse(MacGames.stageFrom(second, target))
        assertFalse(File(target, "version").exists())

        assertTrue(runtime.deleteRecursively())
        assertTrue(MacGames.stageFrom(first, target))
        assertEquals("one", runtime.readText())
        assertEquals("0.4.58-1 aaaa", File(target, "version").readText())
    }

    @Test
    fun theOldRuntimeNeverStaysBesideTheNewLibraries() {
        val first = tmp.newFolder("aaaa")
        val second = tmp.newFolder("bbbb")
        for ((pack, name) in listOf(first to "one", second to "two")) {
            File(pack, "machlator").writeText(name)
            File(pack, "version").writeText("$name\n")
            File(pack, "lib").mkdir()
            File(pack, "lib/libavcodec.so.62").writeText(name)
        }
        val target = File(tmp.root, "rootfs/" + MacGames.DIR)
        target.parentFile!!.mkdirs()
        assertTrue(MacGames.stageFrom(first, target))
        assertTrue(File(second, "machlator").delete())

        assertTrue(runCatching { MacGames.stageFrom(second, target) }.isFailure)
        assertEquals("one", File(target, "machlator").readText())
        assertEquals("one", File(target, "lib/libavcodec.so.62").readText())

        File(second, "machlator").writeText("two")
        val libs = File(target, "lib")
        assertTrue(libs.deleteRecursively())
        libs.writeText("in the way")
        assertTrue(MacGames.stageFrom(second, target))
        assertEquals("two", File(target, "machlator").readText())
        assertEquals("two", File(libs, "libavcodec.so.62").readText())
    }

    @Test
    fun thePacksLibrariesAreStagedBesideTheRuntimeAndReplacedWithIt() {
        val first = tmp.newFolder("aaaa")
        File(first, "machlator").writeText("one")
        File(first, "version").writeText("0.4.58-1\n")
        File(first, "lib").mkdir()
        File(first, "lib/libavcodec.so.62").writeText("codec")
        File(first, "lib/libavutil.so.60").writeText("util")
        val target = File(tmp.root, "rootfs/" + MacGames.DIR)
        target.parentFile!!.mkdirs()

        assertTrue(MacGames.stageFrom(first, target))
        assertEquals("codec", File(target, "lib/libavcodec.so.62").readText())
        assertEquals("util", File(target, "lib/libavutil.so.60").readText())
        assertFalse(File(target, "lib.staged").exists())

        val second = tmp.newFolder("bbbb")
        File(second, "machlator").writeText("two")
        File(second, "version").writeText("0.4.59-1\n")
        File(second, "lib").mkdir()
        File(second, "lib/libavcodec.so.62").writeText("codec 2")
        assertTrue(MacGames.stageFrom(second, target))
        assertEquals("codec 2", File(target, "lib/libavcodec.so.62").readText())
        assertFalse(File(target, "lib/libavutil.so.60").exists())

        val bare = tmp.newFolder("cccc")
        File(bare, "machlator").writeText("three")
        File(bare, "version").writeText("0.4.60-1\n")
        assertTrue(MacGames.stageFrom(bare, target))
        assertFalse(File(target, "lib").exists())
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
