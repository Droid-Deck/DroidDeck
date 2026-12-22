package com.droiddeck.launcher.stores.gog

import java.io.File
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GogGameExeTest {
    private fun withFolder(block: (File) -> Unit) {
        val root = kotlin.io.path.createTempDirectory("gog-exe").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun File.exe(path: String, size: Int = 1024) {
        val file = File(this, path)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(size))
    }

    // #680: Blood Omen installs dxconfig.exe next to kain.exe, and the config tool won.
    @Test fun theGameExecutableWinsOverTheConfigToolInTheSameFolder() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("kain.exe", 4096)
            assertEquals("kain.exe", GogDownloadManager.pickExe(root, null, null, "Blood Omen: Legacy of Kain"))
        }
    }

    @Test fun aConfigToolInTheGameFolderIsNeverTheFoundExecutable() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("bin/kain.exe", 4096)
            assertEquals("bin/kain.exe", GogDownloadManager.pickExe(root, null, null, "Blood Omen: Legacy of Kain"))
        }
    }

    @Test fun theLauncherInTheGameRootLosesToTheGameExecutable() {
        withFolder { root ->
            root.exe("Launcher.exe")
            root.exe("bin/witcher2.exe", 4096)
            assertEquals(
                "bin/witcher2.exe",
                GogDownloadManager.pickExe(root, null, null, "The Witcher 2: Assassins of Kings Enhanced Edition"),
            )
        }
    }

    @Test fun theInstallerHintWinsOverTheSearch() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("bin/game.exe", 4096)
            assertEquals("bin/game.exe", GogDownloadManager.pickExe(root, null, "bin/game.exe", "Blood Omen: Legacy of Kain"))
        }
    }

    @Test fun aFolderWithoutAGameExecutableYieldsNoPath() {
        withFolder { root ->
            root.exe("redist/vcredist_x64.exe")
            assertEquals("", GogDownloadManager.pickExe(root, null, null, "Blood Omen: Legacy of Kain"))
        }
    }

    @Test fun theManifestsGameTaskIsTheExecutable() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("bin/omen.exe", 4096)
            File(root, "goggame-1207659641.info").writeText(
                """{"gameId":"1207659641","playTasks":[
                    {"category":"tool","path":"dxconfig.exe","type":"FileTask"},
                    {"category":"game","isPrimary":true,"path":"bin\\omen.exe","type":"FileTask"},
                    {"category":"document","path":"manual.pdf","type":"FileTask"}
                ]}""",
            )
            assertEquals("bin/omen.exe", GogDownloadManager.pickExe(root, "1207659641", null, "Blood Omen: Legacy of Kain"))
        }
    }

    @Test fun aManifestWithOnlyAToolTaskLeavesTheSearchInCharge() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("kain.exe", 4096)
            File(root, "goggame-1207659641.info")
                .writeText("""{"playTasks":[{"category":"tool","path":"dxconfig.exe","type":"FileTask"}]}""")
            assertEquals("kain.exe", GogDownloadManager.pickExe(root, null, null, "Blood Omen: Legacy of Kain"))
        }
    }

    @Test fun aManifestPathOutsideTheGameFolderIsIgnored() {
        withFolder { root ->
            root.exe("kain.exe", 4096)
            val outside = File(root.parentFile, "outside-${System.nanoTime()}.exe").apply { writeBytes(ByteArray(8)) }
            try {
                File(root, "goggame-1207659641.info").writeText(
                    """{"playTasks":[{"category":"game","isPrimary":true,"path":"../${outside.name}","type":"FileTask"}]}""",
                )
                assertEquals("kain.exe", GogDownloadManager.pickExe(root, null, null, "Blood Omen: Legacy of Kain"))
            } finally {
                outside.delete()
            }
        }
    }

    @Test fun aPrimaryLauncherTaskIsTheGameOfLauncherGames() {
        withFolder { root ->
            root.exe("run.exe")
            root.exe("game.exe", 4096)
            File(root, "goggame-7.info").writeText(
                """{"playTasks":[
                    {"category":"launcher","isPrimary":true,"path":"run.exe","type":"FileTask"},
                    {"category":"game","path":"game.exe","type":"FileTask"}
                ]}""",
            )
            assertEquals("run.exe", GogDownloadManager.pickExe(root, "7", null, "Some Game"))
        }
    }

    @Test fun aPrimaryGameTaskBeatsAPrimaryLauncherTask() {
        withFolder { root ->
            root.exe("run.exe")
            root.exe("game.exe", 4096)
            File(root, "goggame-7.info").writeText(
                """{"playTasks":[
                    {"category":"launcher","isPrimary":true,"path":"run.exe","type":"FileTask"},
                    {"category":"game","isPrimary":true,"path":"game.exe","type":"FileTask"}
                ]}""",
            )
            assertEquals("game.exe", GogDownloadManager.pickExe(root, "7", null, "Some Game"))
        }
    }

    @Test fun theProductsOwnManifestDecidesOverADlcManifest() {
        withFolder { root ->
            root.exe("base.exe")
            root.exe("dlc.exe", 4096)
            File(root, "goggame-7.info")
                .writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"base.exe","type":"FileTask"}]}""")
            File(root, "goggame-9.info")
                .writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"dlc.exe","type":"FileTask"}]}""")
            assertEquals("base.exe", GogDownloadManager.pickExe(root, "7", null, "Some Game"))
        }
    }

    @Test fun aDlcManifestSuppliesTheGameWhenTheProductsOwnHasNone() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("dlc.exe", 4096)
            File(root, "goggame-7.info")
                .writeText("""{"playTasks":[{"category":"tool","path":"dxconfig.exe","type":"FileTask"}]}""")
            File(root, "goggame-9.info")
                .writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"dlc.exe","type":"FileTask"}]}""")
            assertEquals("dlc.exe", GogDownloadManager.pickExe(root, "7", null, "Some Game"))
        }
    }

    @Test fun theManifestBeatsTheInstallerHint() {
        withFolder { root ->
            root.exe("dxconfig.exe")
            root.exe("kain.exe", 4096)
            File(root, "goggame-7.info")
                .writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"kain.exe","type":"FileTask"}]}""")
            assertEquals(
                "kain.exe",
                GogDownloadManager.pickExe(root, "7", "dxconfig.exe", "Blood Omen: Legacy of Kain"),
            )
        }
    }

    // #694: the GOG build's temp executable is its Galaxy support installer, not the game.
    @Test
    fun theGalaxySupportInstallerIsNeverTheGame() {
        withFolder { root ->
            root.exe("galaxy_the_witcher_enhanced_edition_2.1.0.15.exe", 1_300_000)
            root.exe("launcher.exe")
            root.exe("register.exe")
            root.exe("System/witcher.exe", 4096)
            assertEquals(
                "System/witcher.exe",
                GogDownloadManager.pickExe(
                    root,
                    "1207658924",
                    "galaxy_the_witcher_enhanced_edition_2.1.0.15.exe",
                    "The Witcher: Enhanced Edition",
                ),
            )
        }
    }

    @Test
    fun aManifestThatNamesTheGalaxySupportInstallerIsIgnored() {
        withFolder { root ->
            root.exe("galaxy_the_witcher_enhanced_edition_2.1.0.15.exe", 1_300_000)
            root.exe("System/witcher.exe", 4096)
            File(root, "goggame-1207658924.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"galaxy_the_witcher_enhanced_edition_2.1.0.15.exe","type":"FileTask"}]}""",
            )
            assertEquals(
                "System/witcher.exe",
                GogDownloadManager.pickExe(root, "1207658924", null, "The Witcher: Enhanced Edition"),
            )
        }
    }

    // GOG's own sample manifest files the Configuration Tool as a non-primary launcher task.
    @Test
    fun aNonPrimaryLauncherTaskIsNotTheGame() {
        withFolder { root ->
            root.exe("Config2_DX9.exe")
            root.exe("ed6_win2_DX9.exe", 4096)
            File(root, "goggame-1207658924.info").writeText(
                """{"playTasks":[
                    {"category":"launcher","name":"Configuration Tool","path":"Config2_DX9.exe","type":"FileTask"},
                    {"category":"game","path":"ed6_win2_DX9.exe","type":"FileTask"}
                ]}""",
            )
            assertEquals(
                "ed6_win2_DX9.exe",
                GogDownloadManager.pickExe(root, "1207658924", null, "The Legend of Heroes: Trails in the Sky SC"),
            )
        }
    }

    @Test
    fun aLoneNonPrimaryLauncherLeavesTheSearchInCharge() {
        withFolder { root ->
            root.exe("Config2_DX9.exe")
            root.exe("ed6_win2_DX9.exe", 4096)
            File(root, "goggame-1207658924.info").writeText(
                """{"playTasks":[{"category":"launcher","path":"Config2_DX9.exe","type":"FileTask"}]}""",
            )
            assertEquals(
                "ed6_win2_DX9.exe",
                GogDownloadManager.pickExe(root, "1207658924", null, "The Legend of Heroes: Trails in the Sky SC"),
            )
        }
    }

    @Test
    fun theSupportInstallerHintIsSkippedWhateverItsFolder() {
        withFolder { root ->
            root.exe("support/galaxy_setup.exe", 1_300_000)
            root.exe("System/witcher.exe", 4096)
            assertEquals(
                "System/witcher.exe",
                GogDownloadManager.pickExe(
                    root,
                    "1207658924",
                    "support/galaxy_setup.exe",
                    "The Witcher: Enhanced Edition",
                ),
            )
            assertEquals(
                "System/witcher.exe",
                GogDownloadManager.pickExe(
                    root,
                    "1207658924",
                    "support\\galaxy_setup.exe",
                    "The Witcher: Enhanced Edition",
                ),
            )
        }
    }

    @Test
    fun anInstallerHintOutsideTheGameFolderIsIgnored() {
        withFolder { root ->
            root.exe("game.exe", 4096)
            val outside = File(root.parentFile, "outside-${System.nanoTime()}.exe").apply { writeBytes(ByteArray(8)) }
            try {
                assertEquals(
                    "game.exe",
                    GogDownloadManager.pickExe(root, "7", "../${outside.name}", "Some Game"),
                )
            } finally {
                outside.delete()
            }
        }
    }

    // GOG runs a task from the install root unless it declares a working directory.
    @Test
    fun aTaskWithoutAWorkingDirectoryRunsFromTheGameFolder() {
        withFolder { root ->
            root.exe("System/witcher.exe", 4096)
            File(root, "goggame-1207658924.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"System\\witcher.exe","type":"FileTask"}]}""",
            )
            val task = GogDownloadManager.pickTask(root, "1207658924", null, "The Witcher: Enhanced Edition")
            assertEquals("System/witcher.exe", task.path)
            assertEquals("", task.workDir)
        }
    }

    @Test
    fun aDeclaredWorkingDirectoryIsKept() {
        withFolder { root ->
            root.exe("bin/x64/game.exe", 4096)
            File(root, "goggame-7.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"bin\\x64\\game.exe","workingDir":"bin\\x64","type":"FileTask"}]}""",
            )
            val task = GogDownloadManager.pickTask(root, "7", null, "Some Game")
            assertEquals("bin/x64/game.exe", task.path)
            assertEquals("bin/x64", task.workDir)
        }
    }

    @Test
    fun aWorkingDirectoryThatLeavesTheGameFolderFallsBackToTheRoot() {
        withFolder { root ->
            root.exe("game.exe", 4096)
            File(root, "goggame-7.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"game.exe","workingDir":"../other","type":"FileTask"}]}""",
            )
            assertEquals("", GogDownloadManager.pickTask(root, "7", null, "Some Game").workDir)
        }
    }

    // GOG manifests use doubled separators (The Witcher 3: "bin//x64//witcher3.exe"); the sidecar
    // parser rejects empty path components, so both values must be collapsed before they are stored.
    @Test
    fun duplicateSeparatorsInTaskValuesAreCollapsed() {
        withFolder { root ->
            root.exe("System/witcher.exe", 4096)
            File(root, "goggame-1207658924.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"System//witcher.exe","workingDir":"System//","type":"FileTask"}]}""",
            )
            val task = GogDownloadManager.pickTask(root, "1207658924", null, "The Witcher: Enhanced Edition")
            assertEquals("System/witcher.exe", task.path)
            assertEquals("System", task.workDir)
        }
    }

    private val dosboxManifest = """{"playTasks":[
        {"category":"game","isPrimary":true,"path":"DOSBOX\\DOSBox.exe","workingDir":"DOSBOX","type":"FileTask",
         "arguments":"-conf \"..\\dosboxRiva.conf\" -conf \"..\\dosboxRiva_single.conf\" -noconsole -c \"exit\""}]}"""

    @Test
    fun aCaseMismatchedDosboxTaskWinsOverTheDosExe() {
        withFolder { root ->
            root.exe("RIVA.EXE", 65536)
            root.exe("dosbox/DOSBOX.EXE", 4096)
            File(root, "goggame-1207658797.info").writeText(dosboxManifest)
            val task = GogDownloadManager.pickTask(root, "1207658797", null, "Realms of Arkania 3")
            assertEquals("dosbox/DOSBOX.EXE", task.path)
        }
    }

    @Test
    fun aTasksArgumentsAndWorkingDirectoryAreCarriedThrough() {
        withFolder { root ->
            root.exe("RIVA.EXE", 65536)
            root.exe("dosbox/DOSBOX.EXE", 4096)
            File(root, "goggame-1207658797.info").writeText(dosboxManifest)
            val task = GogDownloadManager.pickTask(root, "1207658797", null, "Realms of Arkania 3")
            assertEquals("dosbox", task.workDir)
            assertEquals(
                listOf("-conf", "..\\dosboxRiva.conf", "-conf", "..\\dosboxRiva_single.conf", "-noconsole", "-c", "exit"),
                task.args,
            )
        }
    }

    @Test
    fun aTasksArgumentsReachTheLauncherScript() {
        withFolder { root ->
            root.exe("dosbox/DOSBOX.EXE", 4096)
            File(root, "goggame-1207658797.info").writeText(dosboxManifest)
            val task = GogDownloadManager.pickTask(root, "1207658797", null, "Realms of Arkania 3")
            val sidecar = StoreGameSidecar(Store.GOG, "1207658797", "Realms of Arkania 3", task.path, workdir = task.workDir, args = task.args)
            val script = StoreLaunch.launcherText(sidecar)
            assertTrue(script, script.contains("cd /d \"%~dp0dosbox\""))
            assertTrue(script, script.contains("\"%~dp0dosbox\\DOSBOX.EXE\" -conf ..\\dosboxRiva.conf -conf ..\\dosboxRiva_single.conf -noconsole -c exit"))
        }
    }

    @Test
    fun anArgumentWithSpacesIsKeptAsOneArgument() {
        withFolder { root ->
            root.exe("game.exe", 4096)
            File(root, "goggame-7.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"game.exe","arguments":"-cfg \"my config.ini\" -windowed"}]}""",
            )
            assertEquals(listOf("-cfg", "my config.ini", "-windowed"), GogDownloadManager.pickTask(root, "7", null, "Some Game").args)
        }
    }

    @Test
    fun aTaskWithoutArgumentsKeepsNoneAndItsExactCasePath() {
        withFolder { root ->
            root.exe("System/witcher.exe", 4096)
            File(root, "goggame-1207658924.info").writeText(
                """{"playTasks":[{"category":"game","isPrimary":true,"path":"System\\witcher.exe","workingDir":"System","type":"FileTask"}]}""",
            )
            val task = GogDownloadManager.pickTask(root, "1207658924", null, "The Witcher: Enhanced Edition")
            assertEquals("System/witcher.exe", task.path)
            assertEquals("System", task.workDir)
            assertEquals(emptyList<String>(), task.args)
        }
    }

    @Test
    fun aSearchedExecutableHasNoArguments() {
        withFolder { root ->
            root.exe("kain.exe", 4096)
            assertEquals(emptyList<String>(), GogDownloadManager.pickTask(root, null, null, "Blood Omen: Legacy of Kain").args)
        }
    }

    @Test
    fun anInstalledGameWithoutItsTaskArgumentsIsRepairedOnce() {
        withFolder { root ->
            root.exe("RIVA.EXE", 65536)
            root.exe("dosbox/DOSBOX.EXE", 4096)
            File(root, "goggame-1207658797.info").writeText(dosboxManifest)
            val stale = StoreGameSidecar(Store.GOG, "1207658797", "Realms of Arkania 3", "RIVA.EXE")
            stale.write(root)
            val adopted = StoreLaunch.adopt(root, stale)
            assertEquals("dosbox/DOSBOX.EXE", adopted.exe)
            assertEquals("dosbox", adopted.workdir)
            assertEquals("-noconsole", adopted.args[4])
            assertEquals(StoreLaunch.LAUNCHER, adopted.launcher)
            assertTrue(File(root, StoreLaunch.LAUNCHER).readText().contains("DOSBOX.EXE\" -conf"))
            val saved = StoreGameSidecar.read(root)!!
            assertEquals("dosbox/DOSBOX.EXE", saved.exe)
            assertEquals(adopted.args, saved.args)
            assertEquals("1", saved.extra[GogBackend.PLAY_TASK_READ])
            assertTrue(StoreLaunch.adopt(root, saved) === saved)
        }
    }

    @Test
    fun anInstalledGameWhoseTaskHasNoArgumentsKeepsItsExe() {
        withFolder { root ->
            root.exe("bin/game.exe", 4096)
            root.exe("other.exe", 65536)
            File(root, "goggame-1.info").writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"bin\\game.exe","type":"FileTask"}]}""")
            val sidecar = StoreGameSidecar(Store.GOG, "1", "Game", "other.exe")
            sidecar.write(root)
            val adopted = StoreLaunch.adopt(root, sidecar)
            assertEquals("other.exe", adopted.exe)
            assertTrue(adopted.args.isEmpty())
            assertEquals("1", adopted.extra[GogBackend.PLAY_TASK_READ])
        }
    }

    @Test
    fun anUnreadableManifestIsRetriedOnceItReadsAgain() {
        withFolder { root ->
            root.exe("RIVA.EXE", 65536)
            root.exe("dosbox/DOSBOX.EXE", 4096)
            val manifest = File(root, "goggame-1207658797.info")
            manifest.writeText(dosboxManifest.take(40))
            val stale = StoreGameSidecar(Store.GOG, "1207658797", "Realms of Arkania 3", "RIVA.EXE")
            stale.write(root)
            assertTrue(StoreLaunch.adopt(root, stale) === stale)
            assertFalse(GogBackend.PLAY_TASK_READ in StoreGameSidecar.read(root)!!.extra)
            manifest.writeText(dosboxManifest)
            val adopted = StoreLaunch.adopt(root, StoreGameSidecar.read(root)!!)
            assertEquals("dosbox/DOSBOX.EXE", adopted.exe)
            assertEquals("1", adopted.extra[GogBackend.PLAY_TASK_READ])
        }
    }

    @Test
    fun aRecordChangedSinceItWasReadIsLeftAlone() {
        withFolder { root ->
            root.exe("RIVA.EXE", 65536)
            root.exe("dosbox/DOSBOX.EXE", 4096)
            File(root, "goggame-1207658797.info").writeText(dosboxManifest)
            StoreGameSidecar(Store.GOG, "1207658797", "Realms of Arkania 3", "RIVA.EXE", installVersion = "1").write(root)
            val read = StoreGameSidecar.read(root)!!
            for (newer in listOf(read.copy(installVersion = "2"), read.copy(state = StoreGameSidecar.STATE_UPDATING, installVersion = ""))) {
                newer.write(root)
                val before = StoreGameSidecar.file(root).readText()
                assertTrue(StoreLaunch.adopt(root, read) === read)
                assertEquals(before, StoreGameSidecar.file(root).readText())
                assertFalse(File(root, StoreLaunch.LAUNCHER).exists())
            }
        }
    }

    @Test
    fun aRecordDeletedSinceItWasReadStaysDeleted() {
        withFolder { root ->
            root.exe("RIVA.EXE", 65536)
            root.exe("dosbox/DOSBOX.EXE", 4096)
            File(root, "goggame-1207658797.info").writeText(dosboxManifest)
            StoreGameSidecar(Store.GOG, "1207658797", "Realms of Arkania 3", "RIVA.EXE", installVersion = "1").write(root)
            val read = StoreGameSidecar.read(root)!!
            assertTrue(StoreGameSidecar.file(root).delete())
            assertTrue(StoreLaunch.adopt(root, read) === read)
            assertFalse(StoreGameSidecar.file(root).exists())
            assertFalse(File(root, StoreLaunch.LAUNCHER).exists())
        }
    }

    @Test
    fun aGameRemovedWhileItsRecordIsUpdatedStaysRemoved() {
        withFolder { root ->
            val game = File(root, "game")
            assertTrue(game.mkdir())
            StoreGameSidecar(Store.GOG, "1", "Game", "game.exe").write(game)
            val updated = StoreGameSidecar.update(game) { current ->
                assertTrue(StoreGameSidecar.file(game).delete())
                assertTrue(game.delete())
                current.copy(cloud = false)
            }
            assertEquals(null, updated)
            assertFalse(game.exists())
        }
    }

    @Test
    fun aFreshInstallIsMarkedReadOnlyWhenItsManifestReads() {
        withFolder { root ->
            val manifest = File(root, "goggame-1207658797.info")
            manifest.writeText(dosboxManifest.take(40))
            assertTrue(GogBackend.playTaskMark(root).isEmpty())
            manifest.writeText(dosboxManifest)
            assertEquals(mapOf(GogBackend.PLAY_TASK_READ to "1"), GogBackend.playTaskMark(root))
        }
    }

    @Test
    fun anUpdatedBuildTakesItsNewPlayTask() {
        withFolder { root ->
            root.exe("bin/game.exe", 4096)
            root.exe("old.exe", 65536)
            File(root, "goggame-1.info").writeText("""{"playTasks":[{"category":"game","isPrimary":true,"path":"bin\\game.exe","arguments":"-a b","type":"FileTask"}]}""")
            val read = StoreGameSidecar(Store.GOG, "1", "Game", "old.exe", extra = mapOf(GogBackend.PLAY_TASK_READ to "1"))
            val updated = GogBackend.withPlayTask(root, read, replaceExe = true)
            assertEquals("bin/game.exe", updated.exe)
            assertEquals(listOf("-a", "b"), updated.args)
            File(root, "goggame-1.info").writeText("{")
            assertFalse(GogBackend.PLAY_TASK_READ in GogBackend.withPlayTask(root, read, replaceExe = true).extra)
        }
    }

    @Test
    fun taskArgumentsWithBatchCharactersStayOneArgument() {
        withFolder { root ->
            root.exe("dosbox/DOSBOX.EXE", 4096)
            val sidecar = StoreGameSidecar(Store.GOG, "1", "Game", "dosbox/DOSBOX.EXE", args = listOf("-conf", "base&extra.conf", "-noconsole", "-savedir", "C:\\My Saves\\", "-windowed"))
            StoreLaunch.writeLauncher(root, sidecar)
            val text = File(root, StoreLaunch.LAUNCHER).readText()
            assertTrue(text.contains("-conf ^\"base^&extra.conf^\" -noconsole"))
            assertTrue(text.contains("-savedir ^\"C:\\My Saves\\\\^\" -windowed"))
        }
    }

    @Test
    fun emptyTaskArgumentsKeepTheirPlace() {
        withFolder { root ->
            root.exe("game/Game.exe", 4096)
            val sidecar = StoreGameSidecar(Store.GOG, "1", "Game", "game/Game.exe", args = listOf("-name", "", "-windowed"))
            StoreLaunch.writeLauncher(root, sidecar)
            val text = File(root, StoreLaunch.LAUNCHER).readText()
            assertTrue(text.contains("-name ^\"^\" -windowed"))
            sidecar.write(root)
            assertEquals(sidecar.args, StoreGameSidecar.read(root)!!.args)
            StoreGameSidecar(Store.AMAZON, "1", "Game", "game/Game.exe", args = sidecar.args).write(root)
            assertEquals(listOf("-name", "-windowed"), StoreGameSidecar.read(root)!!.args)
        }
    }
}
