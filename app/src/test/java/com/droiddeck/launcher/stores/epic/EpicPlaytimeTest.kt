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
import com.droiddeck.launcher.stores.StoreNet.PutResult
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class EpicPlaytimeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var started: EpicPlaytime.Start? = null

    @Test
    fun onlyTheGamesSteamCountedUpArePushedAndRefreshed() {
        signIn("A")
        val played = install("played", 2154891481L)
        val idle = install("idle", 2154891482L)
        val broken = install("broken", 2154891483L)
        val file = steamFile().also {
            writeConfig(it, played to 100L, idle to 50L, broken to 755L)
            it.writeText(it.readText().replace("\"755\"", "\"abc\""))
        }
        val server = Server().apply { reply = totals("played" to 108_000, "idle" to 9000, "broken" to 60_000) }

        startSession()
        writeConfig(file, played to 130L, idle to 50L, broken to 755L)
        server.end()

        assertEquals(listOf(Upload("A", "played", 30)), server.uploads)
        assertEquals(1830L, minutes(file, played))
        assertEquals(50L, minutes(file, idle))
        assertEquals(755L, minutes(file, broken))
        assertEquals(1, server.fetches)
    }

    @Test
    fun aSessionThatMovedNoEpicGameMakesNoRequest() {
        signIn("A")
        val epic = install("epic", 2154891481L)
        val other = installPlain(2154891482L)
        val file = steamFile().also { writeConfig(it, epic to 100L, other to 10L) }
        val server = Server()

        startSession()
        writeConfig(file, epic to 100L, other to 45L)
        server.end()

        assertEquals(0, server.fetches)
        assertTrue(server.uploads.isEmpty())
        assertEquals(45L, minutes(file, other))
    }

    @Test
    fun anUnansweredUploadIsNotResentOnceTheServerTotalShowsIt() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply {
            result = PutResult.UNKNOWN
            replies += listOf(totals("epic" to 6000), totals("epic" to 7800))
        }

        startSession()
        writeConfig(file, appId to 130L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)

        startSession()
        server.end()
        assertEquals(1, server.uploads.size)
        assertEquals(130L, minutes(file, appId))
    }

    @Test
    fun anUnansweredUploadIsResentWhenTheServerTotalDidNotMove() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply {
            result = PutResult.UNKNOWN
            replies += listOf(totals("epic" to 6000), totals("epic" to 6000))
        }

        startSession()
        writeConfig(file, appId to 130L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)
        assertEquals(130L, minutes(file, appId))

        server.result = PutResult.ACCEPTED
        server.reply = totals("epic" to 6000)
        startSession()
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30), Upload("A", "epic", 30)), server.uploads)
        assertEquals(130L, minutes(file, appId))
    }

    @Test
    fun anUnansweredUploadNeitherConfirmedNorRefutedIsDropped() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply {
            result = PutResult.UNKNOWN
            replies += listOf(totals("epic" to 6000), null)
        }

        startSession()
        writeConfig(file, appId to 130L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)
        assertEquals(130L, minutes(file, appId))

        server.result = PutResult.ACCEPTED
        server.reply = totals("epic" to 6000)
        startSession()
        server.end()
        assertEquals(1, server.uploads.size)
    }

    @Test
    fun aRefusedUploadIsResentWithTheNextSessionsGain() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply {
            result = PutResult.REJECTED
            reply = totals("epic" to 6000)
        }

        startSession()
        writeConfig(file, appId to 130L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)
        assertEquals(130L, minutes(file, appId))

        server.result = PutResult.ACCEPTED
        startSession()
        writeConfig(file, appId to 140L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30), Upload("A", "epic", 40)), server.uploads)
        assertEquals(140L, minutes(file, appId))
    }

    @Test
    fun aFailedTotalRequestKeepsTheMinutesForTheNextSession() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply { reply = null }

        startSession()
        writeConfig(file, appId to 115L)
        server.end()
        assertTrue(server.uploads.isEmpty())
        assertEquals(1, server.fetches)

        server.reply = totals("epic" to 108_000)
        startSession()
        server.end()
        assertEquals(listOf(Upload("A", "epic", 15)), server.uploads)
        assertEquals(1815L, minutes(file, appId))
        assertFalse(EpicPrefs.get(app).contains("playPendingTarget:A:epic"))
    }

    @Test
    fun aRefusedRetryStillShowsTheFetchedServerTotal() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply { reply = null }

        startSession()
        writeConfig(file, appId to 115L)
        server.end()
        assertTrue(server.uploads.isEmpty())

        server.reply = totals("epic" to 108_000)
        server.result = PutResult.REJECTED
        startSession()
        server.end()
        assertEquals(listOf(Upload("A", "epic", 15)), server.uploads)
        assertEquals(1815L, minutes(file, appId))
        assertEquals(15L, EpicPrefs.get(app).getLong("playPending:A:epic", 0L))
        assertTrue(EpicPrefs.get(app).contains("playPendingTarget:A:epic"))

        server.result = PutResult.ACCEPTED
        startSession()
        server.end()
        assertEquals(listOf(Upload("A", "epic", 15), Upload("A", "epic", 15)), server.uploads)
        assertEquals(1815L, minutes(file, appId))
        assertFalse(EpicPrefs.get(app).contains("playPendingTarget:A:epic"))
    }

    @Test
    fun aSessionThatEndedUnderAnotherAccountIsSkipped() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server()

        startSession()
        signIn("B")
        writeConfig(file, appId to 130L)
        server.end()

        assertTrue(server.uploads.isEmpty())
        assertEquals(0, server.fetches)
        assertEquals(130L, minutes(file, appId))
    }

    @Test
    fun anotherAccountsWaitingMinutesAreDroppedWhenItTakesOver() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply {
            result = PutResult.REJECTED
            reply = totals("epic" to 6000)
        }

        startSession()
        writeConfig(file, appId to 130L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)

        signIn("B")
        server.result = PutResult.ACCEPTED
        startSession()
        writeConfig(file, appId to 150L)
        server.end()
        assertEquals(listOf(Upload("A", "epic", 30), Upload("B", "epic", 20)), server.uploads)

        signIn("A")
        startSession()
        server.end()
        assertEquals(2, server.uploads.size)
    }

    @Test
    fun aSteamAccountChangeMidSessionLeavesBothFilesAlone() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val first = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server()

        startSession()
        val second = steamFile(456).also { writeConfig(it, appId to 400L) }
        server.end()

        assertTrue(server.uploads.isEmpty())
        assertEquals(0, server.fetches)
        assertEquals(100L, minutes(first, appId))
        assertEquals(400L, minutes(second, appId))
    }

    @Test
    fun withoutASnapshotNothingIsReadOrSent() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server()

        writeConfig(file, appId to 130L)
        server.end()

        assertEquals(0, server.fetches)
        assertTrue(server.uploads.isEmpty())
        assertEquals(130L, minutes(file, appId))
    }

    @Test
    fun aSteamRestartDefersTheDisplayUntilAStopWithNoNewMinutes() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply { reply = totals("epic" to 108_000) }

        startSession()
        writeConfig(file, appId to 130L)
        val gains = stopSession()
        writeConfig(file, appId to 145L)
        try {
            EpicPlaytime.sessionEnded(app, gains, server::fetch) { a, t, p ->
                server.record(a, t, p).also {
                    SessionState.phase = SessionPhase.STARTING_GUEST
                    startSession()
                }
            }
            assertEquals(145L, minutes(file, appId))
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }

        server.end()
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)
        assertEquals(1, server.fetches)
        assertEquals(1830L, minutes(file, appId))
    }

    @Test
    fun aDeferredDisplayIsOnlyAppliedToTheSameAccountsEvenWithoutASnapshot() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server().apply { reply = totals("epic" to 108_000) }
        startSession()
        writeConfig(file, appId to 130L)
        try {
            SessionState.phase = SessionPhase.STARTING_GUEST
            server.end()
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }

        signIn("B")
        server.end()
        assertEquals(130L, minutes(file, appId))

        signIn("A")
        val otherFile = steamFile(456).also { writeConfig(it, appId to 400L) }
        server.end()
        assertEquals(130L, minutes(file, appId))
        assertEquals(400L, minutes(otherFile, appId))

        steamFile()
        server.end()
        assertEquals(1830L, minutes(file, appId))
        assertEquals(listOf(Upload("A", "epic", 30)), server.uploads)
        assertEquals(1, server.fetches)
    }

    @Test
    fun retiredBaseRecordsAreRemoved() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        EpicPrefs.get(app).edit()
            .putString("playOwner:x", "A")
            .putLong("playFileBase:x", 20L)
            .putLong("playPending:B:epic", 5L)
            .apply()
        val server = Server().apply { reply = totals("epic" to 6000) }

        startSession()
        writeConfig(file, appId to 130L)
        server.end()

        val keys = EpicPrefs.get(app).all.keys
        assertFalse("playOwner:x" in keys)
        assertFalse("playFileBase:x" in keys)
        assertFalse("playPending:B:epic" in keys)
        assertFalse("playPending:A:epic" in keys)
    }

    @Test
    fun twoGamesPlayedInOneSessionEachPushTheirOwnGain() {
        signIn("A")
        val first = install("first", 2154891481L)
        val second = install("second", 2154891482L)
        val file = steamFile().also { writeConfig(it, first to 100L, second to 50L) }
        val server = Server().apply { reply = totals("first" to 6000, "second" to 3000) }

        startSession()
        writeConfig(file, first to 130L, second to 75L)
        server.end()

        assertEquals(listOf(Upload("A", "first", 30), Upload("A", "second", 25)), server.uploads)
        assertEquals(130L, minutes(file, first))
        assertEquals(75L, minutes(file, second))
    }

    @Test
    fun aMissingTokenKeepsTheMinutesForTheNextSession() {
        // expired, with a refresh token that cannot be refreshed here: there is no token to send with
        EpicCredentialStore.save(app, EpicCredentialStore.TokenResult("token-A", "refresh", "A", "A", System.currentTimeMillis() - 3_600_000L), merge = false)
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        val server = Server()
        startSession()
        writeConfig(file, appId to 115L)

        server.end()

        assertEquals(0, server.fetches)
        assertTrue(server.uploads.isEmpty())
        assertEquals(15L, EpicPrefs.get(app).getLong("playPending:A:epic", 0L))

        signIn("A")
        server.reply = totals("epic" to 6000)
        startSession()
        server.end()
        assertEquals(listOf(Upload("A", "epic", 15)), server.uploads)
    }

    @Test
    fun anUnconfirmedUploadAddsNothingToTheDisplay() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 100L) }
        // 1800 minutes on the server while Steam shows 100; the upload goes unanswered and so does the check on it
        val server = Server().apply { result = PutResult.UNKNOWN }
        server.replies += totals("epic" to 108_000)
        server.replies += null
        startSession()
        writeConfig(file, appId to 130L)

        server.end()

        assertEquals(1800L, minutes(file, appId))
    }

    @Test
    fun downloadedSeedsServerTotalAndPendingWhenCounterIsAbsent() {
        signIn("A")
        val plain = install("plain", 2154891481L)
        val withPending = install("pending", 2154891482L)
        val file = steamFile().also { writeConfig(it) }
        EpicPrefs.get(app).edit().putLong("playPending:A:pending", 15L).apply()
        val server = Server().apply { reply = totals("plain" to 108_000, "pending" to 108_000) }

        EpicPlaytime.downloaded(app, epicFolder("plain"), server::fetch)
        EpicPlaytime.downloaded(app, epicFolder("pending"), server::fetch)

        assertEquals(2, server.fetches)
        assertTrue(server.uploads.isEmpty())
        assertEquals(1800L, minutes(file, plain))
        assertEquals(1815L, minutes(file, withPending))
    }

    @Test
    fun downloadedLeavesExistingOrUnreadableCounterAloneWithoutRequest() {
        signIn("A")
        val existing = install("existing", 2154891481L)
        val broken = install("broken", 2154891482L)
        val file = steamFile().also {
            writeConfig(it, existing to 50L, broken to 755L)
            it.writeText(it.readText().replace("\"755\"", "\"abc\""))
        }
        val before = file.readText()
        val server = Server().apply { reply = totals("existing" to 108_000, "broken" to 108_000) }

        EpicPlaytime.downloaded(app, epicFolder("existing"), server::fetch)
        EpicPlaytime.downloaded(app, epicFolder("broken"), server::fetch)

        assertEquals(0, server.fetches)
        assertEquals(before, file.readText())
        assertEquals(50L, minutes(file, existing))
    }

    @Test
    fun downloadedSkipsWhenSteamIsRunningFileIsMissingOrServerHasNoMinutes() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile()
        val server = Server().apply { reply = totals("epic" to 108_000) }

        EpicPlaytime.downloaded(app, epicFolder("epic"), server::fetch)
        assertEquals(0, server.fetches)
        assertFalse(file.exists())

        writeConfig(file)
        val before = file.readText()
        try {
            SessionState.phase = SessionPhase.STARTING_GUEST
            EpicPlaytime.downloaded(app, epicFolder("epic"), server::fetch)
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }
        assertEquals(0, server.fetches)
        assertEquals(before, file.readText())

        server.replies += listOf("[]", totals("epic" to 59))
        EpicPlaytime.downloaded(app, epicFolder("epic"), server::fetch)
        EpicPlaytime.downloaded(app, epicFolder("epic"), server::fetch)
        assertEquals(2, server.fetches)
        assertEquals(before, file.readText())
        assertNull(minutes(file, appId))
    }

    @Test
    fun downloadedSkipsWriteWhenSteamStartsDuringFetch() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val before = file.readText()
        val server = Server().apply { reply = totals("epic" to 108_000) }

        try {
            EpicPlaytime.downloaded(app, epicFolder("epic")) { account, token ->
                server.fetch(account, token).also { SessionState.phase = SessionPhase.STARTING_GUEST }
            }
        } finally {
            SessionState.phase = SessionPhase.IDLE
        }

        assertEquals(1, server.fetches)
        assertEquals(before, file.readText())
        assertNull(minutes(file, appId))
    }

    @Test
    fun downloadedSkipsWriteWhenAccountChangesDuringFetch() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val before = file.readText()
        val server = Server().apply { reply = totals("epic" to 108_000) }

        EpicPlaytime.downloaded(app, epicFolder("epic")) { account, token ->
            server.fetch(account, token).also { signIn("B") }
        }

        assertEquals(1, server.fetches)
        assertEquals(before, file.readText())
        assertNull(minutes(file, appId))
    }

    @Test
    fun downloadedSkipsWriteWhenActiveSteamConfigChangesDuringFetch() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val before = file.readText()
        val server = Server().apply { reply = totals("epic" to 108_000) }
        try {
            EpicPlaytime.downloaded(app, epicFolder("epic")) { account, token ->
                server.fetch(account, token).also { SessionPrefs.setSteamClientArch(app, "x86_64") }
            }
            assertEquals(before, file.readText())
            assertNull(minutes(file, appId))
        } finally {
            SessionPrefs.setSteamClientArch(app, "arm64")
        }
    }

    @Test
    fun downloadedRequiresServerEntryEvenWithPendingMinutes() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        val before = file.readText()
        EpicPrefs.get(app).edit().putLong("playPending:A:epic", 15L).apply()
        val server = Server().apply { reply = "[]" }

        EpicPlaytime.downloaded(app, epicFolder("epic"), server::fetch)

        assertEquals(1, server.fetches)
        assertEquals(before, file.readText())
        assertNull(minutes(file, appId))
    }

    @Test
    fun downloadedSeedsBeforeTheShortcutHasReachedSteam() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it) }
        File(AddedGames.accountConfig(SessionPrefs.activeSteamRoot(app))!!, ".droiddeck-shortcuts.json").delete()
        val server = Server().apply { reply = totals("epic" to 108_000) }

        EpicPlaytime.downloaded(app, epicFolder("epic"), server::fetch)

        assertEquals(1, server.fetches)
        assertEquals(1800L, minutes(file, appId))
    }

    @Test
    fun aGameTheListingGivesSteamIsSettledBeforeItsShortcutRecordExists() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 10L) }
        File(AddedGames.accountConfig(SessionPrefs.activeSteamRoot(app))!!, ".droiddeck-shortcuts.json").delete()
        writeListing(appId.toLong() and 0xFFFFFFFFL)
        val server = Server().apply { reply = totals("epic" to 600) }

        started = EpicPlaytime.sessionStarted(app, includeLaunchListing = true)
        writeConfig(file, appId to 12L)
        server.end()

        assertEquals(listOf(Upload("A", "epic", 2)), server.uploads)
        assertEquals(12L, minutes(file, appId))
    }

    @Test
    fun aListingGameIsLeftOutWhenTheSessionDoesNotIncludeIt() {
        signIn("A")
        val appId = install("epic", 2154891481L)
        val file = steamFile().also { writeConfig(it, appId to 10L) }
        File(AddedGames.accountConfig(SessionPrefs.activeSteamRoot(app))!!, ".droiddeck-shortcuts.json").delete()
        writeListing(appId.toLong() and 0xFFFFFFFFL)
        val server = Server()

        startSession()
        writeConfig(file, appId to 12L)
        server.end()

        assertTrue(server.uploads.isEmpty())
        assertEquals(0, server.fetches)
    }

    /** The listing the guest receives at start, which is where a game without a shortcut record yet is announced. */
    private fun writeListing(vararg appIds: Long) {
        val file = File(app.filesDir, "session/added-games.json").apply { parentFile!!.mkdirs() }
        file.writeText(appIds.joinToString(",", "[", "]") { """{"name":"game","exe":"/x","folder":"/x","dir":"/x","appid":$it,"seen":0}""" })
    }

    private fun startSession() {
        started = EpicPlaytime.sessionStarted(app)
    }

    private fun stopSession(): EpicPlaytime.Gains? {
        val snapshot = started
        started = null
        return EpicPlaytime.sessionStopped(snapshot)
    }

    private fun signIn(account: String) {
        EpicCredentialStore.save(app, EpicCredentialStore.TokenResult("token-$account", null, account, account, 0), merge = false)
    }

    private fun epicFolder(artifact: String): File =
        File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.EPIC), artifact)

    private fun install(artifact: String, appId: Long): Int {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = epicFolder(artifact).apply { mkdirs() }
        StoreGameSidecar(Store.EPIC, artifact, artifact, "game.exe").write(folder)
        return SessionPrefs.addedGameAppId(app, folder.path, appId).also { shortcuts += it }.toInt()
    }

    private fun installPlain(appId: Long): Int {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.EPIC), "plain").apply { mkdirs() }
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
        val replies = ArrayDeque<String?>()
        var result = PutResult.ACCEPTED
        val uploads = mutableListOf<Upload>()
        var fetches = 0

        fun fetch(account: String, token: String): String? {
            assertEquals("token-$account", token)
            fetches++
            return if (replies.isEmpty()) reply else replies.removeFirst()
        }

        fun record(account: String, token: String, payload: String): PutResult {
            assertEquals("token-$account", token)
            val session = JSONObject(payload).getJSONArray("playtimeAddList").getJSONObject(0)
            val start = Instant.parse(session.getString("startTime"))
            val end = Instant.parse(session.getString("endTime"))
            uploads.add(Upload(account, session.getString("artifactId"), (end.epochSecond - start.epochSecond) / 60))
            return result
        }

        fun end() = EpicPlaytime.sessionEnded(app, stopSession(), ::fetch, ::record)
    }
}
