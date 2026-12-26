package com.droiddeck.launcher.session

import com.droiddeck.launcher.assumeFilePermissionsEnforced
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import java.text.SimpleDateFormat
import java.util.UUID
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionLogShareZipTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun installSecureSourceOpener() = installJvmSecureSourceOpener()

    @After fun resetSourceOpener() = resetSecureSourceOpener()

    @Test fun startupRemovesAbandonedDiagnosticStagesAndPreservesActiveSnapshots() {
        val abandoned = File(app.cacheDir, "share-${UUID.randomUUID()}.diagnostic-stage").apply { mkdirs() }
        val active = EnhancedSessionLogShare.acquireDiagnosticStage(app, "share")
        try {
            EnhancedSessionLogShare.cleanupAbandonedStages(app)
            assertFalse(abandoned.exists())
            assertTrue(active.directory.isDirectory)
            EnhancedSessionLogShare.cleanupAbandonedStages(app)
            assertTrue(active.directory.isDirectory)
            val probeClassResource = checkNotNull(
                DiagnosticStageLockProbe::class.java.getResource("DiagnosticStageLockProbe.class"),
            )
            val probeClass = File(probeClassResource.toURI())
            var classPathRoot = checkNotNull(probeClass.parentFile)
            repeat(4) { classPathRoot = checkNotNull(classPathRoot.parentFile) }
            val classPath = classPathRoot.absolutePath
            val javaName = if (checkNotNull(System.getProperty("os.name")).startsWith("Windows")) {
                "java.exe"
            } else {
                "java"
            }
            val java = File(File(System.getProperty("java.home"), "bin"), javaName)
            val probe = ProcessBuilder(
                java.absolutePath,
                "-cp",
                classPath,
                DiagnosticStageLockProbe::class.java.name,
                File(active.directory, ".active").absolutePath,
            ).redirectErrorStream(true).start()
            val completed = probe.waitFor(5, TimeUnit.SECONDS)
            if (!completed) probe.destroyForcibly()
            assertTrue("lock probe timed out", completed)
            assertEquals("cleanup released the active stage lock", 0, probe.exitValue())
        } finally {
            active.close()
        }
    }

    @Test fun anArchiveCanBeWrittenOutsideTheShareFolder() {
        SessionLogShare.clear(app)
        val session = File(LinuxRuntime.logDir(app), "2026-11-03-01-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "agent-logs/request-1")
        val secondOut = File(app.getExternalFilesDir(null), "agent-logs/request-2")
        try {
            File(session, "session.log").writeText("booted\n")
            val zip = SessionLogShare.zipFolder(app, session, out)!!
            val secondZip = SessionLogShare.zipFolder(app, session, secondOut)!!
            assertEquals(out, zip.parentFile)
            assertFalse(File(app.cacheDir, "share").exists())
            assertTrue(zip.isFile)
            assertEquals(secondOut, secondZip.parentFile)
            assertTrue(secondZip.isFile)
        } finally {
            out.deleteRecursively()
            secondOut.deleteRecursively()
            session.deleteRecursively()
        }
    }

    @Test fun aLargeSteamLogIsRedactedInTheSharedArchive() {
        val session = File(LinuxRuntime.logDir(app), "2026-10-08-02-steam").apply { mkdirs() }
        val raw = File(session, "steam-42.log")
        val earlySecret = "early-sessionid-abcdef123456"
        val trailingSecret = "late-refresh-token-abcdef123456"
        try {
            raw.bufferedWriter().use { out ->
                out.write("sessionid=$earlySecret")
                val chunk = "x".repeat(8192)
                repeat(8192) { out.write(chunk) }
                out.write("\nrefresh_token=$trailingSecret\n")
            }
            assertTrue(raw.length() > 64L * 1024 * 1024)

            val zip = SessionLogShare.zipFolder(app, session)!!
            ZipFile(zip).use { archive ->
                val entry = archive.getEntry("${session.name}/steam-42.log")!!
                val shared = archive.getInputStream(entry).bufferedReader().readText()
                assertTrue(shared.contains("diagnostic file truncated"))
                assertFalse("early secret survived", shared.contains(earlySecret))
                assertFalse("trailing secret survived", shared.contains(trailingSecret))
                assertTrue(shared.contains("refresh_token=<redacted:token>"))
            }
        } finally {
            SessionLogShare.clear(app)
            session.deleteRecursively()
        }
    }

    @Test fun theSessionsGameLogsAreSharedBeforeBulkySteamClientLogsUseTheBudget() {
        val session = File(LinuxRuntime.logDir(app), "2026-12-05-08-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "agent-logs/budget")
        try {
            File(session, "session.log").writeText("booted\n")
            val steam = File(session, "steam").apply { mkdirs() }
            listOf("console_log.txt", "webhelper_js.txt", "cef_log.txt").forEach {
                File(steam, it).writeText("client line\n".repeat(600))
            }
            File(session, "steam-1568590.log").writeText("Proton: x86-64\nerr:module:load\n")
            File(session, "games").apply { mkdirs() }.resolve("dxvk.log").writeText("info: DXVK\n")
            val limits = EnhancedShareLimits(maxFilesPerArchive = 512, maxBytesPerFile = 8192, maxBytesTotal = 6000)

            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out, limits = limits)!!
            ZipFile(zip).use { archive ->
                assertNotNull(archive.getEntry("${session.name}/session.log"))
                val proton = archive.getEntry("${session.name}/steam-1568590.log")!!
                assertTrue(archive.getInputStream(proton).bufferedReader().readText().contains("err:module:load"))
                assertTrue(archive.entries().toList().any { it.name.startsWith("${session.name}/games/") })
                assertTrue(archive.entries().toList().count { it.name.startsWith("${session.name}/steam/") } < 3)
            }
        } finally {
            out.deleteRecursively()
            session.deleteRecursively()
        }
    }

    @Test fun theEasyAntiCheatLauncherLogsFromGamePrefixesComeAlong() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-05-09-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "agent-logs/anticheat")
        val prefix = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata/976730")
        val second = File(app.getExternalFilesDir(null), "second-library-${UUID.randomUUID()}").apply { mkdirs() }
        val library = SteamLibraries.add(app, second.path) as SteamLibraries.AddResult.Added
        try {
            File(session, "session.log").writeText("booted\n")
            val eac = File(prefix, "pfx/drive_c/users/steamuser/AppData/Roaming/EasyAntiCheat/4815162342").apply { mkdirs() }
            File(eac, "anticheatlauncher.log").writeText("[Error] Launch Error: 261\n")
            File(eac, "old.log").apply {
                writeText("stale\n")
                setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30))
            }
            val secondEac = File(second, "steamapps/compatdata/976730/pfx/drive_c/users/steamuser/AppData/Roaming/EasyAntiCheat/b1d0a8c3").apply { mkdirs() }
            File(secondEac, "anticheatlauncher.log").writeText("[Error] Launch Error: 206\n")
            val signedEac = File(prefix.parentFile, "-1768546955/pfx/drive_c/users/steamuser/AppData/Roaming/EasyAntiCheat/0a1b").apply { mkdirs() }
            File(signedEac, "anticheatlauncher.log").writeText("[Error] Launch Error: 30005\n")
            val unsignedEac = File(prefix.parentFile, "2526420341/pfx/drive_c/users/steamuser/AppData/Roaming/EasyAntiCheat/0a1b").apply { mkdirs() }
            File(unsignedEac, "anticheatlauncher.log").writeText("[Error] Launch Error: 30007\n")

            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val logs = archive.entries().toList().filter { it.name.startsWith("anticheat/976730/") }
                assertEquals(2, logs.size)
                assertTrue(logs.all { it.name.endsWith("/anticheatlauncher.log") && !it.name.contains("4815162342") })
                val texts = logs.map { archive.getInputStream(it).bufferedReader().readText() }
                assertTrue(texts.any { it.contains("Launch Error: 261") })
                assertTrue(texts.any { it.contains("Launch Error: 206") })
                val aliases = archive.entries().toList().filter { it.name.startsWith("anticheat/2526420341/") }
                assertEquals(2, aliases.size)
                assertEquals(2, aliases.map { it.name.split('/')[2] }.filter { it.startsWith("library1") }.toSet().size)
                val aliasTexts = aliases.map { archive.getInputStream(it).bufferedReader().readText() }
                assertTrue(aliasTexts.any { it.contains("Launch Error: 30005") })
                assertTrue(aliasTexts.any { it.contains("Launch Error: 30007") })
            }
        } finally {
            SteamLibraries.remove(app, library.entry.id)
            out.deleteRecursively()
            session.deleteRecursively()
            prefix.deleteRecursively()
            File(prefix.parentFile, "-1768546955").deleteRecursively()
            File(prefix.parentFile, "2526420341").deleteRecursively()
            second.deleteRecursively()
        }
    }

    @Test fun theReasonTheNpuPreparationFailedComesAlong() {
        val session = File(LinuxRuntime.logDir(app), "2026-12-25-12-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "shared-logs/npu")
        try {
            File(session, "session.log").writeText("booted\n")
            UpscaleNpuCache.writeStatus(app, "failed", null, "context create failed 0x3ea")

            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val entry = archive.getEntry("tools/npu-prep-status")
                assertTrue(archive.getInputStream(entry).bufferedReader().readText().contains("error=context create failed 0x3ea"))
            }
        } finally {
            out.deleteRecursively()
            session.deleteRecursively()
            UpscaleNpuCache.statusFile(app).delete()
        }
    }

    @Test fun theOutputOfAMacGamesLastStartComesAlong() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-25-11-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "shared-logs/machlator")
        val game = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata/1145360")
        try {
            File(session, "session.log").writeText("booted\n")
            val logs = File(game, "machlator/logs").apply { mkdirs() }
            File(logs, "last-run.txt").apply { writeText("an earlier start\n"); setLastModified(System.currentTimeMillis() - 60_000L) }
            File(logs, "windows-cloud.txt").writeText("a save's name\n")
            val last = File(game, "machlator-76561190000000000/logs").apply { mkdirs() }.resolve("last-run.txt")
            last.writeText("unsupported load command\n")

            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val entry = archive.entries().toList().single { it.name.startsWith("machlator/") }
                assertEquals("machlator/1145360/library1/last-run.txt", entry.name)
                assertTrue(archive.getInputStream(entry).bufferedReader().readText().contains("unsupported load command"))
                val manifest = JSONObject(
                    archive.getInputStream(archive.getEntry("diagnostics-manifest.json")).bufferedReader().readText(),
                ).getJSONArray("entries")
                val record = (0 until manifest.length()).map(manifest::getJSONObject).single { it.getString("entry") == entry.name }
                assertEquals(last.lastModified(), record.getLong("modifiedAtMillis"))
            }
        } finally {
            out.deleteRecursively()
            session.deleteRecursively()
            game.deleteRecursively()
        }
    }

    @Test fun unityPlayerLogsFromGamePrefixesComeAlong() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-14-16-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "shared-logs/unity")
        val compatdata = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata")
        val prefix = File(compatdata, "4252340")
        val other = File(compatdata, "4252341")
        try {
            File(session, "session.log").writeText("booted\n")
            val localLow = File(prefix, "pfx/drive_c/users/steamuser/AppData/LocalLow")
            val product = File(localLow, "OGames/CPM 2").apply { mkdirs() }
            File(product, "Player.log").writeText("Initialize engine version: 6000.0.0f1\n")
            File(product, "Player-prev.log").writeText("Crash!!!\n")
            File(product, "Analytics.log").writeText("not a player log\n")
            File(localLow, "Unity/Caches").apply { mkdirs() }.resolve("cache.log").writeText("cache\n")
            File(localLow, "OGames/Player.log").writeText("misplaced\n")
            val stale = File(other, "pfx/drive_c/users/steamuser/AppData/LocalLow/Studio/Game").apply { mkdirs() }
            File(stale, "Player.log").apply {
                writeText("stale\n")
                setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30))
            }

            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val logs = archive.entries().toList().filter { it.name.startsWith("unity/") }
                assertEquals(logs.map { it.name }.toString(), 2, logs.size)
                assertTrue(logs.all { it.name.startsWith("unity/4252340/library1/") })
                assertTrue(logs.none { it.name.contains("OGames") || it.name.contains("CPM 2") })
                assertEquals(setOf("Player.log", "Player-prev.log"), logs.map { it.name.substringAfterLast('/') }.toSet())
                val texts = logs.map { archive.getInputStream(it).bufferedReader().readText() }
                assertTrue(texts.any { it.contains("Initialize engine version") })
                assertTrue(texts.any { it.contains("Crash!!!") })
            }
        } finally {
            out.deleteRecursively()
            session.deleteRecursively()
            prefix.deleteRecursively()
            other.deleteRecursively()
        }
    }

    @Test fun theSessionsGameLogComesAlongWhenManyAntiCheatLogsAreFound() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-05-11-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "agent-logs/anticheat-flood")
        val compatdata = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata")
        val prefixes = (0 until 300).map { File(compatdata, "${900000 + it}") }
        try {
            File(session, "session.log").writeText("booted\n")
            File(session, "steam-976730.log").writeText("proton: game started\n")
            prefixes.forEach { prefix ->
                val eac = File(prefix, "pfx/drive_c/users/steamuser/AppData/Roaming/EasyAntiCheat/0a1b").apply { mkdirs() }
                File(eac, "anticheatlauncher.log").writeText("[Error] Launch Error: 206\n" + "x".repeat(64 * 1024))
            }

            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val game = archive.entries().toList().single { it.name.endsWith("/steam-976730.log") }
                assertTrue(archive.getInputStream(game).bufferedReader().readText().contains("game started"))
            }
        } finally {
            out.deleteRecursively()
            session.deleteRecursively()
            prefixes.forEach { it.deleteRecursively() }
        }
    }

    @Test fun aDiscoveryFailureStaysInTheManifestWhenRecordsPassTheLimit() {
        assumeFilePermissionsEnforced()
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-05-10-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "agent-logs/manifest-limit")
        val compatdata = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata").apply { mkdirs() }
        try {
            repeat(300) {
                File(session, "part-$it.log").writeText("line $it\n")
                File(session, "wayland-$it.log").writeText("line $it\n")
                File(session, "proton-$it.log").writeText("line $it\n")
            }
            assertTrue(compatdata.setReadable(false, false))
            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val manifest = JSONObject(archive.getInputStream(archive.getEntry("diagnostics-manifest.json")).bufferedReader().readText())
                val entries = manifest.getJSONArray("entries")
                val reasons = (0 until entries.length()).map { entries.getJSONObject(it) }
                    .filter { it.optString("origin") == "discovery" }.map { it.optString("reason") }
                assertTrue(entries.length() > 512)
                assertTrue(reasons.toString(), "filesystem-error" in reasons)
            }
        } finally {
            compatdata.setReadable(true, false)
            out.deleteRecursively()
            session.deleteRecursively()
        }
    }

    @Test fun aPrefixThatDeniesTheAntiCheatFolderIsRecordedAsADiscoveryFailure() {
        assumeFilePermissionsEnforced()
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-05-12-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "agent-logs/anticheat-denied")
        val compatdata = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata")
        val prefix = File(compatdata, "976731")
        val users = File(prefix, "pfx/drive_c/users").apply { mkdirs() }
        try {
            File(session, "session.log").writeText("booted\n")
            assertTrue(users.setExecutable(false, false))
            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                val manifest = JSONObject(archive.getInputStream(archive.getEntry("diagnostics-manifest.json")).bufferedReader().readText())
                val entries = manifest.getJSONArray("entries")
                val reasons = (0 until entries.length()).map { entries.getJSONObject(it) }
                    .filter { it.optString("origin") == "discovery" }.map { it.optString("reason") }
                assertTrue(reasons.toString(), "filesystem-error" in reasons)
            }
        } finally {
            users.setExecutable(true, false)
            out.deleteRecursively()
            session.deleteRecursively()
            prefix.deleteRecursively()
        }
    }

    @Test fun aUnityProductFolderThatDeniesSearchIsRecordedAsADiscoveryFailure() {
        assumeFilePermissionsEnforced()
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val session = File(LinuxRuntime.logDir(app), "2026-12-14-17-steam").apply { mkdirs() }
        val out = File(app.getExternalFilesDir(null), "shared-logs/unity-denied")
        val compatdata = File(SessionPrefs.steamRoot(app, SessionPrefs.activeSteamClientArch(app)), "steamapps/compatdata")
        val prefix = File(compatdata, "4252342")
        val product = File(prefix, "pfx/drive_c/users/steamuser/AppData/LocalLow/Studio/Game").apply { mkdirs() }
        try {
            File(session, "session.log").writeText("booted\n")
            File(product, "Player.log").writeText("hidden\n")
            assertTrue(product.setExecutable(false, false))
            val zip = EnhancedSessionLogShare.createLegacy(app, session, outputDirectory = out)!!
            ZipFile(zip).use { archive ->
                assertTrue(archive.entries().toList().none { it.name.startsWith("unity/") })
                val manifest = JSONObject(archive.getInputStream(archive.getEntry("diagnostics-manifest.json")).bufferedReader().readText())
                val entries = manifest.getJSONArray("entries")
                val reasons = (0 until entries.length()).map { entries.getJSONObject(it) }
                    .filter { it.optString("origin") == "discovery" }.map { it.optString("reason") }
                assertTrue(reasons.toString(), "filesystem-error" in reasons)
            }
        } finally {
            product.setExecutable(true, false)
            out.deleteRecursively()
            session.deleteRecursively()
            prefix.deleteRecursively()
        }
    }

    @Test fun everyTextFileInTheZipIsScrubbedAndTheStoresAndToolsLogsComeAlong() {
        val logs = LinuxRuntime.logDir(app)
        val session = File(logs, "2026-10-08-01-steam").apply { mkdirs() }
        File(session, "session.log").writeText(
            "fetch https://gog-cdn-fastly.gog.com/token=nva=1791500000~dirs=/x~token=0a1b2c3d4e5f/content-system/v2/store/1/ab/cd/f\n" +
                "fetch https://epicgames-download1.akamaized.net/Builds/Org/a/ChunksV4/12/ABCD.chunk?__token__=exp=1~hmac=deadbeefcafe\n" +
                "login refresh_token=abcdef123456 user someone@example.com code=AUTHCODE123\n" +
                "Authorization: Bearer abc.def.ghi\n" +
                "kept: EResult 5, app 1086940, steamapps/common/Game\n"
        )
        val storesLog = "stores-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".log"
        File(logs, "stores").apply { mkdirs() }.resolve(storesLog).writeText("epic: f_token=zzzzzzzz12 window 32\n")
        File(logs, SessionPaths.TOOLS_DIR).apply { mkdirs() }.resolve("flatpak-install.log").writeText("== install\nCookie: steamLoginSecure=76561198000000000%7C%7Ceyabc\n")

        val zip = SessionLogShare.zipFolder(app, session)!!
        assertTrue(zip.path.startsWith(File(app.cacheDir, "share").path))
        val text = ZipFile(zip).use { z -> z.entries().toList().associate { e -> e.name to z.getInputStream(e).bufferedReader().readText() } }
        assertTrue(text.keys.containsAll(listOf("2026-10-08-01-steam/session.log", "stores/$storesLog", "tools/flatpak-install.log")))
        val all = text.values.joinToString("\n")
        for (secret in listOf("0a1b2c3d4e5f", "deadbeefcafe", "abcdef123456", "someone@example.com", "AUTHCODE123", "abc.def.ghi", "zzzzzzzz12", "eyabc")) {
            assertFalse("$secret survived", all.contains(secret))
        }
        assertTrue(all.contains("kept: EResult 5, app 1086940, steamapps/common/Game"))
        assertTrue(all.contains("https://gog-cdn-fastly.gog.com/"))

        SessionLogShare.clear(app)
        assertFalse(zip.exists())
    }

    @Test fun battleNetAndBlizzardLogsComeAlongScrubbedAndNewestFirst() {
        val session = File(LinuxRuntime.logDir(app), "2026-10-25-05-battle-net").apply { mkdirs() }
        File(session, "session.log").writeText("droiddeck-battlenet: open (from the menu)\n")
        val root = LinuxRuntime.rootDir(app)
        File(root, "root/.cache/droiddeck/battlenet").apply { mkdirs() }.apply {
            resolve("battlenet.log").writeText("launching WoW\n")
            resolve("other.log").writeText("other\n")
        }
        val drive = File(com.droiddeck.launcher.runtime.BattleNet.prefix(app), "pfx/drive_c")
        val client = File(drive, "users/steamuser/AppData/Local/Battle.net/Logs").apply { mkdirs() }
        val now = System.currentTimeMillis()
        for (i in 1..8) client.resolve("battle.net-$i.log").apply { writeText("client $i accountId=1:0:5ca1ab1e\n"); setLastModified(now - i * 60_000L) }
        client.resolve("battle.net-old.log").apply { writeText("old\n"); setLastModified(now - 30L * 86_400_000L) }
        File(drive, "ProgramData/Battle.net/Agent/Agent.9824/Logs").apply { mkdirs() }.resolve("Agent-1.log").writeText("agent someone@example.com\n")
        File(drive, "ProgramData/Battle.net/Agent/Agent.9900/Logs").apply { mkdirs() }.resolve("Agent-1.log").writeText("agent 9900\n")
        File(drive, "ProgramData/Battle.net/Setup/bna_2/Logs").apply { mkdirs() }.resolve("battle.net-setup-1.log").writeText("setup\n")

        val zip = SessionLogShare.zipFolder(app, session)!!
        val text = ZipFile(zip).use { z -> z.entries().toList().associate { e -> e.name to z.getInputStream(e).bufferedReader().readText() } }
        assertTrue(text.keys.containsAll(listOf("battlenet/droiddeck/battlenet.log", "battlenet/agent/Agent.9824/Agent-1.log", "battlenet/agent/Agent.9900/Agent-1.log", "battlenet/setup/bna_2/battle.net-setup-1.log")))
        assertFalse(text.containsKey("battlenet/droiddeck/other.log"))
        assertEquals((1..6).map { "battlenet/client/battle.net-$it.log" }.toSet(), text.keys.filter { it.startsWith("battlenet/client/") }.toSet())
        val all = text.values.joinToString("\n")
        assertFalse(all.contains("5ca1ab1e"))
        assertFalse(all.contains("someone@example.com"))
        SessionLogShare.clear(app)
    }

    @Test fun aBattleNetAgentLogOverThePerFileLimitIsSharedWithItsTail() {
        val session = File(LinuxRuntime.logDir(app), "2026-11-16-01-battle-net").apply { mkdirs() }
        File(session, "session.log").writeText("droiddeck-battlenet: open (from the menu)\n")
        val agent = File(com.droiddeck.launcher.runtime.BattleNet.prefix(app), "pfx/drive_c/ProgramData/Battle.net/Agent")
        val switcher = File(agent, "Logs").apply { mkdirs() }
        val now = System.currentTimeMillis()
        for (i in 1..10) switcher.resolve("Agent-$i.log").apply {
            writeText("switcher argument[0]: '--session=$i'\n")
            setLastModified(now - i * 60_000L)
        }
        val log = File(agent, "Agent.9900/Logs").apply { mkdirs() }.resolve("Agent-11.log")
        try {
            log.bufferedWriter().use { out ->
                out.write("Agent started as Administrator\n")
                val chunk = "x".repeat(8191) + "\n"
                repeat(1100) { out.write(chunk) }
                out.write("Update failed with error 2113\n")
            }
            assertTrue(log.length() > 8L * 1024 * 1024)

            val zip = SessionLogShare.zipFolder(app, session)!!
            ZipFile(zip).use { archive ->
                val shared = archive.getInputStream(archive.getEntry("battlenet/agent/Agent.9900/Agent-11.log")!!).bufferedReader().readText()
                assertTrue(shared.startsWith("Agent started as Administrator"))
                assertTrue(shared.contains("diagnostic file truncated"))
                assertTrue(shared.trimEnd().endsWith("Update failed with error 2113"))
                val agentEntries = archive.entries().toList().map { it.name }.filter { it.startsWith("battlenet/agent/") }
                assertEquals(10, agentEntries.size)
                assertEquals((1..9).map { "Agent-$it.log" }.toSet(), agentEntries.filterNot { it.contains("Agent.9900") }.map { it.substringAfterLast('/') }.toSet())
            }
        } finally {
            SessionLogShare.clear(app)
            session.deleteRecursively()
            agent.deleteRecursively()
        }
    }

    @Test fun theSharePassChangesNothingInACleanLine() {
        val line = "dxvk: Device 0x5 (Adreno 750) https://github.com/doitsujin/dxvk/releases code 403"
        assertEquals(line, com.droiddeck.launcher.core.LogRedactor.redactForShare(line))
    }

    private fun olderFolder(parent: File, name: String, marker: String = ".scrubbed-2"): File {
        val dir = File(parent, name).apply { mkdirs() }
        File(dir, marker).writeText("scrubbed earlier\n")
        File(dir, SessionArtifacts.SCRUBBED_TREE_MARKER).writeText("rules 2\n")
        File(dir, "steam").apply { mkdirs() }.resolve("webhelper_js.txt").writeText(
            "[2026-10-01 20:00:00] SteamUI: INFO: Login: OnLoginStateChange someone.masked@example.com 2 1 0 0\n" +
                "[2026-10-01 20:00:01] SteamUI: INFO: Login: OnLoginStateChange maskeduser42 2 1 0 0\n" +
                "[2026-10-01 20:00:02] SteamUI: INFO: Login: OnLoginStateChange  0 1 0 0\n" +
                "0024:trace:seh:dispatch_exception code=c0000005 flags=0\n"
        )
        return dir
    }

    private fun assertScrubbed(dir: File) {
        val text = File(dir, "steam/webhelper_js.txt").readText()
        for (secret in listOf("someone.masked", "example.com", "maskeduser42")) assertFalse("$secret survived in $dir", text.contains(secret))
        assertTrue(text.contains("Login: OnLoginStateChange <redacted:account> 2 1 0 0"))
        assertTrue(text.contains("Login: OnLoginStateChange  0 1 0 0"))
        assertTrue(text.contains("code=c0000005"))
        val markers = dir.list()!!.filter { it.startsWith(".scrubbed-") && it != SessionArtifacts.SCRUBBED_TREE_MARKER }
        assertEquals("$dir", listOf(".scrubbed-r${com.droiddeck.launcher.core.LogRedactor.RULES_VERSION}"), markers)
        assertTrue(File(dir, SessionArtifacts.SCRUBBED_TREE_MARKER).readText()
            .startsWith("rules ${com.droiddeck.launcher.core.LogRedactor.RULES_VERSION}\n"))
    }

    @Test fun aFolderMarkedUnderOlderRulesIsScrubbedAgainAtStart() {
        val dir = olderFolder(LinuxRuntime.logDir(app), "2026-10-01-01-steam")
        SessionArtifacts.scrubOlder(app)
        assertScrubbed(dir)
    }

    @Test fun everyMigratedFolderIsScrubbedUnderTheCurrentRulesInOneStart() {
        val legacy = LinuxRuntime.legacyLogDir().apply { mkdirs() }
        val names = (1..9).map { "2026-10-0${it}-01-steam" }
        names.forEachIndexed { i, name ->
            olderFolder(legacy, name, marker = listOf(".scrubbed-2", ".scrubbed-1", ".scrubbed-r${com.droiddeck.launcher.core.LogRedactor.RULES_VERSION}")[i % 3])
        }
        File(legacy, "Saves").apply { mkdirs() }.resolve("keep.txt").writeText("save\n")

        LogMigration.run(app)
        SessionArtifacts.scrubOlder(app)

        val logs = LinuxRuntime.logDir(app)
        for (name in names) assertScrubbed(File(logs, name))
        assertEquals(listOf("Saves"), legacy.list()!!.toList())
    }
}
