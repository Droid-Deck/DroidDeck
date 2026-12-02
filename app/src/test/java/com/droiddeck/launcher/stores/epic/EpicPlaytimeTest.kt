package com.droiddeck.launcher.stores.epic

import android.app.Application
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SteamLocalConfig
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class EpicPlaytimeTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun pullAndSessionEndUseTheParsedMinutes() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val server = Server().apply { reply = totals("game" to 103279) }

        server.pull()
        assertEquals(1721L, minutes(file, appId))

        writeConfig(file, appId to 1736L)
        server.reply = totals("game" to 103879)
        server.pull()
        assertEquals(1746L, minutes(file, appId))
        server.reply = totals("game" to 104479)
        server.end()

        assertEquals(1746L, minutes(file, appId))
        assertEquals(listOf(Upload("A", "game", 5)), server.uploads)
    }

    @Test
    fun failedRequestsPreserveTheFileAndPendingMinutes() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server()

        val before = file.readText()
        server.reply = null
        server.pull()
        assertEquals(before, file.readText())
        server.reply = totals("game" to 6000)
        server.pull()
        writeConfig(file, appId to 130L)
        val afterPlaying = file.readText()

        for (failed in listOf(null, "{}", "[] invalid", """[{"artifactId":"game"}]""")) {
            server.reply = failed
            server.pull()
            server.end()
            assertEquals(afterPlaying, file.readText())
            assertTrue(server.uploads.isEmpty())
        }

        server.reply = totals("game" to 7200)
        server.acceptUpload = false
        server.end()
        assertEquals(130L, minutes(file, appId))
        server.acceptUpload = true
        server.end()
        assertEquals(List(2) { Upload("A", "game", 10) }, server.uploads)
    }

    @Test
    fun uploadsTheFirstSessionWhenTheShortcutHasNoPlaytimeBlock() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val before = file.readText()
        val server = Server()

        server.pull()
        assertEquals(before, file.readText())
        writeConfig(file, appId to 15L)
        server.end()
        server.pull()
        server.end()

        assertEquals(15L, minutes(file, appId))
        assertEquals(listOf(Upload("A", "game", 15)), server.uploads)
    }

    @Test
    fun switchingAccountsRebasesEachShortcutSeparately() {
        val first = install("first", 2154891481L)
        val second = install("second", 2154891482L)
        val file = steamFile().also { writeConfig(it) }
        val server = Server()

        signIn("B")
        server.reply = totals("second" to 1200)
        server.pull()
        assertEquals(20L, minutes(file, second))
        signIn("A")
        server.reply = totals("first" to 1800, "second" to 7200)
        server.pull()
        assertEquals(30L, minutes(file, first))
        assertEquals(120L, minutes(file, second))

        signIn("B")
        server.reply = totals("second" to 1200)
        server.pull()
        assertEquals(0L, minutes(file, first))
        assertEquals(20L, minutes(file, second))
        server.end()

        assertEquals(20L, minutes(file, second))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun onePullRefreshesEveryInstalledGame() {
        signIn("A")
        val first = install("first", 2154891481L)
        val second = install("second", 2154891482L)
        val file = steamFile().also { writeConfig(it, first to 100L, second to 50L) }
        val server = Server().apply { reply = totals("first" to 6000, "second" to 10800) }

        server.pull()
        assertEquals(100L, minutes(file, first))
        assertEquals(180L, minutes(file, second))
    }

    @Test
    fun sessionEndUploadsEachGamesOwnGainAndNothingForAGameThatDidNotMove() {
        signIn("A")
        val first = install("first", 2154891481L)
        val second = install("second", 2154891482L)
        val idle = install("idle", 2154891483L)
        val file = steamFile().also { writeConfig(it) }
        val server = Server().apply { reply = totals("first" to 6000, "second" to 3000, "idle" to 9000) }
        server.pull()
        // only the first two were played this session; "idle" stays where its sync left it
        writeConfig(file, first to 130L, second to 75L, idle to 150L)

        server.end()

        assertEquals(130L, minutes(file, first))
        assertEquals(75L, minutes(file, second))
        assertEquals(150L, minutes(file, idle))
        assertEquals(listOf(Upload("A", "first", 30), Upload("A", "second", 25)), server.uploads)
    }

    @Test
    fun invalidationDropsRecordsAnotherAccountOwns() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply { reply = totals("game" to 6000) }
        server.pull()

        // a launch without an exchange code (EOS off, failed exchange, sign-out) purges before anything else
        signIn("B")
        EpicPlaytime.invalidate(app)
        server.reply = totals("game" to 6000)
        server.end()
        assertTrue(server.uploads.isEmpty())

        signIn("A")
        server.pull()
        server.end()
        assertEquals(100L, minutes(file, appId))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun aGameWithoutAShortcutIsLeftAlone() {
        signIn("A")
        val appId = install("game", 2154891481L)
        // uninstall the shortcut again: Steam has nowhere to show this game's playtime
        shortcuts.remove(2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply { reply = totals("game" to 7200) }

        server.pull()
        server.end()

        assertEquals(100L, minutes(file, appId))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun failedAccountSwitchCannotUploadToEitherAccount() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val server = Server().apply { reply = totals("game" to 6000) }
        server.pull()

        signIn("B")
        server.reply = null
        server.pull()
        assertEquals(100L, minutes(file, appId))
        writeConfig(file, appId to 130L)
        server.reply = "[]"
        server.end()
        assertTrue(server.uploads.isEmpty())

        signIn("A")
        server.reply = totals("game" to 6000)
        server.pull()
        server.end()
        assertEquals(100L, minutes(file, appId))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun changingSteamUsersDoesNotReuseTheOtherFilesBase() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val first = steamFile().also { writeConfig(it) }
        val server = Server().apply { reply = totals("game" to 6000) }
        server.pull()
        writeConfig(first, appId to 110L)

        val second = steamFile(456).also { writeConfig(it, appId to 400L) }
        server.end()
        assertEquals(400L, minutes(second, appId))
        server.pull()
        assertEquals(100L, minutes(second, appId))
        assertEquals(110L, minutes(first, appId))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun legacyBasesCannotAuthorizeAnUpload() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 75L) }
        EpicPrefs.get(app).edit().putString("playAccount", "A").putLong("playBase:A:game", 20L).apply()
        val server = Server().apply { reply = totals("game" to 1200) }

        server.end()
        assertEquals(75L, minutes(file, appId))
        server.pull()
        server.end()
        assertEquals(20L, minutes(file, appId))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun skipsDiskEditsIfSteamStartsDuringTheRequest() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        try {
            EpicPlaytime.pull(app) { _, _ ->
                SessionState.phase = SessionPhase.STARTING_GUEST
                totals("game" to 7200)
            }
            assertEquals(100L, minutes(file, appId))
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }
    }

    private fun signIn(account: String) {
        EpicCredentialStore.save(app, EpicCredentialStore.TokenResult("token-$account", null, account, account, 0), merge = false)
    }

    private fun install(artifact: String, appId: Long): Int {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.EPIC), artifact).apply { mkdirs() }
        StoreGameSidecar(Store.EPIC, artifact, artifact, "game.exe").write(folder)
        return SessionPrefs.addedGameAppId(app, folder.path, appId).also { shortcuts += it }.toInt()
    }

    /** app ids whose shortcut exists in Steam, which is what tells the sync that Steam has somewhere to show a playtime. */
    private val shortcuts = mutableSetOf<Long>()

    private fun writeShortcuts(root: File) {
        val config = AddedGames.accountConfig(root) ?: return
        config.mkdirs()
        val games = JSONObject().apply { shortcuts.forEach { put(it.toString(), JSONObject()) } }
        File(config, ".droiddeck-shortcuts.json").writeText(JSONObject().put("games", games).toString())
    }

    private fun steamFile(account: Long = 123): File {
        val root = SessionPrefs.activeSteamRoot(app)
        File(root, "config/loginusers.vdf").apply {
            parentFile!!.mkdirs()
            writeText("\"users\"\n{\n\"${76561197960265728L + account}\"\n{\n\"MostRecent\"\t\"1\"\n}\n}\n")
        }
        writeShortcuts(root)
        return File(root, "userdata/$account/config/localconfig.vdf").apply { parentFile!!.mkdirs() }
    }

    private fun writeConfig(file: File, vararg games: Pair<Int, Long>) {
        file.writeText(buildString {
            append("\"UserLocalConfigStore\"\n{\n\t\"apps\"\n\t{\n")
            for ((appId, minutes) in games) append("\t\t\"$appId\"\n\t\t{\n\t\t\t\"Playtime\"\t\t\"$minutes\"\n\t\t}\n")
            append("\t}\n}\n")
        })
    }

    private fun minutes(file: File, appId: Int): Long? = SteamLocalConfig.appStats(file.readText(), appId)?.playtimeMinutes

    private fun totals(vararg entries: Pair<String, Long>): String = entries.joinToString(",", "[", "]") { (artifact, seconds) ->
        """{"artifactId":"$artifact","totalTime":$seconds}"""
    }

    private data class Upload(val account: String, val game: String, val minutes: Long)

    private inner class Server {
        var reply: String? = "[]"
        var acceptUpload = true
        val uploads = mutableListOf<Upload>()

        fun pull() = EpicPlaytime.pull(app, ::fetch)

        fun end() = EpicPlaytime.syncAfterSession(app, ::fetch) { account, token, payload ->
            assertEquals("token-$account", token)
            val session = JSONObject(payload).getJSONArray("playtimeAddList").getJSONObject(0)
            val start = Instant.parse(session.getString("startTime"))
            val end = Instant.parse(session.getString("endTime"))
            uploads.add(Upload(account, session.getString("artifactId"), (end.epochSecond - start.epochSecond) / 60))
            acceptUpload
        }

        private fun fetch(account: String, token: String): String? {
            assertEquals("token-$account", token)
            return reply
        }
    }
}
