package com.droiddeck.launcher.stores

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StoreGameSidecarTest {
    private val sample = StoreGameSidecar(
        Store.EPIC, "abc123", "Celeste", "Celeste.exe", launcher = ".droiddeck-launch.bat",
        args = listOf("-EpicPortal", "-epicusername=\"Some One\""), env = mapOf("FOO" to "bar"),
        installVersion = "1.4.0", installedAt = 1700000000L, cover = "https://x/c.jpg",
        extra = mapOf("namespace" to "ns"),
    )

    @Test fun roundTripsThroughJson() {
        val back = StoreGameSidecar.parse(sample.toJson().toString())!!
        assertEquals(Store.EPIC, back.store)
        assertEquals("abc123", back.id)
        assertEquals("Celeste", back.title)
        assertEquals("Celeste.exe", back.exe)
        assertEquals(".droiddeck-launch.bat", back.launcher)
        assertEquals(sample.args, back.args)
        assertEquals(sample.env, back.env)
        assertEquals("1.4.0", back.installVersion)
        assertEquals(1700000000L, back.installedAt)
        assertEquals("https://x/c.jpg", back.cover)
        assertEquals("ns", back.extra["namespace"])
    }

    @Test fun theStoreLogoRoundTripsAndOlderFilesHaveNone() {
        val withLogo = sample.copy(logo = "https://x/logo.png")
        val back = StoreGameSidecar.parse(withLogo.toJson().toString())!!
        assertEquals("https://x/logo.png", back.logo)
        assertEquals("https://x/logo.png", back.copy(state = StoreGameSidecar.STATE_UPDATING).logo)
        assertFalse(sample.toJson().has("logo"))
        assertNull(StoreGameSidecar.parse(sample.toJson().toString())!!.logo)
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"game.exe","cover":"c","hero":"h"}""")!!.logo)
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"game.exe","logo":""}""")!!.logo)
    }

    @Test fun defaultsWhenFieldsAreAbsent() {
        val back = StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"bin\\game.exe","addToSteam":false}""")!!
        assertEquals("bin/game.exe", back.exe)
        assertNull(back.launcher)
        assertTrue(back.args.isEmpty())
        assertTrue(back.isInstalled)
    }

    @Test fun epicLaunchChoicesRoundTripAndDefaultOn() {
        val plain = StoreGameSidecar.parse(StoreGameSidecar(Store.EPIC, "m", "Metalstorm", "M.exe").toJson().toString())!!
        assertEquals(EpicOptions(eos = true, offline = false), plain.epic)
        assertTrue(plain.epic.wantsCode)
        val set = StoreGameSidecar(Store.EPIC, "m", "Metalstorm", "M.exe", epic = EpicOptions(eos = true, offline = true))
        val back = StoreGameSidecar.parse(set.toJson().toString())!!
        assertEquals(EpicOptions(eos = true, offline = true), back.epic)
        assertFalse(back.epic.wantsCode)
        assertEquals(EpicOptions(), StoreGameSidecar.parse("""{"store":"epic","id":"m","title":"M","exe":"M.exe"}""")!!.epic)
        assertEquals(EpicOptions(), StoreGameSidecar.parse("""{"store":"epic","id":"m","title":"M","exe":"M.exe","epic":{"v":2,"eos":true,"offline":false,"overlay":true}}""")!!.epic)
    }

    @Test fun aSwitchOnTheEpicCardChangesTheSidecarOnDisk() {
        val folder = java.io.File(org.robolectric.RuntimeEnvironment.getApplication().filesDir, "Games/Stores/Epic/Metalstorm").apply { mkdirs() }
        StoreGameSidecar(Store.EPIC, "m", "Metalstorm", "Metalstorm.exe", launcher = ".droiddeck-launch.bat").write(folder)
        val written = StoreGameSidecar.updateEpic(folder) { it.copy(offline = true) }!!
        assertTrue(written.epic.offline)
        val onDisk = org.json.JSONObject(java.io.File(folder, StoreGameSidecar.FILE_NAME).readText())
        assertTrue(onDisk.getJSONObject("epic").getBoolean("offline"))
        assertTrue(onDisk.getJSONObject("epic").getBoolean("eos"))
        assertFalse(onDisk.getJSONObject("epic").has("overlay"))
        assertEquals(".droiddeck-launch.bat", StoreGameSidecar.read(folder)!!.launcher)
        assertEquals(null, StoreGameSidecar.updateEpic(java.io.File(folder, "missing")) { it })
    }

    @Test fun gogAchievementsAreIndependentOfCloudAndSurviveEdits() {
        val folder = java.io.File(org.robolectric.RuntimeEnvironment.getApplication().filesDir, "gog-achievements").apply { mkdirs() }
        StoreGameSidecar(Store.GOG, "1", "Game", "game.exe", cloud = false).write(folder)
        assertTrue(StoreGameSidecar.read(folder)!!.achievements)
        StoreGameSidecar.updateAchievements(folder, false)
        StoreGameSidecar.updateCloud(folder, true)
        assertFalse(StoreGameSidecar.read(folder)!!.achievements)
        assertTrue(StoreGameSidecar.read(folder)!!.cloud)
    }

    @Test fun concurrentEditsOfOneSidecarAreAllKept() {
        val folder = java.io.File(org.robolectric.RuntimeEnvironment.getApplication().filesDir, "concurrent-edits").apply { mkdirs() }
        StoreGameSidecar(Store.EPIC, "c", "Game", "game.exe").write(folder)
        val rounds = 40
        val go = java.util.concurrent.CountDownLatch(1)
        val writers = listOf("a", "b").map { name ->
            Thread {
                go.await()
                repeat(rounds) { i -> StoreGameSidecar.update(folder) { it.copy(extra = it.extra + ("$name$i" to "1")) } }
            }.apply { start() }
        }
        val toggler = Thread {
            go.await()
            repeat(rounds) { StoreGameSidecar.updateEpic(folder) { it.copy(offline = !it.offline) } }
        }.apply { start() }
        go.countDown()
        (writers + toggler).forEach { it.join(30_000) }
        val back = StoreGameSidecar.read(folder)!!
        assertEquals(2 * rounds, back.extra.size)
        assertFalse(back.epic.offline)
        assertFalse(java.io.File(folder, StoreGameSidecar.FILE_NAME + ".tmp").exists())
    }

    @Test fun anUpdateThatDeclinesLeavesTheSidecarAlone() {
        val folder = java.io.File(org.robolectric.RuntimeEnvironment.getApplication().filesDir, "declined-edit").apply { mkdirs() }
        StoreGameSidecar(Store.GOG, "1", "Game", "game.exe").write(folder)
        val before = java.io.File(folder, StoreGameSidecar.FILE_NAME).readText()
        assertNull(StoreGameSidecar.update(folder) { null })
        assertNull(StoreGameSidecar.update(java.io.File(folder, "missing")) { it })
        assertEquals(before, java.io.File(folder, StoreGameSidecar.FILE_NAME).readText())
    }

    @Test fun anInstallUnderWayHasNoExeYetAndIsNotInstalled() {
        val started = StoreGameSidecar(Store.EPIC, "Metalstorm", "Metalstorm", exe = "", state = StoreGameSidecar.STATE_INSTALLING)
        val back = StoreGameSidecar.parse(started.toJson().toString())!!
        assertFalse(back.isInstalled)
        assertEquals("", back.exe)
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":""}"""))
        assertTrue(StoreGameSidecar.parse(back.copy(exe = "Metalstorm.exe", state = StoreGameSidecar.STATE_INSTALLED).toJson().toString())!!.isInstalled)
    }

    @Test fun refusesWhatIsNotASidecar() {
        assertNull(StoreGameSidecar.parse("not json"))
        assertNull(StoreGameSidecar.parse("""{"store":"steam","id":"1","title":"T","exe":"a.exe"}"""))
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"","title":"T","exe":"a.exe"}"""))
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"../other/a.exe"}"""))
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"/abs/a.exe"}"""))
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"C:\\a.exe"}"""))
    }

    @Test fun folderNamesAreSafeAndStable() {
        assertEquals("Heroes of Might and Magic 3 Complete", StoreInstallRoot.folderName("Heroes of Might and Magic 3: Complete", "1"))
        assertEquals("What Remains of Edith Finch", StoreInstallRoot.folderName("What  Remains of Edith Finch...", "1"))
        assertEquals("1207658924", StoreInstallRoot.folderName("日本語のみ", "1207658924"))
        assertTrue(StoreInstallRoot.folderName("x".repeat(200), "1").length <= 60)
    }

    @Test fun launcherStartsTheExeFromItsFolderWithArgsAndEnv() {
        val text = StoreLaunch.launcherText(sample.copy(exe = "Binaries/Win64/Celeste.exe"))
        assertTrue(text.contains("cd /d \"%~dp0Binaries\\Win64\"\r\n"))
        assertTrue(text.contains("set \"FOO=bar\"\r\n"))
        assertTrue(text.contains("\r\n%DD_P% \"%~dp0Binaries\\Win64\\Celeste.exe\" -EpicPortal -epicusername=\"Some One\" %*\r\n"))
        assertTrue(text.contains("set /p DD_X=<\"%~dp0.droiddeck-epic-code\""))
        assertTrue(text.contains("\r\n:signed\r\nset \"DD_O=\"\r\nif exist \"%~dp0.droiddeck-epic-ovt\" set DD_O=-epicovt=\"%~dp0.droiddeck-epic-ovt\"\r\n"))
        assertTrue(text.contains("set \"DD_X=\" & set \"DD_O=\" & %DD_P% \"%~dp0Binaries\\Win64\\Celeste.exe\" -EpicPortal -epicusername=\"Some One\" -AUTH_LOGIN=unused -AUTH_PASSWORD=%DD_X% -AUTH_TYPE=exchangecode %DD_O% %*\r\n"))
        assertEquals(1, text.split("\r\n").count { it.contains("%DD_O%") })
        assertFalse(text.contains("AUTH="))
        assertFalse(text.contains("DD_AUTH"))
    }

    @Test fun aPercentSignInTheExeOrWorkingDirectoryReachesTheLauncherEscaped() {
        val text = StoreLaunch.launcherText(StoreGameSidecar(Store.EA, "Origin.OFR.1", "Percent", "bin/Game%1.exe"))
        assertTrue(text.contains("cd /d \"%~dp0bin\"\r\n"))
        assertTrue(text.contains("\r\n\"%~dp0bin\\Game%%1.exe\" %*\r\n"))
        assertTrue(StoreLaunch.launcherText(sample.copy(exe = "a%b/game.exe", workdir = "a%b"))
            .contains("cd /d \"%~dp0a%%b\"\r\n"))
        assertTrue(StoreLaunch.launcherText(sample.copy(exe = "a%b/game.exe"))
            .contains("cd /d \"%~dp0a%%b\"\r\n"))
    }

    @Test fun aWorkingDirectoryTravelsWithTheSidecar() {
        val root = StoreGameSidecar(Store.GOG, "1207658924", "The Witcher", "System/witcher.exe", workdir = "")
        assertTrue(root.toJson().has("workdir"))
        assertEquals("", StoreGameSidecar.parse(root.toJson().toString())!!.workdir)
        assertEquals("bin", StoreGameSidecar.parse(root.copy(workdir = "bin").toJson().toString())!!.workdir)
        assertNull(StoreGameSidecar.parse(root.copy(workdir = null).toJson().toString())!!.workdir)
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"game.exe"}""")!!.workdir)
        assertNull(StoreGameSidecar.parse("""{"store":"gog","id":"1","title":"T","exe":"game.exe","workdir":"../x"}""")!!.workdir)
    }

    @Test fun theLauncherCdsIntoTheTaskWorkingDirectory() {
        assertTrue(StoreLaunch.launcherText(sample.copy(exe = "System/witcher.exe", workdir = ""))
            .contains("cd /d \"%~dp0\"\r\n"))
        assertTrue(StoreLaunch.launcherText(sample.copy(exe = "bin/x64/game.exe", workdir = "bin/x64"))
            .contains("cd /d \"%~dp0bin\\x64\"\r\n"))
        assertTrue(StoreLaunch.launcherText(sample.copy(exe = "bin/game.exe", workdir = null))
            .contains("cd /d \"%~dp0bin\"\r\n"))
    }

    @Test fun epicLauncherPrefersTheClientsArguments() {
        val text = StoreLaunch.launcherText(sample.copy(exe = "Binaries/Win64/Celeste.exe"))
        val lines = text.split("\r\n")
        val jump = lines.indexOf("if exist \"%~dp0.droiddeck-epic-args\" goto client")
        assertTrue(jump in 0 until lines.indexOf("set \"DD_X=\""))
        val client = lines.indexOf(":client")
        assertTrue(client > lines.indexOfFirst { it.contains("-AUTH_TYPE=exchangecode") })
        assertEquals("goto :eof", lines[client - 1])
        assertEquals(
            listOf(
                "set \"DD_A=\"",
                "set /p DD_A=<\"%~dp0.droiddeck-epic-args\"",
                "del \"%~dp0.droiddeck-epic-args\"",
                "if exist \"%~dp0.droiddeck-epic-code\" del \"%~dp0.droiddeck-epic-code\"",
                "set \"DD_A=\" & %DD_P% \"%~dp0Binaries\\Win64\\Celeste.exe\" %DD_A% %*",
            ),
            lines.subList(client + 1, client + 6),
        )
        assertTrue(text.endsWith("%DD_A% %*\r\n"))
    }

    private val parentLines = listOf(
        "if \"%DD_EPIC_PARENT%\"==\"1\" set \"DD_P=1\"",
        "if \"%DD_EPIC_PARENT%\"==\"0\" set \"DD_P=\"",
        "if defined DD_P set \"SteamAppId=\"",
        "if defined DD_P if not exist \"%DD_R%\\usr\\local\\lib\\droiddeck-epic\\EpicGamesLauncher.exe\" set \"DD_P=\"",
        "if defined DD_P set DD_P=\"%DD_R%\\usr\\local\\lib\\droiddeck-epic\\EpicGamesLauncher.exe\"",
    )

    @Test fun epicTitlesThatCheckTheirParentStartUnderTheStandIn() {
        for (id in listOf("9d2d0eb64d5c44529cece33fe2a46482", "8769e24080ea413b8ebca3f1b8c50951", "Heather", "7133a8c315324112a3eee2458f0a8242")) {
            val lines = StoreLaunch.launcherText(StoreGameSidecar(Store.EPIC, id, "Rockstar title", "PlayGTAV.exe")).split("\r\n")
            val on = lines.indexOf("set \"DD_P=1\"")
            assertTrue(id, on > lines.indexOf("cd /d \"%~dp0\""))
            assertEquals(parentLines, lines.subList(on + 1, on + 6))
            assertEquals("if exist \"%~dp0.droiddeck-epic-args\" goto client", lines[on + 6])
            assertEquals(3, lines.count { it.contains("%DD_P% \"%~dp0PlayGTAV.exe\"") })
        }
    }

    @Test fun otherEpicGamesUseTheStandInOnlyWhenTheirEnvironmentAsksForIt() {
        val lines = StoreLaunch.launcherText(sample).split("\r\n")
        val off = lines.indexOf("set \"DD_P=\"")
        assertTrue(off > 0)
        assertFalse(lines.contains("set \"DD_P=1\""))
        assertEquals(parentLines, lines.subList(off + 1, off + 6))
    }

    @Test fun gogLauncherHasNoEpicBlockAndIsOnlyWrittenWhenNeeded() {
        val plain = StoreGameSidecar(Store.GOG, "1", "T", "game.exe")
        val text = StoreLaunch.launcherText(plain.copy(args = listOf("-windowed")))
        assertFalse(text.contains("exchangecode"))
        assertTrue(text.contains("\"%~dp0game.exe\" -windowed %*\r\n"))
        assertFalse(text.contains("DD_X"))
        assertFalse(text.contains("droiddeck-epic-args"))
        assertEquals("\"two words\"", StoreLaunch.quoteArg("two words"))
        assertEquals("-x=\"a b\"", StoreLaunch.quoteArg("-x=\"a b\""))
    }

    @Test fun gogLauncherForwardsBatchArgumentsWhileOtherDefaultStoresStayUnchanged() {
        val gogEnvOnly = StoreGameSidecar(Store.GOG, "1", "T", "SinglePlayer/Binaries/Win32/BatmanOrigins.exe", env = mapOf("FOO" to "bar"))
        assertTrue(StoreLaunch.launcherText(gogEnvOnly).contains("\"%~dp0SinglePlayer\\Binaries\\Win32\\BatmanOrigins.exe\" %*\r\n"))

        val amazon = StoreGameSidecar(Store.AMAZON, "1", "T", "game.exe", args = listOf("-windowed"))
        val amazonText = StoreLaunch.launcherText(amazon)
        assertTrue(amazonText.contains("\"%~dp0game.exe\" -windowed\r\n"))
        assertFalse(amazonText.contains("%*"))
    }

    @Test fun prepareRefreshesExistingGogLauncherBeforeCallingOnReady() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.session.SessionPrefs.setGameStorage(app, com.droiddeck.launcher.session.SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = java.io.File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.GOG), "ArkhamOrigins").apply { mkdirs() }
        val sidecar = StoreGameSidecar(
            Store.GOG, "1207658999", "Batman: Arkham Origins", "SinglePlayer/Binaries/Win32/BatmanOrigins.exe",
            launcher = StoreLaunch.LAUNCHER, args = listOf("-windowed"),
        )
        sidecar.write(folder)
        val launcher = java.io.File(folder, StoreLaunch.LAUNCHER)
        launcher.writeText("@echo off\r\nsetlocal\r\n\"%~dp0SinglePlayer\\Binaries\\Win32\\BatmanOrigins.exe\" -windowed\r\n")

        val ready = java.util.concurrent.CountDownLatch(1)
        var textAtReady = ""
        StoreLaunch.prepare(app, Store.GOG, "1207658999") {
            textAtReady = launcher.readText()
            ready.countDown()
        }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (ready.count > 0 && System.nanoTime() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("onReady did not run", ready.await(0, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(StoreLaunch.launcherText(sidecar), textAtReady)
        assertTrue(textAtReady.contains("\"%~dp0SinglePlayer\\Binaries\\Win32\\BatmanOrigins.exe\" -windowed %*\r\n"))
    }

    @Test fun prepareForSelectedGameRefreshesSelectedInstallationFolder() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.session.SessionPrefs.setGameStorage(app, com.droiddeck.launcher.session.SessionPrefs.GAME_STORAGE_OFF, "")
        val root = StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.GOG)
        val first = java.io.File(root, "ArkhamOrigins-1").apply { mkdirs() }
        val second = java.io.File(app.cacheDir, "sd-gog-copy/ArkhamOrigins").apply { mkdirs() }
        val sidecar = StoreGameSidecar(
            Store.GOG, "1207658999", "Batman: Arkham Origins", "SinglePlayer/Binaries/Win32/BatmanOrigins.exe",
            launcher = StoreLaunch.LAUNCHER, args = listOf("-windowed"),
        )
        val stale = "@echo off\r\nsetlocal\r\n\"%~dp0SinglePlayer\\Binaries\\Win32\\BatmanOrigins.exe\" -windowed\r\n"
        sidecar.write(first)
        sidecar.write(second)
        val firstLauncher = java.io.File(first, StoreLaunch.LAUNCHER).apply { writeText(stale) }
        val secondLauncher = java.io.File(second, StoreLaunch.LAUNCHER).apply { writeText(stale) }
        val selected = com.droiddeck.launcher.frontend.Library.SteamGame(
            appId = 1, name = sidecar.title, art = null, library = com.droiddeck.launcher.frontend.Library.ADDED,
            gameFiles = second, source = Store.GOG.id, storeId = sidecar.id,
        )

        val ready = java.util.concurrent.CountDownLatch(1)
        var textAtReady = ""
        StoreLaunch.prepare(app, selected) {
            textAtReady = secondLauncher.readText()
            ready.countDown()
        }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (ready.count > 0 && System.nanoTime() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("onReady did not run", ready.await(0, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(StoreLaunch.launcherText(sidecar), textAtReady)
        assertEquals(stale, firstLauncher.readText())
        assertTrue(second.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test fun atomicLauncherWritePreservesExistingLauncherOnWriteFailure() {
        val folder = java.nio.file.Files.createTempDirectory("store-launch-atomic").toFile()
        try {
            val existing = "@echo off\r\nsetlocal\r\n\"%~dp0game.exe\" -windowed\r\n"
            val launcher = java.io.File(folder, StoreLaunch.LAUNCHER).apply { writeText(existing) }
            var failed = false
            var replacedOnWriteFailure = false
            try {
                StoreLaunch.writeLauncherAtomically(
                    folder,
                    launcher,
                    "@echo off\r\nnew\r\n",
                    write = { tmp, _ ->
                        tmp.writeText("@echo off\r\npartial")
                        throw java.io.IOException("disk full")
                    },
                    replace = { _, _ -> replacedOnWriteFailure = true },
                )
            } catch (_: java.io.IOException) {
                failed = true
            }
            assertTrue(failed)
            assertFalse(replacedOnWriteFailure)
            assertEquals(existing, launcher.readText())
            assertTrue(folder.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            var replaceFailed = false
            try {
                StoreLaunch.writeLauncherAtomically(
                    folder,
                    launcher,
                    "@echo off\r\nnew\r\n",
                    replace = { _, _ -> throw java.io.IOException("rename failed") },
                )
            } catch (_: java.io.IOException) {
                replaceFailed = true
            }
            assertTrue(replaceFailed)
            assertEquals(existing, launcher.readText())
            assertTrue(folder.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun anUpdateWaitsForTheRemovalAndDoesNotBringTheGameBack() {
        val root = java.nio.file.Files.createTempDirectory("sidecar-removal").toFile()
        try {
            val game = java.io.File(root, "Celeste")
            sample.write(game)
            var saved: StoreGameSidecar? = sample
            val update = Thread { saved = StoreGameSidecar.update(game) { it.copy(installVersion = "2.0") } }
            StoreGameSidecar.withoutUpdates {
                update.start()
                update.join(200)
                assertTrue(update.isAlive)
                StoreInstalls.deleteTree(game)
            }
            update.join(5000)
            assertFalse(update.isAlive)
            assertNull(saved)
            assertFalse(game.exists())
        } finally {
            StoreInstalls.deleteTree(root)
        }
    }
}
