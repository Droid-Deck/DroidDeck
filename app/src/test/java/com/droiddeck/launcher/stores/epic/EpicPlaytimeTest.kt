package com.droiddeck.launcher.stores.epic

import android.app.Application
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SteamLocalConfig
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun floorsSecondsToMinutes() {
        assertEquals(1721L, EpicPlaytime.steamMinutes(103279L))
        assertEquals(2L, EpicPlaytime.steamMinutes(120L))
        assertEquals(0L, EpicPlaytime.steamMinutes(59L))
        assertEquals(0L, EpicPlaytime.steamMinutes(0L))
    }

    @Test
    fun parsesTheAllEndpointArray() {
        val totals = EpicPlaytime.parseMinutes(
            """
            [
              {"accountId": "a", "artifactId": "e8bbb84be35640cda646233152ff3428", "totalTime": 103279},
              {"accountId": "a", "artifactId": "Catnip", "totalTime": 647},
              {"accountId": "a", "artifactId": "NoTime", "totalTime": 0}
            ]
            """.trimIndent(),
        )!!
        assertEquals(1721L, totals["e8bbb84be35640cda646233152ff3428"])
        assertEquals(10L, totals["Catnip"])
        assertEquals(0L, totals["NoTime"])
        assertEquals(null, totals["missing"])
    }

    @Test
    fun distinguishesInvalidResponsesFromAnEmptyLibrary() {
        assertEquals(emptyMap<String, Long>(), EpicPlaytime.parseMinutes("[]"))
        for (invalid in listOf("", "not json", "{}", "[] invalid", "[1]", """[{"artifactId":"A"}]""")) {
            assertNull(EpicPlaytime.parseMinutes(invalid))
        }
    }

    @Test
    fun firstSyncOverwritesToTheServerTotalIgnoringLocalHistory() {
        assertEquals(EpicPlaytime.SyncPlan(1721L, 1721L), EpicPlaytime.syncPlan(base = null, current = 120L, epic = 1721L))
        assertEquals(EpicPlaytime.SyncPlan(60L, 60L), EpicPlaytime.syncPlan(base = null, current = 120L, epic = 60L))
    }

    @Test
    fun firstSyncCanSaveABaseWithoutWritingTheFile() {
        assertEquals(EpicPlaytime.SyncPlan(null, 0L), EpicPlaytime.syncPlan(base = null, current = 0L, epic = 0L))
        assertEquals(EpicPlaytime.SyncPlan(null, 60L), EpicPlaytime.syncPlan(base = null, current = 60L, epic = 60L))
    }

    @Test
    fun serverGrowthCarriesLocalResidualForward() {
        // server grew by 20 (PC) while 30 local minutes were never uploaded: 120 + 20 = 140
        assertEquals(EpicPlaytime.SyncPlan(140L, 120L), EpicPlaytime.syncPlan(base = 100L, current = 120L, epic = 120L))
        // steady state writes nothing
        assertEquals(EpicPlaytime.SyncPlan(null, 1721L), EpicPlaytime.syncPlan(base = 1721L, current = 1721L, epic = 1721L))
    }

    @Test
    fun restoresASteamFileThatLostItsValue() {
        // cloud rollback / wiped file: the server still knows 1721, restore it
        assertEquals(EpicPlaytime.SyncPlan(1721L, 1721L), EpicPlaytime.syncPlan(base = 1721L, current = 0L, epic = 1721L))
    }

    @Test
    fun sessionEndUploadsMinutesSinceTheLastSync() {
        // plain session: 60 minutes played, nothing on the server grew
        assertEquals(EpicPlaytime.EndPlan(null, 60L), EpicPlaytime.endPlan(base = 100L, current = 160L, epic = 100L))
        // failed upload earlier: 60 + 30 go out together
        assertEquals(EpicPlaytime.EndPlan(null, 90L), EpicPlaytime.endPlan(base = 100L, current = 190L, epic = 100L))
    }

    @Test
    fun sessionEndAdoptsServerGrowthAndUploadsTheResidual() {
        // the PC added 20 while this device played 30: write 150, upload the 30 played here
        assertEquals(EpicPlaytime.EndPlan(150L, 30L), EpicPlaytime.endPlan(base = 100L, current = 130L, epic = 120L))
        // nothing happened at all
        assertEquals(EpicPlaytime.EndPlan(null, 0L), EpicPlaytime.endPlan(base = 1721L, current = 1721L, epic = 1721L))
    }

    @Test
    fun pullAndSessionEndUseTheParsedMinutes() {
        signIn("A")
        val appId = install("game", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val server = Server().apply { reply = totals("game" to 103279) }

        server.pull("game")
        assertEquals(1721L, minutes(file, appId))

        writeConfig(file, appId to 1736L)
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

        for (failed in listOf(null, "{\"error\":\"unavailable\"}")) {
            server.reply = failed
            server.pull("game")
            server.end()
            assertEquals(afterPlaying, file.readText())
            assertTrue(server.uploads.isEmpty())
        }

        server.reply = totals("game" to 6000)
        server.end()
        assertEquals(listOf(Upload("A", "game", 30)), server.uploads)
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
        val uploads = mutableListOf<Upload>()

        fun pull(artifact: String) = EpicPlaytime.pull(app, artifact, ::fetch)

        fun end() = EpicPlaytime.syncAfterSession(app, ::fetch) { account, token, payload ->
            assertEquals("token-$account", token)
            val session = JSONObject(payload).getJSONArray("playtimeAddList").getJSONObject(0)
            val start = Instant.parse(session.getString("startTime"))
            val end = Instant.parse(session.getString("endTime"))
            uploads.add(Upload(account, session.getString("artifactId"), (end.epochSecond - start.epochSecond) / 60))
            true
        }

        private fun fetch(account: String, token: String): String? {
            assertEquals("token-$account", token)
            return reply
        }
    }
}
