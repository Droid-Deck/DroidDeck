package com.droiddeck.launcher.session

import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.GuestCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class BionicShaderReplayTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun replayLogPreservesProgressAndGuestRedaction() {
        val game = ShaderPrecompManager.Game("42", "Game", temp.root, emptyList(), emptyMap())
        val output = mutableListOf<String>()
        val log = File(temp.root, "tools/shader-precomp-42.log")
        val result = GuestCommand.withLog(temp.root, game.logName, listOf("replay", "private"), { output.add(it) }, Regex("private")) { emit ->
            emit("Pipelines 1 / 1")
            emit("private")
            7
        }
        assertEquals(7, result)
        assertEquals(listOf("Pipelines 1 / 1", "private"), output)
        assertTrue(log.readLines().first().endsWith("replay <redacted>"))
        assertEquals(listOf("Pipelines 1 / 1", "<redacted>"), log.readLines().drop(1))
    }

    @Test fun privateSteamPrefixOnly() {
        val files = temp.newFolder("files")
        val apps = File(files, "library/steamapps")
        val shader = File(apps, "shadercache/42").apply { mkdirs() }
        assertNull(BionicShaderReplay.cache(files, shader))
        val home = File(apps, "compatdata/42").apply { mkdirs() }
        val cache = File(home, ".cache/mesa_shader_cache")
        assertEquals(cache, BionicShaderReplay.cache(files, shader))
        assertFalse(cache.exists())
        assertNull(BionicShaderReplay.cache(temp.newFolder("other"), shader))
        assertNull(BionicShaderReplay.cache(files, File(apps, "shadercache/..")))
        val outside = temp.newFolder("outside")
        val base = requireNotNull(cache.parentFile).toPath()
        Files.createSymbolicLink(base, outside.toPath())
        assertNull(BionicShaderReplay.cache(files, shader))
        Files.delete(base)
        cache.mkdirs()
        Files.createSymbolicLink(File(cache, "index").toPath(), File(outside, "index").toPath())
        assertNull(BionicShaderReplay.cache(files, shader))
    }

    @Test fun recordedToolNeverProvidesLinuxFallbackOrSubstitutesForTheSelectedAndroidDriver() {
        val env = temp.newFile()
        env.writeText("DD_REPLAY_BIONIC=DroidDeck-Bionic-19.1-r1\nMESA_DISK_CACHE_SINGLE_FILE=1\n" +
            "VK_DRIVER_FILES=/guest/icd.json\nTU_DEBUG=sysmem\nFD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1\n" +
            "MESA_LOG_FILE=/ignored\nLD_LIBRARY_PATH=/tmp\n")
        val recorded = ShaderPrecompManager.readEnv(env)
        assertEquals("DroidDeck-Bionic-19.1-r1", recorded[BionicShaderReplay.TOOL])
        assertFalse(ShaderPrecompManager.usesSingleFileCache(recorded))
        assertTrue(ShaderPrecompManager.fallbackEnv(listOf(env)).isEmpty())
        val cache = File(temp.root, "42/.cache/mesa_shader_cache")
        val driver = mapOf("VK_ICD_FILENAMES" to "/app/driver.json")
        val actual = BionicShaderReplay.environment(driver, recorded, cache)
        assertEquals(driver + mapOf("HOME" to File(temp.root, "42").path, "TU_DEBUG" to "sysmem",
            "FD_DEV_FEATURES" to "enable_tp_ubwc_flag_hint=1",
            "DISABLE_GAMESCOPE_WSI" to "1", "VK_LOADER_LAYERS_DISABLE" to "~implicit~",
            "MESA_SHADER_CACHE_DISABLE" to "false"), actual)
        env.writeText("DD_REPLAY_BIONIC=-\n")
        assertEquals("-", ShaderPrecompManager.readEnv(env)[BionicShaderReplay.TOOL])
    }

    @Test fun driverSelectionMatchesTheLauncher() {
        fun installed(name: String, so: String) = File(temp.newFolder(name), so).apply { createNewFile() }
        val fallback = installed("A", "libvulkan_freedreno.so")
        val display = installed("B", "libvulkan_freedreno.so")
        val imported = installed("C", "turnip.so")
        fun resolve(id: String?, screen: String?) = BionicShaderReplay.driver(temp.root, id, screen) {
            if (it == "C") "turnip.so" else null
        }
        assertEquals(imported, resolve("C", "B"))
        assertEquals(display, resolve("unknown", "B"))
        assertEquals(fallback, resolve(null, "../B"))
        assertNull(BionicShaderReplay.driver(temp.root, null, null) { "../B/libvulkan_freedreno.so" })
    }

    @Test fun multiFileProgressUsesIndexWithoutEnumeratingShaders() {
        assertEquals(0L, BionicShaderReplay.bytes(temp.root))
        val index = temp.newFile("index")
        index.writeBytes(byteArrayOf(0, 16))
        assertEquals(0L, BionicShaderReplay.bytes(temp.root))
        index.writeBytes(byteArrayOf(0, 16, 1, 0, 0, 0, 0, 0))
        assertEquals(69632L, BionicShaderReplay.bytes(temp.root))
    }

    @Test fun removedBuildKeepsCacheVisibleAndClearableWithoutOfferingReplay() {
        val apps = temp.newFolder("steamapps")
        val dir = File(apps, "shadercache/42").apply { mkdirs() }
        val recordings = File(dir, "fozpipelinesv6").apply { mkdirs() }
        val archive = File(recordings, "pipelines.foz").apply { writeText("recording") }
        val env = File(dir, "droiddeck-replay.env").apply { writeText("DD_REPLAY_BIONIC=DroidDeck-Bionic-19.1-r1\n") }
        val cache = File(apps, "compatdata/42/.cache/mesa_shader_cache").apply { mkdirs() }
        File(cache, "index").writeBytes(byteArrayOf(0, 16, 1, 0, 0, 0, 0, 0))
        val driver = ShaderPrecompManager.Driver(emptyMap(), "current")
        val game = Library.SteamGame(42, "Game", null, "internal")
        fun scan(installed: Boolean) = ShaderPrecompManager.inventory(temp.root, listOf(File(apps, "shadercache")),
            listOf(game), driver, true) { if (installed) driver else null }
        val present = scan(true)
        assertFalse(present.ready.single().prepared)
        assertEquals(69632L, present.cacheBytes)
        val removed = scan(false)
        assertTrue(removed.ready.isEmpty())
        assertEquals(69632L, removed.cacheBytes)
        assertEquals(cache, removed.caches.single().cacheDir)
        env.writeText("DD_REPLAY_BIONIC=unknown\n")
        assertTrue(scan(false).caches.isEmpty())
        env.writeText("DD_REPLAY_BIONIC=-\n")
        val disabled = scan(true)
        assertTrue(disabled.ready.isEmpty())
        assertEquals(69632L, disabled.cacheBytes)
        assertEquals(cache, disabled.caches.single().cacheDir)
        env.writeText("DD_REPLAY_BIONIC=DroidDeck-Bionic-19.1-r1\n")
        assertTrue(archive.delete())
        assertEquals(cache, scan(true).caches.single().cacheDir)
        assertTrue(scan(true).ready.isEmpty())
        env.writeText("DD_REPLAY_BIONIC=-\n")
        assertEquals(cache, scan(false).caches.single().cacheDir)
        assertTrue(cache.deleteRecursively())
        assertTrue(scan(false).caches.isEmpty())
    }
}
