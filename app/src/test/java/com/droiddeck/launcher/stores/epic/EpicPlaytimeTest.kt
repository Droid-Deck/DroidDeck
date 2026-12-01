package com.droiddeck.launcher.stores.epic

import android.app.Application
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

        server.pull("game")
        assertEquals(1721L, minutes(file, appId))

        writeConfig(file, appId to 1736L)
        server.reply = totals("game" to 103879)
        server.pull("game")
        assertEquals(1746L, minutes(file, appId))
        server.reply = totals("game" to 104479)
        server.end()

        assertEquals(1756L, minutes(file, appId))
        assertEquals(listOf(Upload("A", "game", 15)), server.uploads)
    }

    @Test
    fun failedRequestsPreserveTheFileAndPendingMinutes() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server()

        val before = file.readText()
        server.reply = null
        server.pull("game")
        assertEquals(before, file.readText())
        server.reply = totals("game" to 6000)
        server.pull("game")
        writeConfig(file, appId to 130L)
        val afterPlaying = file.readText()

        for (failed in listOf(null, "{}", "[] invalid", """[{"artifactId":"game"}]""")) {
            server.reply = failed
            server.pull("game")
            server.end()
            assertEquals(afterPlaying, file.readText())
            assertTrue(server.uploads.isEmpty())
        }

        server.reply = totals("game" to 7200)
        server.acceptUpload = false
        server.end()
        assertEquals(150L, minutes(file, appId))
        server.acceptUpload = true
        server.end()
        assertEquals(List(2) { Upload("A", "game", 30) }, server.uploads)
    }

    @Test
    fun uploadsTheFirstSessionWhenTheShortcutHasNoPlaytimeBlock() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val before = file.readText()
        val server = Server()

        server.pull("game")
        assertEquals(before, file.readText())
        writeConfig(file, appId to 15L)
        server.end()
        server.pull("game")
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
        server.pull("second")
        signIn("A")
        server.reply = totals("first" to 1800, "second" to 7200)
        server.pull("first")
        server.pull("second")
        assertEquals(120L, minutes(file, second))

        signIn("B")
        server.reply = totals("second" to 1200)
        server.pull("first")
        assertEquals(0L, minutes(file, first))
        server.pull("second")
        server.end()

        assertEquals(20L, minutes(file, second))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun failedAccountSwitchCannotUploadToEitherAccount() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val server = Server().apply { reply = totals("game" to 6000) }
        server.pull("game")

        signIn("B")
        server.reply = null
        server.pull("game")
        assertEquals(100L, minutes(file, appId))
        writeConfig(file, appId to 130L)
        server.reply = "[]"
        server.end()
        assertTrue(server.uploads.isEmpty())

        signIn("A")
        server.reply = totals("game" to 6000)
        server.pull("game")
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
        server.pull("game")
        writeConfig(first, appId to 110L)

        val second = steamFile(456).also { writeConfig(it, appId to 400L) }
        server.end()
        assertEquals(400L, minutes(second, appId))
        server.pull("game")
        assertEquals(100L, minutes(second, appId))
        assertEquals(110L, minutes(first, appId))
        assertTrue(server.uploads.isEmpty())
    }

    @Test
    fun legacyBasesCannotAuthorizeAnUpload() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 75L) }
        EpicPrefs.get(app).edit().putString("playAccount", "A").putLong("playBase:A:game", 20L)
            .putString("playLastArtifact", "game").putInt("playLastAppId", appId).apply()
        val server = Server().apply { reply = totals("game" to 1200) }

        server.end()
        assertEquals(75L, minutes(file, appId))
        server.pull("game")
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
            EpicPlaytime.pull(app, "game") { _, _ ->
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
        return SessionPrefs.addedGameAppId(app, folder.path, appId).toInt()
    }

    private fun steamFile(account: Long = 123): File {
        val root = SessionPrefs.activeSteamRoot(app)
        File(root, "config/loginusers.vdf").apply {
            parentFile!!.mkdirs()
            writeText("\"users\"\n{\n\"${76561197960265728L + account}\"\n{\n\"MostRecent\"\t\"1\"\n}\n}\n")
        }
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

        fun pull(artifact: String) = EpicPlaytime.pull(app, artifact, ::fetch)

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
