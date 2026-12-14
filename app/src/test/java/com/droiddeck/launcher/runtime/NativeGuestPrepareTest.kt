package com.droiddeck.launcher.runtime

import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeGuestPrepareTest {
    private val svc = 0xd4000001.toInt()
    private val rseq = 0xd28024a8.toInt()
    private val enosys = 0x928004a0.toInt()

    private fun unpatchedLoader(): ByteArray {
        val data = ByteArray(0x200)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0, 0x7f); b.put(1, 'E'.code.toByte()); b.put(2, 'L'.code.toByte()); b.put(3, 'F'.code.toByte())
        b.put(4, 2); b.put(5, 1)
        b.putShort(18, 183)
        b.putLong(32, 64)
        b.putShort(54, 56); b.putShort(56, 1)
        b.putInt(64, 1); b.putInt(68, 5)
        b.putLong(72, 0x100); b.putLong(96, 0x100)
        b.putInt(0x100, rseq); b.putInt(0x104, svc)
        return data
    }

    private fun rootWithUnpatchedLoader(): Pair<File, File> {
        val root = Files.createTempDirectory("native-prepare").toFile()
        val loader = File(root, "usr/lib/ld-linux-aarch64.so.1")
        loader.parentFile!!.mkdirs()
        loader.writeBytes(unpatchedLoader())
        return root to loader
    }

    private fun instructionAfterRseq(loader: File): Int =
        ByteBuffer.wrap(loader.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getInt(0x104)

    @After
    fun endSession() {
        NativeGuest.sessionMode = null
    }

    @Test
    fun aProgramStartedOutsideASessionGetsALoaderThatSurvivesSeccomp() {
        val (root, loader) = rootWithUnpatchedLoader()
        NativeGuest.sessionMode = null
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        assertEquals(enosys, instructionAfterRseq(loader))
    }

    @Test
    fun aProgramStartedInARunningSessionLeavesTheRootfsAsTheSessionPreparedIt() {
        val (root, loader) = rootWithUnpatchedLoader()
        val before = loader.readBytes()
        NativeGuest.sessionMode = true
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        assertArrayEquals(before, loader.readBytes())
    }

    @Test
    fun theBrowserNameServiceUsesTheSameHookAfterRestaging() {
        val (root, _) = rootWithUnpatchedLoader()
        val hook = NativeGuest.hook(root).apply { writeText("initial") }
        val module = File(hook.parentFile, "libnss_droiddeck_android.so.2")
        NativeGuest.prepareNameService(root)
        assertEquals(hook.toPath().fileName, Files.readSymbolicLink(module.toPath()))
        val updated = File(hook.parentFile, "new-hook").apply { writeText("updated") }
        Files.move(updated.toPath(), hook.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        NativeGuest.prepareNameService(root)
        assertEquals("updated", module.readText())
    }

    @Test
    fun theProotNameServiceUsesTheSessionPreload() {
        val (root, _) = rootWithUnpatchedLoader()
        val preload = File(root, "usr/local/lib/libddsession.so")
        val module = File(root, "usr/lib/aarch64-linux-gnu/libnss_droiddeck_proot.so.2")
        NativeGuest.prepareProotNameService(root)
        assertFalse(Files.isSymbolicLink(module.toPath()))
        preload.parentFile!!.mkdirs()
        preload.writeText("preload")
        NativeGuest.prepareProotNameService(root)
        assertEquals(preload.canonicalPath, module.canonicalPath)
        val updated = File(preload.parentFile, "new-preload").apply { writeText("updated") }
        Files.move(updated.toPath(), preload.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals("updated", module.readText())
    }

    @Test
    fun anAlreadyPreparedLoaderIsNotRewritten() {
        val (root, loader) = rootWithUnpatchedLoader()
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        val modified = loader.lastModified()
        val bytes = loader.readBytes()
        loader.setLastModified(modified - 10_000)
        NativeGuest.processBuilder(ApplicationProvider.getApplicationContext(), root, emptyList(), listOf("/usr/bin/true"))
        assertArrayEquals(bytes, loader.readBytes())
        assertEquals(modified - 10_000, loader.lastModified())
    }

    @Test
    fun relinkRewritesSystemConfigRuntimeAndPrefixDriveSymlinks() {
        val root = Files.createTempDirectory("native-relink-keep").toFile()
        val preserved = listOf(
            "usr/lib/libfoo.so" to "/usr/lib/libfoo.so.1",
            "etc/localtime" to "/usr/share/zoneinfo/UTC",
            "root/.steam/steam" to "/root/.local/share/Steam",
            "root/.config/openxr/1/active_runtime.json" to "/root/.local/share/Steam/steamapps/common/SteamVR/steamxr.json",
            "root/.local/share/flatpak/exports/bin/app" to "/root/.local/share/flatpak/app/org.example.App/current/active/export/bin/app",
            "root/.local/share/Steam/compatibilitytools.d/custom/proton" to "/usr/local/bin/droiddeck-proton",
            "root/.droiddeck-x64/.steam/root" to "/root/.droiddeck-x64/.local/share/Steam",
            "root/.droiddeck-x64/.local/share/Steam/config/uioverrides" to "/root/.local/share/Steam/config/uioverrides",
            "root/.local/share/Steam/steamapps/common/SharedGame" to "/root/.droiddeck-x64/.local/share/Steam/steamapps/common/SharedGame",
            "root/.local/share/Steam/steamapps/common/SteamLinuxRuntime_sniper/files/lib/libx.so" to "/usr/lib/libx.so",
            "root/.local/share/Steam/steamapps/common/Proton - Experimental/files/lib/liby.so" to "/usr/lib/liby.so",
            "root/.local/share/Steam/steamapps/compatdata/1234" to "/root/.droiddeck-x64/.local/share/Steam/steamapps/compatdata/1234",
            "root/.local/share/Steam/steamapps/compatdata/5678/pfx/dosdevices/d:" to "/root/Games/Card",
            "root/.local/share/Steam/steamapps/compatdata/5678/pfx/drive_c/windows/system32/d3d11.dll" to "/usr/lib/d3d11.dll",
            "root/.local/share/Steam/steamapps/compatdata/5678/pfx/drive_c/users/steamuser/Documents" to "/root/Documents",
        )
        val links = preserved.map { (rel, target) ->
            val link = File(root, rel).toPath()
            Files.createDirectories(link.parent)
            Files.createSymbolicLink(link, java.nio.file.Paths.get(target))
            link
        }

        val count = NativeGuest.relinkAbsoluteSymlinks(ApplicationProvider.getApplicationContext(), root) { emptySequence() }

        assertEquals(preserved.size, count)
        for (link in links) {
            assertFalse("expected $link to be made relative", Files.readSymbolicLink(link).isAbsolute)
        }
    }

    @Test
    fun relinkPrunesUserDataSubtreesWithoutSkippingSimilarPrefixesOrInboundLinks() {
        val root = Files.createTempDirectory("native-relink-prune").toFile()
        val pruned = listOf(
            "proc/fake/link",
            "sys/fake/link",
            "dev/fake/link",
            "var/cache/apt/link",
            "root/.cache/mesa_shader_cache/link",
            "root/.droiddeck-x64/.cache/mesa/link",
            "root/.local/share/flatpak/repo/objects/ab/link",
            "root/ROMs/snes/link",
            "root/Games/Stores/Epic/Game/link",
            "root/.local/share/Steam/appcache/librarycache/link",
            "root/.local/share/Steam/config/htmlcache/Cache/link",
            "root/.local/share/Steam/steamapps/shadercache/123/link",
            "root/.local/share/Steam/steamapps/workshop/content/123/link",
            "root/.local/share/Steam/steamapps/downloading/123/link",
            "root/.local/share/Steam/steamapps/temp/123/link",
            "root/.local/share/Steam/steamapps/common/HollowKnight/data/link",
            "root/.local/share/Steam/steamapps/compatdata/123/pfx/drive_c/Program Files/Game/link",
            "root/.local/share/Steam/steamapps/compatdata/123/pfx/drive_c/Program Files (x86)/Launcher/link",
            "root/.local/share/Steam/steamapps/compatdata/123/pfx/drive_c/ProgramData/App/link",
            "root/.local/share/Steam/steamapps/compatdata/123/pfx/drive_c/users/steamuser/AppData/Local/link",
            "root/.local/share/Steam/steamapps/compatdata/123/pfx/drive_c/users/steamuser/Documents/My Games/link",
            "root/.local/share/Steam/steamapps/compatdata/123/pfx/drive_c/users/steamuser/Saved Games/Game/link",
            "root/.droiddeck-x64/.local/share/Steam/appcache/librarycache/link",
            "root/.droiddeck-x64/.local/share/Steam/config/htmlcache/link",
            "root/.droiddeck-x64/.local/share/Steam/steamapps/shadercache/456/link",
            "root/.droiddeck-x64/.local/share/Steam/steamapps/common/SomeGame/link",
            "root/.droiddeck-x64/.local/share/Steam/steamapps/compatdata/456/pfx/drive_c/Program Files/App/link",
        )
        val prunedLinks = pruned.map { rel ->
            val link = File(root, rel).toPath()
            Files.createDirectories(link.parent)
            Files.createSymbolicLink(link, java.nio.file.Paths.get("/usr/share/target"))
            link
        }
        val similarAndInbound = listOf(
            "root/.cache-other/link" to "/usr/share/target",
            "var/cache-extra/link" to "/usr/share/target",
            "root/.local/share/flatpak/repo-extra/link" to "/usr/share/target",
            "root/ROMs-extra/link" to "/usr/share/target",
            "root/.config/shader-link" to "/root/.cache/mesa_shader_cache",
        ).map { (rel, target) ->
            val link = File(root, rel).toPath()
            Files.createDirectories(link.parent)
            Files.createSymbolicLink(link, java.nio.file.Paths.get(target))
            link
        }

        val count = NativeGuest.relinkAbsoluteSymlinks(ApplicationProvider.getApplicationContext(), root) { emptySequence() }

        assertEquals(similarAndInbound.size, count)
        for (link in prunedLinks) {
            org.junit.Assert.assertTrue("expected pruned $link to remain untouched", Files.readSymbolicLink(link).isAbsolute)
        }
        for (link in similarAndInbound) {
            assertFalse("expected non-pruned $link to be made relative", Files.readSymbolicLink(link).isAbsolute)
        }
    }
}
