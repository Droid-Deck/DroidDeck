package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ShaderPrecompManagerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun archivesComeFromRecordingsAndSkipEmptyDeepAndLinkedFiles() {
        val shader = temp.newFolder("440")
        val foz = File(shader, "fozpipelinesv6").apply { mkdirs() }
        val flat = File(foz, "steam_pipeline_cache.foz").apply { writeBytes(byteArrayOf(1)) }
        File(foz, "empty.foz").writeBytes(byteArrayOf())
        val bucket = File(foz, "steamapprun_pipeline_cache.abc").apply { mkdirs() }
        val recorded = File(bucket, "steamapp_pipeline_cache.foz").apply { writeBytes(byteArrayOf(2)) }
        File(bucket, "deep").apply { mkdirs() }.let { File(it, "x.foz").writeBytes(byteArrayOf(3)) }
        val outside = temp.newFile("outside.foz").apply { writeBytes(byteArrayOf(4)) }
        Files.createSymbolicLink(File(foz, "linked.foz").toPath(), outside.toPath())

        assertEquals(listOf(flat, recorded), ShaderPrecompManager.findArchives(shader))
        assertEquals(emptyList<File>(), ShaderPrecompManager.findArchives(temp.newFolder("none")))
        val linkedGame = temp.newFolder("441")
        Files.createSymbolicLink(File(linkedGame, "fozpipelinesv6").toPath(), foz.toPath())
        assertEquals(emptyList<File>(), ShaderPrecompManager.findArchives(linkedGame))
    }

    @Test fun recordedEnvKeepsDriverAndCacheModeKeysAndDropsTheCacheLocation() {
        val file = temp.newFile("env").apply {
            writeText("MESA_SHADER_CACHE_DIR=/old\nTU_DEBUG=sysmem\nVK_DRIVER_FILES=/d/icd.json\nPATH=/bin\nMESA_DISK_CACHE_SINGLE_FILE=1\nMESA_DISK_CACHE_DATABASE=1\nbroken\n")
        }
        val env = ShaderPrecompManager.readEnv(file)
        assertEquals(
            mapOf("TU_DEBUG" to "sysmem", "VK_DRIVER_FILES" to "/d/icd.json", "MESA_DISK_CACHE_SINGLE_FILE" to "1", "MESA_DISK_CACHE_DATABASE" to "1"),
            env,
        )

        val replay = ShaderPrecompManager.replayEnv(env, "/guest/440")
        assertEquals("/guest/440", replay["MESA_SHADER_CACHE_DIR"])
        assertEquals("1", replay["MESA_DISK_CACHE_SINGLE_FILE"])
        assertEquals("1", replay["MESA_DISK_CACHE_DATABASE"])
        assertEquals("1", replay["DISABLE_GAMESCOPE_WSI"])
        assertEquals("~implicit~", replay["VK_LOADER_LAYERS_DISABLE"])
        assertEquals("sysmem", replay["TU_DEBUG"])
    }

    @Test fun onlyGamesThatUseTheSingleFileCacheCanBePrepared() {
        assertTrue(ShaderPrecompManager.usesSingleFileCache(mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "1")))
        assertTrue(ShaderPrecompManager.usesSingleFileCache(mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "true")))
        assertFalse(ShaderPrecompManager.usesSingleFileCache(mapOf("MESA_DISK_CACHE_DATABASE" to "1")))
        assertFalse(ShaderPrecompManager.usesSingleFileCache(mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "0")))
        assertEquals(null, ShaderPrecompManager.replayEnv(mapOf("MESA_DISK_CACHE_DATABASE" to "1"), "/g")["MESA_DISK_CACHE_SINGLE_FILE"])
    }

    @Test fun missingOrLinkedEnvFilesReadAsEmpty() {
        assertTrue(ShaderPrecompManager.readEnv(File(temp.root, "missing")).isEmpty())
        val real = temp.newFile("real").apply { writeText("TU_DEBUG=sysmem\n") }
        val link = File(temp.root, "link").toPath()
        Files.createSymbolicLink(link, real.toPath())
        assertTrue(ShaderPrecompManager.readEnv(link.toFile()).isEmpty())
    }

    @Test fun replayCommandRunsTheShippedReplayerWithAllArchives() {
        val cmd = ShaderPrecompManager.replayCommand(mapOf("TU_DEBUG" to "sysmem", "A_B" to "1"), listOf("/s/a.foz", "/s/b.foz"), 3)
        assertEquals(
            listOf("/usr/bin/env", "A_B=1", "TU_DEBUG=sysmem", "/usr/local/bin/droiddeck-fossilize-replay",
                "--num-threads", "3", "--timeout-seconds", "30", "/s/a.foz", "/s/b.foz"),
            cmd,
        )
    }

    @Test fun threadsUseHalfTheCoresUpToFour() {
        assertEquals(1, ShaderPrecompManager.threads(1))
        assertEquals(4, ShaderPrecompManager.threads(8))
        assertEquals(4, ShaderPrecompManager.threads(12))
    }

    @Test fun cacheSizeCountsOnlyRealFiles() {
        val cache = temp.newFolder("cache")
        File(cache, "uuid").apply { mkdirs() }.let { File(it, "foz_cache.foz").writeBytes(ByteArray(10)) }
        val outside = temp.newFolder("outside").also { File(it, "big").writeBytes(ByteArray(100)) }
        Files.createSymbolicLink(File(cache, "linked").toPath(), outside.toPath())
        assertEquals(10L, ShaderPrecompManager.dirBytes(cache))
        assertEquals(0L, ShaderPrecompManager.dirBytes(File(temp.root, "missing")))
    }
}
