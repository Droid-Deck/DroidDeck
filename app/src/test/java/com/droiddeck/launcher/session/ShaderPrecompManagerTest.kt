package com.droiddeck.launcher.session

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        File(foz, "steam_pipeline_cache_whitelist.foz").writeBytes(byteArrayOf(5))
        File(foz, "steam_pipeline_cache_blacklist.foz").writeBytes(byteArrayOf(6))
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

    private fun foz(name: String, vararg entries: Pair<Int, Int>, version: Byte = 6, reserved: Byte = 0): File {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x81.toByte()) + "FOSSILIZEDB".toByteArray() + byteArrayOf(reserved, 0, 0, version))
        entries.forEachIndexed { index, (tag, size) ->
            out.write(("%016x%08x%016x".format(index, tag, index)).toByteArray())
            val sizes = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            sizes.putInt(size).putInt(0).putInt(0).putInt(size)
            out.write(sizes.array())
            out.write(ByteArray(size))
        }
        return temp.newFile(name).apply { writeBytes(out.toByteArray()) }
    }

    @Test fun archivesWithoutPipelineDataAreNotOffered() {
        assertFalse(ShaderPrecompManager.hasPipelines(foz("meta.foz", 0 to 12, 1 to 8, 2 to 20, 3 to 16, 8 to 4)))
        assertFalse(ShaderPrecompManager.hasPipelines(foz("hashes.foz", 6 to 0, 7 to 0)))
        assertFalse(ShaderPrecompManager.hasPipelines(foz("header.foz")))
        assertTrue(ShaderPrecompManager.hasPipelines(foz("graphics.foz", 4 to 32, 6 to 24)))
        assertTrue(ShaderPrecompManager.hasPipelines(foz("compute.foz", 1 to 8, 7 to 10)))
        assertTrue(ShaderPrecompManager.hasPipelines(temp.newFile("other.foz").apply { writeBytes(byteArrayOf(1, 2, 3)) }))
        assertTrue(ShaderPrecompManager.hasPipelines(foz("future.foz", version = 0xff.toByte())))
        assertTrue(ShaderPrecompManager.hasPipelines(foz("reserved.foz", reserved = 1)))
        assertTrue(ShaderPrecompManager.hasPipelines(foz("tail.foz").apply { appendBytes(byteArrayOf(1, 2, 3)) }))
        val cut = foz("cut.foz", 0 to 12, 2 to 20)
        assertTrue(ShaderPrecompManager.hasPipelines(cut.apply { writeBytes(readBytes().copyOf(length().toInt() - 5)) }))
        val layouts = foz("layouts.foz", 2 to 20, 3 to 16)
        val pipelines = foz("pipelines.foz", 4 to 32, 6 to 24)
        assertEquals(listOf(layouts, pipelines), ShaderPrecompManager.replayInputs(listOf(layouts, pipelines)))
        val replayed = foz("replayed.foz", 6 to 0, 6 to 0, 7 to 0)
        assertEquals(listOf(layouts, pipelines), ShaderPrecompManager.replayInputs(listOf(layouts, replayed, pipelines)))
        assertEquals(emptyList<File>(), ShaderPrecompManager.replayInputs(listOf(layouts, replayed)))
        assertEquals(listOf(layouts, pipelines), ShaderPrecompManager.replayInputs(listOf(pipelines), listOf(layouts, replayed, pipelines)))
        assertEquals(emptyList<File>(), ShaderPrecompManager.replayInputs(listOf(layouts, replayed), listOf(layouts, replayed, pipelines)))
        val dir = temp.newFolder("442")
        val meta = foz("meta-only.foz", 0 to 12, 2 to 20).copyTo(File(dir, "fozpipelinesv6/meta-only.foz"))
        assertEquals(listOf(meta), ShaderPrecompManager.findArchives(dir))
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

        val replay = ShaderPrecompManager.replayEnv(env, "/guest/440", mapOf("VK_DRIVER_FILES" to "/now/icd.json"))
        assertEquals("/now/icd.json", replay["VK_DRIVER_FILES"])
        assertEquals(null, ShaderPrecompManager.replayEnv(env, "/g", emptyMap())["VK_DRIVER_FILES"])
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
        assertEquals(null, ShaderPrecompManager.replayEnv(mapOf("MESA_DISK_CACHE_DATABASE" to "1"), "/g", emptyMap())["MESA_DISK_CACHE_SINGLE_FILE"])
    }

    @Test fun missingOrLinkedEnvFilesReadAsEmpty() {
        assertTrue(ShaderPrecompManager.readEnv(File(temp.root, "missing")).isEmpty())
        val real = temp.newFile("real").apply { writeText("TU_DEBUG=sysmem\n") }
        val link = File(temp.root, "link").toPath()
        Files.createSymbolicLink(link, real.toPath())
        assertTrue(ShaderPrecompManager.readEnv(link.toFile()).isEmpty())
    }

    @Test fun replayCommandRunsTheShippedReplayerWithAllArchives() {
        val cmd = ShaderPrecompManager.replayCommand(
            mapOf("TU_DEBUG" to "sysmem", "A_B" to "1"),
            listOf("/s/a.foz", "/s/b.foz"),
            3,
            cpus = "0,1,2,3,4,5,6",
        )
        assertEquals(
            listOf("/usr/bin/env", "A_B=1", "TU_DEBUG=sysmem",
                "/bin/sh", "-c", ShaderPrecompManager.REPLAY_WRAPPER, "_", "0,1,2,3,4,5,6",
                "/usr/local/bin/droiddeck-fossilize-replay",
                "--progress", "--num-threads", "3", "--timeout-seconds", "30", "/s/a.foz", "/s/b.foz"),
            cmd,
        )
        val unpinned = ShaderPrecompManager.replayCommand(emptyMap(), listOf("/s/a.foz"), 2)
        assertEquals(
            listOf("/usr/bin/env", "/bin/sh", "-c", ShaderPrecompManager.REPLAY_WRAPPER, "_", "",
                "/usr/local/bin/droiddeck-fossilize-replay",
                "--progress", "--num-threads", "2", "--timeout-seconds", "30", "/s/a.foz"),
            unpinned,
        )
        val skipping = ShaderPrecompManager.replayCommand(emptyMap(), listOf("/s/a.foz"), 2, replayed = "/s/mesa_shader_cache_sf/droiddeck-replayed")
        assertEquals(
            listOf("--timeout-seconds", "30", "--replayer-cache", "/s/mesa_shader_cache_sf/droiddeck-replayed", "/s/a.foz"),
            skipping.takeLast(5),
        )
    }

    @Test fun aRunWithADeadWorkerIsNeitherFailedNorStamped() {
        assertFalse(ShaderPrecompManager.replayFailed(0))
        assertFalse(ShaderPrecompManager.replayFailed(ShaderPrecompManager.PARTIAL_EXIT))
        assertTrue(ShaderPrecompManager.replayFailed(1))
        assertTrue(ShaderPrecompManager.replayFailed(2))
        assertTrue(ShaderPrecompManager.replayFailed(-1))
    }

    @Test fun aSecondPartialRunOfTheSameRecordingsAndDriverIsFinal() {
        val partial = ShaderPrecompManager.PARTIAL_EXIT
        assertTrue(ShaderPrecompManager.replayDone(0, "", "s"))
        assertFalse(ShaderPrecompManager.replayDone(partial, "", "s"))
        assertTrue(ShaderPrecompManager.replayDone(partial, "s", "s"))
        assertFalse(ShaderPrecompManager.replayDone(partial, "old", "s"))
        assertFalse(ShaderPrecompManager.replayDone(1, "s", "s"))

        val shader = temp.newFolder("230410")
        ShaderPrecompManager.writeStamp(shader, "s", ShaderPrecompManager.PARTIAL_FILE)
        assertEquals("s", ShaderPrecompManager.readStamp(shader, ShaderPrecompManager.PARTIAL_FILE))
        assertEquals("", ShaderPrecompManager.readStamp(shader))
    }

    @Test fun aPartialRunIsFinishedInTheSamePreparation() {
        fun game(id: String) = ShaderPrecompManager.Game(id, id, temp.newFolder(id), listOf(temp.root), emptyMap(), "stamp-$id")
        val first = game("230411")
        val second = game("230412")
        val todo = mutableListOf(first, second)
        ShaderPrecompManager.finishLater(todo, 0, first)
        assertEquals(listOf(first, first, second), todo)
        val partial = ShaderPrecompManager.readStamp(first.shaderDir, ShaderPrecompManager.PARTIAL_FILE)
        assertEquals(
            ShaderPrecompManager.Outcome.PREPARED,
            ShaderPrecompManager.outcome(ShaderPrecompManager.PARTIAL_EXIT, partial, first.stamp, false),
        )

        val gone = game("230413")
        assertTrue(gone.shaderDir.delete())
        val single = mutableListOf(gone)
        ShaderPrecompManager.finishLater(single, 0, gone)
        assertEquals(listOf(gone), single)
    }

    @Test fun aCacheSettingTheGameDoesNotUseKeepsItComplete() {
        val shader = temp.newFolder("452")
        val archive = File(File(shader, "fozpipelinesv6").apply { mkdirs() }, "steam_pipeline_cache.foz").apply { writeBytes(byteArrayOf(1)) }
        val driver = ShaderPrecompManager.Driver(emptyMap(), "a")
        fun stamp(single: String, database: String) = ShaderPrecompManager.stamp(
            driver, mapOf("MESA_DISK_CACHE_SINGLE_FILE" to single, "MESA_DISK_CACHE_DATABASE" to database), shader, listOf(archive),
        )
        assertEquals(stamp("1", "1"), stamp("1", "0"))
        assertTrue(stamp("0", "1") != stamp("0", "0"))
    }

    @Test fun progressLinesGivePipelinesDoneAndTotal() {
        assertEquals(340448 to 1028873, ShaderPrecompManager.pipelineCount("Fossilize INFO: Pipelines 340448 / 1028873"))
        assertEquals(0 to 0, ShaderPrecompManager.pipelineCount("Pipelines 0 / 0"))
        assertNull(ShaderPrecompManager.pipelineCount("Fossilize INFO: Graphics pipelines: 12"))
        assertNull(ShaderPrecompManager.pipelineCount("Pipelines 99999999999 / 1"))
    }

    @Test fun threadsUseHalfTheCoresUpToFourManuallyAndQuarterUpToTwoAutomatically() {
        assertEquals(1, ShaderPrecompManager.threads(1))
        assertEquals(4, ShaderPrecompManager.threads(8))
        assertEquals(4, ShaderPrecompManager.threads(12))
        assertEquals(1, ShaderPrecompManager.threads(4, auto = true))
        assertEquals(2, ShaderPrecompManager.threads(8, auto = true))
        assertEquals(2, ShaderPrecompManager.threads(12, auto = true))
    }

    @Test fun cacheSizeCountsOnlyRealFiles() {
        val cache = temp.newFolder("cache")
        File(cache, "uuid").apply { mkdirs() }.let { File(it, "foz_cache.foz").writeBytes(ByteArray(10)) }
        val outside = temp.newFolder("outside").also { File(it, "big").writeBytes(ByteArray(100)) }
        Files.createSymbolicLink(File(cache, "linked").toPath(), outside.toPath())
        assertEquals(10L, ShaderPrecompManager.dirBytes(cache))
        assertEquals(0L, ShaderPrecompManager.dirBytes(File(temp.root, "missing")))
    }

    @Test fun replayUsesTheSelectedDriverOrTheRuntimeTurnip() {
        val rootfs = temp.newFolder("rootfs")
        val runtimeLib = File(rootfs, "usr/lib/libvulkan_freedreno.so").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3)) }
        File(rootfs, ShaderPrecompManager.RUNTIME_ICD).apply { parentFile!!.mkdirs() }
            .writeText("""{"ICD": {"library_path": "/usr/lib/libvulkan_freedreno.so"}}""")
        val runtime = ShaderPrecompManager.driverFor(null, rootfs, adreno = true)
        assertEquals("/" + ShaderPrecompManager.RUNTIME_ICD, runtime.env["VK_DRIVER_FILES"])
        assertEquals(ShaderPrecompManager.identity(runtimeLib), runtime.id)

        val imported = temp.newFolder("DD-Turnip")
        val lib = File(imported, "libvulkan_freedreno.so").apply { writeBytes(ByteArray(5)) }
        val icd = File(imported, "icd.json").apply { writeText("""{"ICD": {"library_path": "${lib.path.replace("/", "\\/")}"}}""") }
        val chosen = ShaderPrecompManager.driverFor(icd.path, rootfs, adreno = true)
        assertEquals(icd.path, chosen.env["VK_ICD_FILENAMES"])
        assertEquals(ShaderPrecompManager.identity(lib), chosen.id)

        assertTrue(ShaderPrecompManager.driverFor(null, rootfs, adreno = false).env.isEmpty())
    }

    @Test fun recordingsAreFoundUnderTheSteamShortcutIdForNonSteamGames() {
        assertEquals("945360", ShaderPrecompManager.shaderKey(945360, 945360L))
        assertEquals("2521334988", ShaderPrecompManager.shaderKey(5, (2521334988L shl 32) or 0x02000000L))
        assertEquals("3021367265", ShaderPrecompManager.shaderKey(3021367265L.toInt(), 3021367265L.toInt().toLong()))
    }

    @Test fun gamePageOffersPreparationForNonSteamGamesAlwaysAndSteamGamesOnlyInManualMode() {
        assertTrue(ShaderPrecompManager.offered(steamClientGame = false, manualMode = false))
        assertTrue(ShaderPrecompManager.offered(steamClientGame = false, manualMode = true))
        assertTrue(ShaderPrecompManager.offered(steamClientGame = true, manualMode = true))
        assertFalse(ShaderPrecompManager.offered(steamClientGame = true, manualMode = false))
    }

    @Test fun autoPreparationWaitsForAnySessionWhileManualAllowsIdleSteamUi() {
        assertFalse(ShaderPrecompManager.programActive(false, SessionService.MODE_STEAM, false, auto = true))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_STEAM, false, auto = true))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_STEAM, true, auto = true))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_RUN, false, auto = true))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_DESKTOP, false, auto = true))
        assertFalse(ShaderPrecompManager.programActive(false, SessionService.MODE_RUN, false, auto = true))

        assertFalse(ShaderPrecompManager.programActive(true, SessionService.MODE_STEAM, false, auto = false))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_STEAM, true, auto = false))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_RUN, false, auto = false))
        assertTrue(ShaderPrecompManager.programActive(true, SessionService.MODE_DESKTOP, false, auto = false))
    }

    @Test fun thermalBusyPausesAutoAtLightAndManualAtModerate() {
        assertTrue(ShaderPrecompManager.thermalBusy(powerSave = true, PowerManager.THERMAL_STATUS_NONE, auto = true))
        assertTrue(ShaderPrecompManager.thermalBusy(powerSave = true, PowerManager.THERMAL_STATUS_NONE, auto = false))
        assertFalse(ShaderPrecompManager.thermalBusy(powerSave = false, PowerManager.THERMAL_STATUS_NONE, auto = true))
        assertTrue(ShaderPrecompManager.thermalBusy(powerSave = false, PowerManager.THERMAL_STATUS_LIGHT, auto = true))
        assertFalse(ShaderPrecompManager.thermalBusy(powerSave = false, PowerManager.THERMAL_STATUS_LIGHT, auto = false))
        assertTrue(ShaderPrecompManager.thermalBusy(powerSave = false, PowerManager.THERMAL_STATUS_MODERATE, auto = false))
    }

    @Test fun backgroundCpusExcludesPrimeCoresWhenNonPrimeClusterHasPerformanceCores() {
        fun makeSoc(name: String, values: List<Long>, path: String = "cpu_capacity"): File {
            val root = temp.newFolder(name)
            values.forEachIndexed { index, value ->
                val file = File(root, "cpu$index/$path")
                file.parentFile!!.mkdirs()
                file.writeText("$value\n")
            }
            return root
        }

        // 3-tier SoC (e.g. Snapdragon 888 / 8 Gen 2): little + big, exclude prime 7.
        assertEquals("0,1,2,3,4,5,6", ShaderPrecompManager.backgroundCpus(
            makeSoc("sd888", listOf(280, 280, 280, 280, 855, 855, 855, 1024)),
        ))
        // 2-tier perf+prime SoC (e.g. Snapdragon 8 Elite): 6 perf cores, exclude primes 6-7.
        assertEquals("0,1,2,3,4,5", ShaderPrecompManager.backgroundCpus(
            makeSoc("sd8elite", listOf(792, 792, 792, 792, 792, 792, 1024, 1024)),
        ))
        // 2-tier little+big SoC (e.g. Snapdragon 845): do not restrict to little-only.
        assertNull(ShaderPrecompManager.backgroundCpus(
            makeSoc("sd845", listOf(400, 400, 400, 400, 1024, 1024, 1024, 1024)),
        ))
        // Uniform SoC: no restriction.
        assertNull(ShaderPrecompManager.backgroundCpus(
            makeSoc("uniform", List(8) { 1024L }),
        ))
        // Falls back to cpufreq/cpuinfo_max_freq on 3-tier SoCs when cpu_capacity is absent.
        assertEquals("0,1,2,3,4,5,6", ShaderPrecompManager.backgroundCpus(
            makeSoc("freq", listOf(1804800, 1804800, 1804800, 1804800, 2419200, 2419200, 2419200, 2995200), "cpufreq/cpuinfo_max_freq"),
        ))
        // Frequency-only 2-tier little+big (e.g. SDM845 1.77 / 2.80 GHz) stays unrestricted.
        assertNull(ShaderPrecompManager.backgroundCpus(
            makeSoc("freq-sd845", listOf(1766400, 1766400, 1766400, 1766400, 2803200, 2803200, 2803200, 2803200), "cpufreq/cpuinfo_max_freq"),
        ))
    }

    @Test fun runtimeIcdWithABareLibraryNameTracksTheMultiarchLibrary() {
        val rootfs = temp.newFolder("multiarch")
        val lib = File(rootfs, "usr/lib/aarch64-linux-gnu/libvulkan_freedreno.so").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(7)) }
        val icd = File(rootfs, ShaderPrecompManager.RUNTIME_ICD).apply { parentFile!!.mkdirs() }
        icd.writeText("""{"ICD": {"library_path": "libvulkan_freedreno.so"}}""")
        assertEquals(lib, ShaderPrecompManager.icdLibrary(icd, rootfs))
        assertEquals(ShaderPrecompManager.identity(lib), ShaderPrecompManager.driverFor(null, rootfs, adreno = true).id)
        icd.writeText("""{"ICD": {"library_path": "libmissing.so"}}""")
        assertEquals(null, ShaderPrecompManager.icdLibrary(icd, rootfs))
    }

    @Test fun stampChangesWithTheDriverOrNewRecordingsAndIgnoresLinks() {
        val shader = temp.newFolder("450")
        val foz = File(shader, "fozpipelinesv6").apply { mkdirs() }
        val archive = File(foz, "steam_pipeline_cache.foz").apply { writeBytes(byteArrayOf(1)) }
        val env = mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "1")
        val a = ShaderPrecompManager.Driver(emptyMap(), "a")
        val first = ShaderPrecompManager.stamp(a, env, shader, listOf(archive))
        assertEquals(first, ShaderPrecompManager.stamp(a, env + ("VK_DRIVER_FILES" to "/x"), shader, listOf(archive)))
        val storage = mapOf(
            "MESA_DISK_CACHE_READ_ONLY_FOZ_DBS" to "steam_cache,steam_precompiled", "MESA_GLSL_CACHE_DIR" to "/other",
            "MESA_GLSL_CACHE_MAX_SIZE" to "5G", "MESA_SHADER_CACHE_MAX_SIZE" to "5G",
        )
        assertEquals(first, ShaderPrecompManager.stamp(a, env + storage, shader, listOf(archive)))
        assertTrue(first != ShaderPrecompManager.stamp(ShaderPrecompManager.Driver(emptyMap(), "b"), env, shader, listOf(archive)))
        archive.writeBytes(byteArrayOf(1, 2))
        assertTrue(first != ShaderPrecompManager.stamp(a, env, shader, listOf(archive)))

        ShaderPrecompManager.writeStamp(shader, first)
        assertEquals(first, ShaderPrecompManager.readStamp(shader))
        val other = temp.newFolder("451")
        val outside = temp.newFile("outside-stamp").apply { writeText("keep") }
        Files.createSymbolicLink(File(other, ShaderPrecompManager.STAMP_FILE).toPath(), outside.toPath())
        assertEquals("", ShaderPrecompManager.readStamp(other))
        ShaderPrecompManager.writeStamp(other, first)
        assertEquals("keep", outside.readText())
    }

    @Test fun onlyMixedRecordingsNeedTheProfileSelectionRetry() {
        val shader = temp.newFolder("mixed")
        val foz = File(shader, "fozpipelinesv6").apply { mkdirs() }
        val download = File(foz, "steam_pipeline_cache.foz")
        val layouts = File(foz, "layouts.foz")
        val flat = File(foz, "steamapprun_pipeline_cache.abc.1.foz")
        val bucket = File(foz, "steamapprun_pipeline_cache.abc").apply { mkdirs() }
        val nested = File(bucket, "steamapp_pipeline_cache.foz")
        val driver = ShaderPrecompManager.Driver(emptyMap(), "driver")
        fun stamp(vararg files: File) = ShaderPrecompManager.stamp(driver, emptyMap(), shader, files.toList())
        val original = stamp(download).lineSequence().first()
        assertEquals(original, stamp(download, layouts).lineSequence().first())
        for (recording in listOf(flat, nested)) {
            assertEquals(original, stamp(recording).lineSequence().first())
            val mixed = stamp(download, recording)
            val old = original + mixed.substring(mixed.indexOf('\n'))
            val both = listOf(download, recording)
            assertEquals(both, ShaderPrecompManager.pendingArchives(old, mixed, shader, both))
            assertTrue(ShaderPrecompManager.pendingArchives(mixed, mixed, shader, both).isEmpty())
        }
    }

    @Test fun playingAddsOnlyItsNewRecordingsAndDriverChangesPrepareEverything() {
        val shader = temp.newFolder("1174180")
        val foz = File(shader, "fozpipelinesv6").apply { mkdirs() }
        val steam = File(foz, "steam_pipeline_cache.foz").apply { writeBytes(ByteArray(64)) }
        val run1 = File(foz, "steamapprun_pipeline_cache.abc.1.foz").apply { writeBytes(byteArrayOf(1)) }
        val env = mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "1")
        val a = ShaderPrecompManager.Driver(emptyMap(), "a")
        val done = ShaderPrecompManager.stamp(a, env, shader, listOf(steam, run1))
        assertEquals(listOf(steam, run1), ShaderPrecompManager.pendingArchives("", done, shader, listOf(steam, run1)))
        assertTrue(ShaderPrecompManager.pendingArchives(done, done, shader, listOf(steam, run1)).isEmpty())

        steam.setLastModified(steam.lastModified() + 60_000L)
        val run2 = File(foz, "steamapprun_pipeline_cache.abc.2.foz").apply { writeBytes(byteArrayOf(2)) }
        run1.writeBytes(byteArrayOf(1, 3))
        val now = listOf(steam, run1, run2)
        assertEquals(listOf(run1, run2), ShaderPrecompManager.pendingArchives(done, ShaderPrecompManager.stamp(a, env, shader, now), shader, now))

        val b = ShaderPrecompManager.Driver(emptyMap(), "b")
        assertEquals(now, ShaderPrecompManager.pendingArchives(done, ShaderPrecompManager.stamp(b, env, shader, now), shader, now))
        val tuned = ShaderPrecompManager.stamp(a, env + ("TU_DEBUG" to "x"), shader, now)
        assertEquals(now, ShaderPrecompManager.pendingArchives(done, tuned, shader, now))
    }

    @Test fun repeatedRecordingsKeepTheGameComplete() {
        val shader = temp.newFolder("700")
        val foz = File(shader, "fozpipelinesv6").apply { mkdirs() }
        fun put(dir: File, name: String, vararg entries: Pair<Int, Int>) =
            File(dir, name).also { foz("source-${dir.name}-$name", *entries).copyTo(it) }
        val env = mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "1")
        val driver = ShaderPrecompManager.Driver(emptyMap(), "driver")
        val steam = put(foz, "steam_pipeline_cache.foz", 5 to 24, 6 to 24, 7 to 10)
        val run1 = put(foz, "steamapprun_pipeline_cache.abc.1.foz", 5 to 24, 6 to 24)
        val hashes = put(foz, "replay_cache.foz", 5 to 24, 6 to 24, 7 to 10, 7 to 0)
        val done = ShaderPrecompManager.stamp(driver, env, shader, listOf(steam, run1))
        fun pending(vararg files: File, on: ShaderPrecompManager.Driver = driver, with: Map<String, String> = env): List<File> = listOf(steam, run1, *files).let {
            ShaderPrecompManager.pendingArchives(done, ShaderPrecompManager.stamp(on, with, shader, it), shader, it)
        }
        val repeat = put(foz, "steamapprun_pipeline_cache.abc.2.foz", 5 to 24, 6 to 24, 7 to 10)
        assertEquals(listOf(repeat), pending(repeat))
        val tried = ShaderPrecompManager.attempted(done, listOf(steam, run1, hashes))
        fun keep(list: String) = ShaderPrecompManager.writeStamp(shader, list, ShaderPrecompManager.ATTEMPTED_FILE)
        keep(tried)
        assertTrue(pending(repeat).isEmpty())
        val merged = put(File(foz, "steamapprun_pipeline_cache.def").apply { mkdirs() }, "steamapp_pipeline_cache.foz", 5 to 24, 6 to 24, 7 to 10)
        assertTrue(pending(merged).isEmpty())
        val fresh = put(foz, "steamapprun_pipeline_cache.abc.3.foz", 5 to 24, 6 to 24, 7 to 10, 7 to 10)
        assertEquals(listOf(repeat, fresh), pending(repeat, fresh))
        val dependency = put(foz, "steamapprun_pipeline_cache.abc.6.foz", 5 to 24, 6 to 24, 7 to 10, 5 to 24)
        assertEquals(listOf(dependency), pending(dependency))
        val cut = File(foz, "steamapprun_pipeline_cache.abc.4.foz").apply { writeBytes(repeat.readBytes().dropLast(1).toByteArray()) }
        assertEquals(listOf(cut), pending(cut))
        val download = put(foz, "steam_pipeline_cache_new.foz", 6 to 24)
        assertEquals(listOf(download), pending(download))
        assertEquals(listOf(steam, run1, repeat), pending(repeat, on = ShaderPrecompManager.Driver(emptyMap(), "other")))
        assertEquals(listOf(steam, run1, repeat), pending(repeat, with = env + ("TU_DEBUG" to "sysmem")))
        keep(tried.lines().dropLast(1).joinToString("\n"))
        assertEquals(listOf(repeat), pending(repeat))
        keep(tried.dropLast(1))
        assertEquals(listOf(repeat), pending(repeat))
        val otherDriver = ShaderPrecompManager.stamp(ShaderPrecompManager.Driver(emptyMap(), "other"), env, shader, listOf(steam, run1))
        keep(ShaderPrecompManager.attempted(otherDriver, listOf(steam, run1)))
        assertEquals(listOf(repeat), pending(repeat))
        keep(tried)
        assertTrue(pending(repeat).isEmpty())
        assertTrue(File(shader, ShaderPrecompManager.ATTEMPTED_FILE).delete())
        assertEquals(listOf(repeat), pending(repeat))
    }

    @Test fun gamesWithoutTheirOwnLaunchBorrowTheNewestSingleFileLaunch() {
        val old = temp.newFile("old.env").apply { writeText("MESA_DISK_CACHE_SINGLE_FILE=1\nTU_DEBUG=old\n"); setLastModified(1_000L) }
        val newer = temp.newFile("new.env").apply { writeText("MESA_DISK_CACHE_SINGLE_FILE=1\nTU_DEBUG=new\n"); setLastModified(2_000L) }
        val other = temp.newFile("other.env").apply { writeText("MESA_DISK_CACHE_DATABASE=1\n"); setLastModified(3_000L) }
        assertEquals("new", ShaderPrecompManager.fallbackEnv(listOf(old, other, newer, File(temp.root, "missing")))["TU_DEBUG"])
        assertTrue(ShaderPrecompManager.fallbackEnv(listOf(other)).isEmpty())
        val own = temp.newFile("own.env").apply { writeText("MESA_DISK_CACHE_SINGLE_FILE=1\nTU_DEBUG=own\nDROIDDECK_REPLAY_OWN_ONLY=1\n"); setLastModified(4_000L) }
        assertEquals("new", ShaderPrecompManager.fallbackEnv(listOf(old, newer, own))["TU_DEBUG"])
        assertTrue(ShaderPrecompManager.usesSingleFileCache(ShaderPrecompManager.readEnv(own)))
        assertEquals(setOf("MESA_DISK_CACHE_SINGLE_FILE", "TU_DEBUG"), ShaderPrecompManager.readEnv(own).keys)
    }

    private class Profile(val name: Int, val apiVersion: Int? = null, val deflate: Boolean = true, val padding: Int = 0)

    private val vulkan13 = (1 shl 22) or (3 shl 12)
    private val vulkan14 = (1 shl 22) or (4 shl 12) or 341

    private fun recordings(id: String) = File(temp.newFolder(id), "fozpipelinesv6").apply { mkdirs() }

    private fun File.put(path: String, profiles: List<Profile>, vararg entries: Pair<Int, Int>): File {
        val body = foz("$name-${parentFile!!.name}-${path.replace('/', '-')}", *entries)
        val out = java.io.ByteArrayOutputStream()
        out.write(body.readBytes().copyOf(16))
        for (profile in profiles) {
            val info = profile.apiVersion?.let { """"applicationInfo":{"applicationName":"game","apiVersion":$it},""" }.orEmpty()
            val json = """{"version":6,$info"physicalDeviceFeatures":{}${" ".repeat(profile.padding)}}""".toByteArray()
            val data = if (profile.deflate) java.io.ByteArrayOutputStream().also { raw -> java.util.zip.DeflaterOutputStream(raw).use { it.write(json) } }.toByteArray() else json
            out.write("%016x%08x%016x".format(0, 0, profile.name).toByteArray())
            out.write(java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(data.size).putInt(if (profile.deflate) 2 else 1).putInt(0).putInt(json.size).array())
            out.write(data)
        }
        out.write(body.readBytes().drop(16).toByteArray())
        return File(this, path).apply { parentFile!!.mkdirs(); writeBytes(out.toByteArray()) }
    }

    @Test fun recordingsMadeWithOtherDeviceFeaturesAreReplayedOnTheirOwn() {
        val foz = recordings("901")
        val download = foz.put("steam_pipeline_cache.foz", listOf(Profile(5, vulkan13)), 2 to 20, 7 to 10)
        val optionOn = foz.put("steamapprun_pipeline_cache.aaa/steamapp_pipeline_cache.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val optionOff = foz.put("steamapprun_pipeline_cache.bbb/steamapp_pipeline_cache.foz", listOf(Profile(11, vulkan13)), 6 to 24, 6 to 24, 6 to 24)
        val optionOffAgain = foz.put("steamapprun_pipeline_cache.bbb/steamapprun_pipeline_cache.bbb.1.foz", emptyList(), 7 to 10)
        val layouts = foz.put("steamapprun_pipeline_cache.ccc/steamapp_pipeline_cache.foz", listOf(Profile(12, vulkan13)), 2 to 20)

        assertEquals(
            listOf(listOf(download, optionOn, layouts), listOf(download, optionOff, optionOffAgain, layouts)),
            ShaderPrecompManager.replayPasses(listOf(download, optionOn, optionOff, optionOffAgain, layouts)),
        )
    }

    @Test fun recordingsWithOneDeviceProfileStayInOnePass() {
        val foz = recordings("902")
        val download = foz.put("steam_pipeline_cache.foz", listOf(Profile(5, vulkan13), Profile(90, vulkan14)), 7 to 10)
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val second = foz.put("steamapprun_pipeline_cache.aaa.2.foz", listOf(Profile(10, vulkan13)), 6 to 24, 7 to 10)
        for (inputs in listOf(listOf(download), listOf(first), listOf(download, first), listOf(download, first, second)))
            assertEquals(listOf(inputs), ShaderPrecompManager.replayPasses(inputs))
        assertEquals(listOf(emptyList<File>()), ShaderPrecompManager.replayPasses(emptyList()))
    }

    @Test fun aRecordingIsAlsoReplayedAloneWhenTheDownloadSelectsTheDevice() {
        val downloads = listOf(Profile(5, vulkan14), Profile(5, vulkan14, deflate = false), Profile(5), Profile(5, vulkan13 or (1 shl 29)))
        for ((index, selects) in downloads.withIndex()) {
            val foz = recordings("${910 + index}")
            val recording = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
            val plain = foz.put("other.foz", listOf(Profile(11, vulkan13)), 7 to 10)
            val download = foz.put("steam_pipeline_cache.foz", listOf(selects), 7 to 10)
            assertEquals(
                listOf(listOf(download, plain, recording), listOf(plain, recording)),
                ShaderPrecompManager.replayPasses(listOf(download, plain, recording)),
            )
        }
    }

    @Test fun applicationDataThatUnpacksToTooMuchHasNoVersion() {
        val foz = recordings("905")
        fun versions(name: String, padding: Int) =
            ShaderPrecompManager.applications(foz.put(name, listOf(Profile(10, vulkan13, padding = padding)), 6 to 24)).map { it.version }
        assertEquals(listOf(vulkan13 ushr 12), versions("large.foz", 512 shl 10))
        assertEquals(listOf(0), versions("huge.foz", 2 shl 20))
    }

    @Test fun aRecordingWithoutPipelinesNeverSelectsTheDevice() {
        val foz = recordings("904")
        val desktop = foz.put("steamapprun_pipeline_cache.ddd.1.foz", listOf(Profile(1, vulkan14)), 3 to 16)
        val download = foz.put("steam_pipeline_cache.foz", listOf(Profile(5, vulkan13)), 7 to 10)
        val recording = foz.put("steamapprun_pipeline_cache.aaa/steamapp_pipeline_cache.foz", listOf(Profile(10, vulkan13)), 6 to 24)

        assertEquals(listOf(listOf(recording)), ShaderPrecompManager.replayPasses(listOf(recording, desktop)))
        assertEquals(listOf(listOf(download, recording)), ShaderPrecompManager.replayPasses(listOf(download, recording, desktop)))
    }

    private fun released(stamp: String) = stamp.lines().filter { it !in setOf("replay-passes-1", "replay-counts-1") }.joinToString("\n")

    @Test fun onlyGamesReplayedOnTheWrongDeviceArePreparedAgain() {
        val foz = recordings("906")
        val shader = foz.parentFile!!
        val download = foz.put("steam_pipeline_cache.foz", listOf(Profile(5, vulkan13)), 7 to 10)
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val again = foz.put("steamapprun_pipeline_cache.aaa.2.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val other = foz.put("steamapprun_pipeline_cache.bbb.1.foz", listOf(Profile(11, vulkan13)), 6 to 24)
        val desktop = foz.put("steamapprun_pipeline_cache.ddd.1.foz", listOf(Profile(1, vulkan14)), 3 to 16)
        fun pending(archives: List<File>, old: Boolean): List<File> {
            val stamp = ShaderPrecompManager.stamp(ShaderPrecompManager.Driver(emptyMap(), "driver"), emptyMap(), shader, archives)
            return ShaderPrecompManager.pendingArchives(if (old) released(stamp) else stamp, stamp, shader, archives)
        }

        for (archives in listOf(listOf(download), listOf(first), listOf(download, first), listOf(download, first, again)))
            assertEquals(emptyList<File>(), pending(archives, old = true))
        for (archives in listOf(listOf(download, first, other), listOf(first, desktop))) {
            assertEquals(archives, pending(archives, old = true))
            assertEquals(emptyList<File>(), pending(archives, old = false))
        }
    }

    @Test fun knownPipelinesRecordedForAnotherDeviceArePreparedAgain() {
        val foz = recordings("907")
        val shader = foz.parentFile!!
        val driver = ShaderPrecompManager.Driver(emptyMap(), "driver")
        fun stamp(archives: List<File>) = ShaderPrecompManager.stamp(driver, emptyMap(), shader, archives)
        val download = foz.put("steam_pipeline_cache.foz", listOf(Profile(5, vulkan13)), 7 to 10)
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val done = stamp(listOf(download, first))
        ShaderPrecompManager.writeStamp(shader, ShaderPrecompManager.attempted(done, listOf(download, first)), ShaderPrecompManager.ATTEMPTED_FILE)
        val again = foz.put("steamapprun_pipeline_cache.aaa.2.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val other = foz.put("steamapprun_pipeline_cache.bbb.1.foz", listOf(Profile(11, vulkan13)), 6 to 24)

        assertEquals(emptyList<File>(), ShaderPrecompManager.pendingArchives(done, stamp(listOf(download, first, again)), shader, listOf(download, first, again)))
        assertEquals(listOf(other), ShaderPrecompManager.pendingArchives(done, stamp(listOf(download, first, other)), shader, listOf(download, first, other)))
    }

    @Test fun knownPipelinesAndDevicesInANewCombinationArePreparedAgain() {
        val foz = recordings("908")
        val shader = foz.parentFile!!
        val driver = ShaderPrecompManager.Driver(emptyMap(), "driver")
        fun stamp(archives: List<File>) = ShaderPrecompManager.stamp(driver, emptyMap(), shader, archives)
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val second = foz.put("steamapprun_pipeline_cache.bbb.1.foz", listOf(Profile(11, vulkan13)), 6 to 24, 7 to 10)
        val done = stamp(listOf(first, second))
        ShaderPrecompManager.writeStamp(shader, ShaderPrecompManager.attempted(done, listOf(first, second)), ShaderPrecompManager.ATTEMPTED_FILE)
        fun pending(added: File) = listOf(first, second, added).let { ShaderPrecompManager.pendingArchives(done, stamp(it), shader, it) }

        val crossed = foz.put("steamapprun_pipeline_cache.aaa.2.foz", listOf(Profile(10, vulkan13)), 6 to 24, 7 to 10)
        assertEquals(listOf(crossed), pending(crossed))
        val repeated = foz.put("steamapprun_pipeline_cache.bbb.2.foz", listOf(Profile(11, vulkan13)), 6 to 24, 7 to 10)
        assertEquals(emptyList<File>(), pending(repeated))
        val all = listOf(first, second, crossed)
        val tried = stamp(all)
        ShaderPrecompManager.writeStamp(shader, ShaderPrecompManager.attempted(tried, all), ShaderPrecompManager.ATTEMPTED_FILE)
        val crossedAgain = foz.put("steamapprun_pipeline_cache.aaa.3.foz", listOf(Profile(10, vulkan13)), 6 to 24, 7 to 10)
        assertEquals(emptyList<File>(), (all + crossedAgain).let { ShaderPrecompManager.pendingArchives(tried, stamp(it), shader, it) })
    }

    @Test fun everyDeviceProfileKeepsItsOwnListOfReplayedPipelines() {
        val foz = recordings("909")
        val download = foz.put("steam_pipeline_cache.foz", listOf(Profile(5, vulkan14)), 7 to 10)
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val again = foz.put("steamapprun_pipeline_cache.aaa.2.foz", listOf(Profile(10, vulkan13)), 7 to 10)
        val second = foz.put("steamapprun_pipeline_cache.bbb.1.foz", listOf(Profile(11, vulkan13)), 6 to 24)
        val profile = ShaderPrecompManager.passProfile(listOf(first))

        assertEquals(profile, ShaderPrecompManager.passProfile(listOf(first, again)))
        assertEquals(3, setOf(profile, ShaderPrecompManager.passProfile(listOf(second)), ShaderPrecompManager.passProfile(listOf(download, first))).size)
        assertEquals(ShaderPrecompManager.passProfile(listOf(download)), ShaderPrecompManager.passProfile(listOf(download, first)))
    }

    @Test fun theSamePipelineUnderTwoDevicesIsReplayedAgainstTwoLists() {
        val foz = recordings("920")
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val second = foz.put("steamapprun_pipeline_cache.bbb.1.foz", listOf(Profile(11, vulkan13)), 6 to 24)
        val passes = ShaderPrecompManager.replayPasses(listOf(first, second))
        assertEquals(listOf(listOf(first), listOf(second)), passes)
        assertEquals(2, passes.map { ShaderPrecompManager.replayedFile(it) }.toSet().size)
    }

    @Test fun theOldSharedListIsKeptOnlyWhenNothingChanges() {
        val foz = recordings("921")
        val first = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), 6 to 24)
        val second = foz.put("steamapprun_pipeline_cache.bbb.1.foz", listOf(Profile(11, vulkan13)), 6 to 24)
        fun adopt(cache: File, inputs: List<File>): List<String> {
            File(cache, "droiddeck-replayed.0123.foz").writeText("old")
            File(cache, "foz_cache.foz").writeText("compiled")
            ShaderPrecompManager.adoptReplayed(cache, ShaderPrecompManager.replayPasses(inputs), inputs)
            return cache.list()!!.sorted()
        }

        val own = ShaderPrecompManager.replayedFile(listOf(first))
        val one = temp.newFolder("one")
        assertEquals(listOf("$own.0123.foz", "foz_cache.foz"), adopt(one, listOf(first)))
        assertEquals("old", File(one, "$own.0123.foz").readText())
        File(one, "$own.0123.foz").writeText("newer")
        assertEquals(listOf("$own.0123.foz", "foz_cache.foz"), adopt(one, listOf(first)))
        assertEquals("newer", File(one, "$own.0123.foz").readText())
        assertEquals(listOf("foz_cache.foz"), adopt(temp.newFolder("two"), listOf(first, second)))
    }

    @Test fun progressKeepsTheOffsetOfItsOwnPass() {
        var finished = 0
        val first = ShaderPrecompManager.passProgress(finished, 100, 100, 100, 7L)
        finished += 100
        val second = ShaderPrecompManager.passProgress(finished, 40, 100, 0, 8L)
        val state = ShaderPrecompManager.UiState()
        assertEquals(100 to 200, first(state).let { it.pipelinesDone to it.pipelinesTotal })
        assertEquals(140 to 200, second(state).let { it.pipelinesDone to it.pipelinesTotal })
    }

    @Test fun pipelinesOfEveryPassAreCountedUpFront() {
        val foz = recordings("905")
        val one = foz.put("a.foz", listOf(Profile(1, vulkan13)), 6 to 24, 7 to 10, 2 to 20)
        val two = foz.put("b.foz", listOf(Profile(1, vulkan13)), 6 to 30, 7 to 10, 7 to 11)
        assertEquals(2, ShaderPrecompManager.pipelineTotal(listOf(one)))
        assertEquals(3, ShaderPrecompManager.pipelineTotal(listOf(one, two)))
    }

    @Test fun aPassWhoseUnsupportedPipelinesWereSkippedIsComplete() {
        assertTrue(ShaderPrecompManager.replayDone(ShaderPrecompManager.passesResult(listOf(0, 0)), "", "stamp"))
        assertFalse(ShaderPrecompManager.replayDone(ShaderPrecompManager.passesResult(listOf(0, 1)), "", "stamp"))
    }

    @Test fun aGameIsCompleteOnlyWhenEveryPassIs() {
        val partial = ShaderPrecompManager.PARTIAL_EXIT
        assertEquals(0, ShaderPrecompManager.passesResult(listOf(0, 0)))
        assertEquals(partial, ShaderPrecompManager.passesResult(listOf(0, partial)))
        assertEquals(1, ShaderPrecompManager.passesResult(listOf(partial, 1, 0)))
    }

    @Test fun finalReplayCountsDecideWhetherMostPipelinesWereSkipped() {
        fun counts(vararg lines: String) = lines.mapNotNull { ShaderPrecompManager.compiled(it) }.fold(ShaderPrecompManager.Compiled()) { sum, next -> sum + next }
        val refused = counts(
            "Fossilize INFO:  Progress report:",
            "Fossilize INFO:    Parsed graphics 4324 / 4324, failed 0, cached 0",
            "Fossilize INFO:    Compile graphics 3 / 4324, skipped 4321, cached 0",
            "Fossilize INFO:    Compile compute 17 / 934, skipped 917, cached 0",
            "Fossilize INFO:    Compile raytracing 0 / 0, skipped 0, cached 0",
            "Fossilize INFO: Pipelines 5258 / 5258",
        )
        assertEquals(ShaderPrecompManager.Compiled(20, 5238), refused)
        assertTrue(refused.mostlySkipped)
        assertFalse(counts("Compile graphics 8 / 14, skipped 6, cached 0").mostlySkipped)
        assertFalse(counts("Compile graphics 0 / 10, skipped 1, cached 9").mostlySkipped)
        assertFalse(counts("Compile graphics 6665 / 9793, skipped 0, cached 0").mostlySkipped)
        assertFalse(counts("Pipelines 5 / 10").mostlySkipped)
    }

    @Test fun gamesWithMostPipelinesSkippedArePreparedAgain() {
        val foz = recordings("908")
        val shader = foz.parentFile!!
        val driver = ShaderPrecompManager.Driver(emptyMap(), "driver")
        val recording = foz.put("steamapprun_pipeline_cache.aaa.1.foz", listOf(Profile(10, vulkan13)), *(1..10).map { 6 to 100 + it }.toTypedArray())
        val archives = listOf(recording)
        val stamp = ShaderPrecompManager.stamp(driver, emptyMap(), shader, archives)
        val old = stamp.lines().filter { it != "replay-counts-1" }.joinToString("\n")
        val pipelines = ArrayList<String>()
        java.io.RandomAccessFile(recording, "r").use { file ->
            val name = ByteArray(40)
            val header = ByteArray(16)
            file.seek(16)
            while (file.filePointer < file.length()) {
                file.readFully(name)
                file.readFully(header)
                file.seek(file.filePointer + java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
                if (String(name, 16, 8) == "00000006") pipelines += String(name)
            }
        }
        assertEquals(10, pipelines.size)
        val cache = File(shader, "mesa_shader_cache_sf").apply { mkdirs() }
        fun list(driverId: String, names: List<String>) {
            val out = java.io.ByteArrayOutputStream()
            out.write(recording.readBytes().copyOf(16))
            names.forEach { out.write(it.toByteArray()); out.write(ByteArray(16)) }
            File(cache, "${ShaderPrecompManager.replayedFile(archives)}.$driverId").writeBytes(out.toByteArray())
        }
        fun pending(stored: String) = ShaderPrecompManager.pendingArchives(stored, stamp, shader, archives)

        assertEquals(emptyList<File>(), pending(old))
        list("aa", pipelines.take(4))
        assertEquals(archives, pending(old))
        assertEquals(emptyList<File>(), pending(stamp))
        list("aa", pipelines.take(5))
        assertEquals(emptyList<File>(), pending(old))
        list("aa", pipelines.take(1) + pipelines.map { it.dropLast(4) + "ffff" })
        assertEquals(archives, pending(old))
        list("bb", pipelines)
        assertEquals(emptyList<File>(), pending(old))

        fun lists() = cache.listFiles().orEmpty()
        val one = "ade9f79f98970c8a5b29306bd772266a"
        val two = "bde9f79f98970c8a5b29306bd772266a"
        lists().forEach { it.delete() }
        listOf(0..2, 3..5, 6..7, 8..9).forEachIndexed { index, part -> list("$one.${index + 1}.foz", pipelines.slice(part)) }
        assertEquals(emptyList<File>(), pending(old))
        lists().forEach { it.delete() }
        repeat(4) { list("$one.${it + 1}.foz", pipelines.take(4)) }
        assertEquals(archives, pending(old))
        lists().forEach { it.delete() }
        list("$one.1.foz", pipelines.take(4))
        list("$two.1.foz", pipelines.takeLast(4))
        assertEquals(archives, pending(old))
        list("$one.foz", pipelines.slice(4..4))
        assertEquals(emptyList<File>(), pending(old))
        lists().forEach { it.delete() }
        list("aa", pipelines.take(4))
        list("bb", pipelines.takeLast(4))
        assertEquals(archives, pending(old))
    }

    @Test fun completenessIsJudgedAgainForOtherRecordings() {
        val foz = recordings("910")
        val shader = foz.parentFile!!
        fun put(name: String, vararg entries: Pair<Int, Int>) = File(foz, name).also { foz("source-910-$name", *entries).copyTo(it) }
        val gone = put("steamapprun_pipeline_cache.aaa.1.foz", *(1..10).map { 6 to 100 + it }.toTypedArray())
        val kept = put("steamapprun_pipeline_cache.aaa.2.foz", 7 to 10, 7 to 10)
        val both = listOf(gone, kept)
        val old = "old\nreplay-passes-1"
        val cache = File(shader, "mesa_shader_cache_sf").apply { mkdirs() }
        kept.copyTo(File(cache, "${ShaderPrecompManager.replayedFile(both)}.ade9f79f98970c8a5b29306bd772266a.1.foz"))
        assertTrue(ShaderPrecompManager.mostlySkipped(shader, old, listOf(both)))
        assertFalse(ShaderPrecompManager.mostlySkipped(shader, old, listOf(listOf(kept))))
    }

    @Test fun aReplayWithoutFinalCountsIsCheckedAgainLater() {
        val stamp = "id\nreplay-passes-1\nreplay-counts-1"
        assertEquals(stamp, ShaderPrecompManager.preparedStamp(stamp, counted = true))
        assertEquals("id\nreplay-passes-1", ShaderPrecompManager.preparedStamp(stamp, counted = false))
    }

    @Test fun currentFailuresAndRefusedGamesAreShownTogether() {
        fun game(name: String, refused: Boolean) = ShaderPrecompManager.Game(name, name, temp.root, emptyList(), emptyMap(), refused = refused)
        val ready = listOf(game("A", true), game("B", false), game("C", true))
        assertEquals("B, A, C", ShaderPrecompManager.failedNames(listOf("B"), ready))
        assertEquals("C, A", ShaderPrecompManager.failedNames(listOf("C"), ready))
        assertEquals("A, C", ShaderPrecompManager.failedNames(emptyList(), ready))
        assertEquals(null, ShaderPrecompManager.failedNames(emptyList(), listOf(game("B", false))))
    }

    @Test fun aRefusalThatNoLongerHoldsStopsShowingWhileAFailedRunStays() {
        fun game(name: String, refused: Boolean) = ShaderPrecompManager.Game(name, name, temp.root, emptyList(), emptyMap(), refused = refused)
        val idle = ShaderPrecompManager.UiState(failed = "B, A")
        assertEquals("B, A", ShaderPrecompManager.shownFailures(idle, listOf("B"), listOf(game("A", true), game("B", false))))
        assertEquals("B", ShaderPrecompManager.shownFailures(idle, listOf("B"), listOf(game("A", false), game("B", false))))
        assertEquals(null, ShaderPrecompManager.shownFailures(idle, emptyList(), listOf(game("A", false))))
        val running = ShaderPrecompManager.UiState(running = "B")
        assertEquals(null, ShaderPrecompManager.shownFailures(running, listOf("B"), listOf(game("A", true))))
    }

    @Test fun aLaterSuccessfulReplayDropsTheRefusal() {
        val shader = recordings("912").parentFile!!
        ShaderPrecompManager.dropRefusal(shader)
        ShaderPrecompManager.writeStamp(shader, "refused", ShaderPrecompManager.REFUSED_FILE)
        ShaderPrecompManager.dropRefusal(shader)
        assertEquals("", ShaderPrecompManager.readStamp(shader, ShaderPrecompManager.REFUSED_FILE))
        assertFalse(File(shader, ShaderPrecompManager.REFUSED_FILE).exists())
    }

    @Test fun refusedRecordingsAreOfferedAgainOnlyWhenSomethingChanged() {
        val foz = recordings("909")
        val shader = foz.parentFile!!
        val env = mapOf("MESA_DISK_CACHE_SINGLE_FILE" to "1")
        val driver = ShaderPrecompManager.Driver(emptyMap(), "driver")
        fun put(name: String, vararg entries: Pair<Int, Int>) = File(foz, name).also { foz("source-909-$name", *entries).copyTo(it) }
        val tried = listOf(
            put("steamapprun_pipeline_cache.abc.1.foz", 5 to 24, 6 to 24, 7 to 10),
            put("steamapprun_pipeline_cache.abc.2.foz", 5 to 24, 6 to 24),
        )
        fun stamp(files: List<File>, on: ShaderPrecompManager.Driver = driver, with: Map<String, String> = env) =
            ShaderPrecompManager.stamp(on, with, shader, files)
        val done = stamp(tried)
        val record = ShaderPrecompManager.refusal(done, ShaderPrecompManager.attempted(done, tried), "replayer", ShaderPrecompManager.Compiled(20, 5238))
        ShaderPrecompManager.writeStamp(shader, record, ShaderPrecompManager.REFUSED_FILE)
        assertTrue("skipped=5238/5258" in record.lines())
        fun game(
            vararg added: File, on: ShaderPrecompManager.Driver = driver, with: Map<String, String> = env, replayer: String = "replayer", base: List<File> = tried,
        ): ShaderPrecompManager.Game {
            val files = base + added
            val now = stamp(files, on, with)
            val stored = ShaderPrecompManager.readStamp(shader, ShaderPrecompManager.REFUSED_FILE)
            val pending = ShaderPrecompManager.pendingArchives(ShaderPrecompManager.readStamp(shader), now, shader, files)
            return ShaderPrecompManager.Game("909", "game", shader, files, with, now, pending, ShaderPrecompManager.refused(stored, now, { replayer }, shader, files))
        }
        fun offered(game: ShaderPrecompManager.Game) = ShaderPrecompManager.toPrepare(listOf(game)).isNotEmpty()

        assertFalse(game().prepared)
        assertFalse(offered(game()))
        assertTrue(offered(game(on = ShaderPrecompManager.Driver(emptyMap(), "other"))))
        assertTrue(offered(game(replayer = "newer")))
        assertTrue(offered(game(base = tried.drop(1))))
        assertTrue(offered(game(base = tried.dropLast(1))))
        assertTrue(offered(game(with = env + ("TU_DEBUG" to "sysmem"))))
        val repeat = put("steamapprun_pipeline_cache.abc.3.foz", 5 to 24, 6 to 24, 7 to 10)
        assertFalse(offered(game(repeat)))
        val fresh = put("steamapprun_pipeline_cache.abc.4.foz", 5 to 24, 6 to 24, 7 to 10, 7 to 10)
        assertTrue(offered(game(repeat, fresh)))
        assertFalse(offered(game(repeat)))
        assertTrue(offered(game(put("steamapprun_pipeline_cache.abc.5.foz", 3 to 24))))
        val download = put("steam_pipeline_cache.foz", 6 to 24)
        assertTrue(offered(game(download)))
        assertTrue(File(shader, ShaderPrecompManager.REFUSED_FILE).delete())
        assertTrue(offered(game()))
    }

    @Test fun aKilledReplayIsNeverStoredAsARefusal() {
        val killed = 137
        val partial = ShaderPrecompManager.PARTIAL_EXIT
        for (skipped in listOf(false, true)) {
            assertEquals(ShaderPrecompManager.Outcome.FAILED, ShaderPrecompManager.outcome(killed, "s", "s", skipped))
            assertEquals(ShaderPrecompManager.Outcome.PARTIAL, ShaderPrecompManager.outcome(partial, "", "s", skipped))
        }
        assertEquals(ShaderPrecompManager.Outcome.REFUSED, ShaderPrecompManager.outcome(partial, "s", "s", true))
        assertEquals(ShaderPrecompManager.Outcome.REFUSED, ShaderPrecompManager.outcome(0, "", "s", true))
        assertEquals(ShaderPrecompManager.Outcome.PREPARED, ShaderPrecompManager.outcome(0, "", "s", false))
    }
}
