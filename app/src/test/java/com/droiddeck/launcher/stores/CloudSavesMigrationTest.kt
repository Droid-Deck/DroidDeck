package com.droiddeck.launcher.stores

import com.droiddeck.launcher.stores.epic.EpicCredentialStore
import com.droiddeck.launcher.stores.epic.EpicPrefs
import com.droiddeck.launcher.stores.epic.EpicSaveRules
import com.droiddeck.launcher.stores.epic.EpicSaveSync
import com.droiddeck.launcher.stores.epic.ManifestModeException
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class CloudSavesMigrationTest {
    private val dir = Files.createTempDirectory("cloud-migrate").toFile()
    private fun entry(bytes: ByteArray) = CloudPlan.Entry(CloudSaves.md5(bytes), null, 1000L)
    private val app get() = RuntimeEnvironment.getApplication()
    private fun nested(name: String, path: String, text: String): File =
        File(dir, "$name/$path").apply { parentFile?.mkdirs(); writeText(text) }

    @Test fun movesOnlyFilesTheOldBaselineOwns() {
        val a = "old save".toByteArray()
        val game = "game wrote this".toByteArray()
        nested("saves", "a.dat", String(a))
        nested("saves", "game.dat", String(game))
        val base = mapOf("saves/a.dat" to entry(a))
        val result = CloudSaves.migrateNested(dir, "saves", base)!!
        assertEquals(1, result.moved)
        assertEquals(0, result.cleaned)
        assertEquals(String(a), File(dir, "a.dat").readText())
        assertEquals(String(game), File(dir, "saves/game.dat").readText())
        assertTrue("saves/a.dat" !in result.baseline)
        assertEquals(entry(a), result.baseline["a.dat"])
    }

    @Test fun anIdenticalLeftoverIsRemovedAndItsBaselineKeyRewritten() {
        val a = "old save".toByteArray()
        File(dir, "a.dat").writeText(String(a))
        nested("saves", "a.dat", String(a))
        val result = CloudSaves.migrateNested(dir, "saves", mapOf("saves/a.dat" to entry(a)))!!
        assertEquals(0, result.moved)
        assertEquals(1, result.cleaned)
        assertFalse(File(dir, "saves").exists())
        assertEquals(entry(a), result.baseline["a.dat"])
        assertTrue("saves/a.dat" !in result.baseline)
    }

    @Test fun aDifferentDestinationKeepsTheGameFileAndTheBaseline() {
        val a = "old save".toByteArray()
        File(dir, "a.dat").writeText("newer game save")
        nested("saves", "a.dat", String(a))
        val base = mapOf("saves/a.dat" to entry(a))
        val result = CloudSaves.migrateNested(dir, "saves", base)!!
        assertEquals(0, result.moved)
        assertEquals(0, result.cleaned)
        assertEquals("newer game save", File(dir, "a.dat").readText())
        assertEquals(String(a), File(dir, "saves/a.dat").readText())
        assertEquals(base, result.baseline)
    }

    @Test fun aSymlinkedAncestorIsNotMigrated() {
        val outside = Files.createTempDirectory("cloud-outside").toFile()
        File(outside, "a.dat").writeText("outside")
        File(dir, "saves").mkdirs()
        Files.createSymbolicLink(File(dir, "saves/link").toPath(), outside.toPath())
        val result = CloudSaves.migrateNested(dir, "saves",
            mapOf("saves/link/a.dat" to entry("outside".toByteArray())))!!
        assertEquals(0, result.moved)
        assertEquals(0, result.cleaned)
        assertTrue(File(outside, "a.dat").isFile)
    }

    @Test fun aLocationNameThatCanLeaveTheFolderIsRefused() {
        nested("saves", "a.dat", "x")
        assertNull(CloudSaves.migrateNested(dir, "../saves", emptyMap()))
        assertNull(CloudSaves.migrateNested(dir, "..", emptyMap()))
        assertNull(CloudSaves.migrateNested(dir, "saves/..", emptyMap()))
    }

    private fun manifestBytes(tag: String): ByteArray =
        byteArrayOf(0x0c, 0xc0.toByte(), 0xbe.toByte(), 0x44) + tag.toByteArray()

    private fun chunkBytes(tag: String): ByteArray =
        byteArrayOf(0xa2.toByte(), 0x3a, 0xfe.toByte(), 0xb1.toByte()) + tag.toByteArray()

    private fun nestedBytes(name: String, path: String, bytes: ByteArray): File =
        File(dir, "$name/$path").apply { parentFile?.mkdirs(); writeBytes(bytes) }

    private fun epicBaselineBytes(vararg keys: Pair<String, ByteArray>): Map<String, CloudPlan.Entry> =
        keys.associate { (k, v) -> k to entry(v) }

    private fun jsonManifestBytes(): ByteArray =
        """{"ChunkHashList": {}, "FileManifestList": []}""".toByteArray()

    private fun wiredEpicGame(game: String, createPrefix: Boolean = true): Pair<File, File> {
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.EPIC), "FilterGame-$game").apply { mkdirs() }
        File(folder, "Game.exe").writeText("MZ")
        StoreGameSidecar(Store.EPIC, game, "FilterGame", "Game.exe").write(folder)
        com.droiddeck.launcher.session.SessionPrefs.setGameFolderBinds(
            app, listOf(StoreInstallRoot.internalRoot(app).absolutePath to StoreInstallRoot.INTERNAL_GUEST)
        )
        val appId = com.droiddeck.launcher.frontend.AddedGames.scan(app).first { it.folder.absolutePath == folder.absolutePath }.appId and 0xFFFFFFFFL
        val pfx = File(com.droiddeck.launcher.frontend.Library.steamLibraries(app).first().first, "steamapps/compatdata/$appId/pfx")
        if (createPrefix) {
            CloudSavePaths.profile(pfx).mkdirs()
        }
        EpicCredentialStore.save(
            app, EpicCredentialStore.TokenResult("tok", null, "acc-1", "Player", System.currentTimeMillis() + 3_600_000)
        )
        EpicPrefs.get(app).edit()
            .putString("cloud_template_$game", "{usersavedgames}/FilterGame/Saves")
            .putString("cloud_include_$game", "")
            .putString("cloud_exclude_$game", "")
            .apply()
        val saveDir = CloudSavePaths.epic("{usersavedgames}/FilterGame/Saves", pfx, folder, "acc-1", game)!!
        return pfx to saveDir
    }

    @Test fun epicSaveSyncChecksModeStrictlyForListAndWrite() {
        val prev = EpicSaveSync.callEngine
        try {
            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "manifest") }
            assertTrue(runCatching { EpicSaveSync.list("t", "a", "g") }.exceptionOrNull() is ManifestModeException)
            assertTrue(runCatching { EpicSaveSync.write("t", "a", "g", mapOf("a.sav" to byteArrayOf(1))) }.exceptionOrNull() is ManifestModeException)

            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("files", JSONArray()) }
            assertTrue(runCatching { EpicSaveSync.list("t", "a", "g") }.exceptionOrNull() is java.io.IOException)
            assertFalse(runCatching { EpicSaveSync.list("t", "a", "g") }.exceptionOrNull() is ManifestModeException)

            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "unknown").put("links", JSONObject()) }
            assertTrue(runCatching { EpicSaveSync.write("t", "a", "g", mapOf("a.sav" to byteArrayOf(1))) }.exceptionOrNull() is java.io.IOException)
            assertFalse(runCatching { EpicSaveSync.write("t", "a", "g", mapOf("a.sav" to byteArrayOf(1))) }.exceptionOrNull() is ManifestModeException)

            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "raw").put("files", JSONArray()) }
            assertTrue(EpicSaveSync.list("t", "a", "g").isEmpty())
        } finally {
            EpicSaveSync.callEngine = prev
        }
    }

    @Test fun manifestModeFailsKeepsDirtyUpdatesStatusAndDedupsToasts() {
        val game = "gm-${System.nanoTime()}"
        val (_, saveDir) = wiredEpicGame(game)
        val prevEngine = EpicSaveSync.callEngine
        val prevToast = CloudSaves.manifestToast
        val toasts = ArrayList<String>()
        CloudSaves.resetManifestNotificationsForTest()
        CloudSaves.manifestToast = { _, text -> toasts += text }
        try {
            EpicSaveSync.callEngine = { op, _ ->
                when (op) {
                    "cloud.list" -> JSONObject().put("mode", "manifest").put("files", JSONArray())
                    else -> error("unexpected op $op")
                }
            }
            val down = CloudSaves.downloadOrDefer(app, Store.EPIC, game, Executor { it.run() })
            assertEquals("failed", down.result)
            assertEquals("manifest-mode", down.reason)
            assertFalse(down.ok)
            assertEquals(0L, CloudSaves.lastSync(app, Store.EPIC, game))
            assertEquals("manifest-mode", CloudSaves.status(app, Store.EPIC, game).reason)
            assertEquals(1, toasts.size)

            File(saveDir, "slot0.sav").apply { parentFile!!.mkdirs() }.writeText("local")
            EpicPrefs.get(app).edit()
                .putString("cloud_baseline_$game", CloudPlan.toJson(mapOf("slot0.sav" to entry("old".toByteArray()))))
                .apply()
            CloudSaves.markDirty(app, Store.EPIC, game)
            val exit = CloudSaves.uploadDirty(app, Store.EPIC, game, "exit")!!
            assertEquals("failed", exit.result)
            assertEquals("manifest-mode", exit.reason)
            assertTrue((Store.EPIC to game) in CloudSaves.dirty(app))
            assertEquals(1, toasts.size)

            val recovery = CloudSaves.uploadDirty(app, Store.EPIC, game, "recovery")!!
            assertEquals("manifest-mode", recovery.reason)
            assertTrue((Store.EPIC to game) in CloudSaves.dirty(app))
            assertEquals(1, toasts.size)

            val nextLaunch = CloudSaves.downloadOrDefer(app, Store.EPIC, game, Executor { it.run() })
            assertEquals("manifest-mode", nextLaunch.reason)
            assertEquals(2, toasts.size)

            EpicSaveSync.callEngine = { op, _ ->
                when (op) {
                    "cloud.list" -> JSONObject().put("mode", "raw").put("files", JSONArray())
                    "cloud.writeLinks" -> JSONObject().put("mode", "manifest")
                    else -> error("unexpected op $op")
                }
            }
            val recovered = CloudSaves.download(app, Store.EPIC, game)
            assertEquals("ok", recovered.result)
            assertEquals("ok", CloudSaves.status(app, Store.EPIC, game).reason)

            val launchOk = CloudSaves.downloadOrDefer(app, Store.EPIC, game, Executor { it.run() })
            assertEquals("ok", launchOk.result)
            assertEquals(2, toasts.size)
            val writeManifest = CloudSaves.upload(app, Store.EPIC, game)
            assertEquals("failed", writeManifest.result)
            assertEquals("manifest-mode", writeManifest.reason)
            assertEquals("manifest-mode", CloudSaves.status(app, Store.EPIC, game).reason)
            CloudSaves.markDirty(app, Store.EPIC, game)
            val exitManifest = CloudSaves.uploadDirty(app, Store.EPIC, game, "exit")!!
            assertEquals("manifest-mode", exitManifest.reason)
            assertEquals(3, toasts.size)
            EpicSaveSync.callEngine = { op, _ ->
                when (op) {
                    "cloud.list" -> JSONObject().put("mode", "raw").put("files", JSONArray())
                    "cloud.writeLinks" -> JSONObject().put("error", "boom")
                    else -> error("unexpected op $op")
                }
            }
            val uploadFailed = CloudSaves.upload(app, Store.EPIC, game)
            assertEquals("failed", uploadFailed.result)
            assertEquals("ok", CloudSaves.status(app, Store.EPIC, game).reason)

            val freshGame = "gmf-${System.nanoTime()}"
            wiredEpicGame(freshGame)
            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "manifest").put("files", JSONArray()) }
            val freshDown = CloudSaves.downloadOrDefer(app, Store.EPIC, freshGame, Executor { it.run() })
            assertEquals("manifest-mode", freshDown.reason)
            assertNull(CloudSaves.baseline(app, Store.EPIC, freshGame))
            assertEquals(4, toasts.size)
            CloudSaves.markDirty(app, Store.EPIC, freshGame)
            val freshExit = CloudSaves.uploadDirty(app, Store.EPIC, freshGame, "exit")!!
            assertEquals("failed", freshExit.result)
            assertEquals("manifest-mode", freshExit.reason)
            assertTrue((Store.EPIC to freshGame) in CloudSaves.dirty(app))
            assertEquals(4, toasts.size)
            val freshRecovery = CloudSaves.uploadDirty(app, Store.EPIC, freshGame, "recovery")!!
            assertEquals("manifest-mode", freshRecovery.reason)
            assertTrue((Store.EPIC to freshGame) in CloudSaves.dirty(app))
            assertEquals(4, toasts.size)
            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "raw").put("files", JSONArray()) }
            val freshRecoveredExit = CloudSaves.uploadDirty(app, Store.EPIC, freshGame, "exit")!!
            assertEquals("skipped", freshRecoveredExit.result)
            assertEquals("no-baseline", freshRecoveredExit.reason)
            assertFalse((Store.EPIC to freshGame) in CloudSaves.dirty(app))
            assertEquals("ok", CloudSaves.status(app, Store.EPIC, freshGame).reason)
        } finally {
            EpicSaveSync.callEngine = prevEngine
            CloudSaves.manifestToast = prevToast
            CloudSaves.resetManifestNotificationsForTest()
        }
    }

    @Test fun deferredDownloadRunsEvenAfterClaimIsDeletedAndToastsOnManifestMode() {
        val game = "gd-${System.nanoTime()}"
        val (pfx, _) = wiredEpicGame(game, createPrefix = false)
        val prevEngine = EpicSaveSync.callEngine
        val prevToast = CloudSaves.manifestToast
        val toasts = ArrayList<String>()
        val queued = ArrayList<Runnable>()
        var claimDeleted = false
        CloudSaves.resetManifestNotificationsForTest()
        CloudSaves.manifestToast = { _, text -> toasts += text }
        try {
            EpicSaveSync.callEngine = { op, _ ->
                when (op) {
                    "cloud.list" -> JSONObject().put("mode", "raw").put("files", JSONArray())
                    else -> error("unexpected op $op")
                }
            }
            val res = CloudSaves.downloadOrDefer(app, Store.EPIC, game, Executor { queued += it }) { !claimDeleted }
            assertEquals("deferred", res.result)
            claimDeleted = true
            CloudSavePaths.profile(pfx).mkdirs()
            queued.single().run()
            assertTrue(CloudSaves.lastSync(app, Store.EPIC, game) > 0L)

            val game2 = "gdm-${System.nanoTime()}"
            val (pfx2, _) = wiredEpicGame(game2, createPrefix = false)
            queued.clear()
            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "manifest").put("files", JSONArray()) }
            assertEquals("deferred", CloudSaves.downloadOrDefer(app, Store.EPIC, game2, Executor { queued += it }) { false }.result)
            CloudSavePaths.profile(pfx2).mkdirs()
            queued.single().run()
            assertEquals("manifest-mode", CloudSaves.status(app, Store.EPIC, game2).reason)
            assertEquals(1, toasts.size)
        } finally {
            EpicSaveSync.callEngine = prevEngine
            CloudSaves.manifestToast = prevToast
            CloudSaves.resetManifestNotificationsForTest()
        }
    }

    @Test fun epicContentFilterSyncsFakeNamesAndExcludesConfirmedMechanicalFiles() {
        val game = "gf-${System.nanoTime()}"
        val remoteData = LinkedHashMap<String, ByteArray>().apply {
            put("slot.chunk", "plain-slot".toByteArray())
            put("chunks/save.dat", "chunks-save".toByteArray())
            put("ChunksV4/x", "chunksv4-save".toByteArray())
            put("manifests/game.sav", "manifests-save".toByteArray())
            put("manifests/fake.manifest", """{"save": 1}""".toByteArray())
            put("excluded.sav", "blocked-by-rule".toByteArray())
        }
        val uploaded = LinkedHashMap<String, ByteArray>()
        val prevCall = EpicSaveSync.callEngine
        val prevFetch = EpicSaveSync.fetchEngine
        val prevSend = EpicSaveSync.sendEngine
        try {
            EpicSaveSync.callEngine = { op, req ->
                when (op) {
                    "cloud.list" -> JSONObject().put("mode", "raw").put(
                        "files",
                        JSONArray().apply {
                            for ((name, bytes) in remoteData) {
                                put(
                                    JSONObject()
                                        .put("name", name)
                                        .put("modified", 1000L)
                                        .put("hash", CloudSaves.md5(bytes))
                                        .put("readLink", "https://r/$name")
                                )
                            }
                        },
                    )
                    "cloud.writeLinks" -> {
                        val names = req.getJSONArray("names")
                        val links = JSONObject()
                        for (i in 0 until names.length()) {
                            val name = names.getString(i)
                            links.put(name, "https://w/$name")
                        }
                        JSONObject().put("mode", "raw").put("links", links)
                    }
                    else -> error("unexpected op $op")
                }
            }
            EpicSaveSync.fetchEngine = { _, req ->
                val name = req.getString("url").removePrefix("https://r/")
                remoteData[name]
            }
            EpicSaveSync.sendEngine = { _, req, body ->
                val name = req.getString("url").removePrefix("https://w/")
                uploaded[name] = body
                remoteData[name] = body
                JSONObject().put("ok", true)
            }
            nestedBytes("manifests", "real.manifest", manifestBytes("real"))
            nestedBytes("manifests", "real-json.manifest", jsonManifestBytes())
            nestedBytes("ChunksV4", "real.chunk", chunkBytes("real"))
            val cloud = EpicCloud("acc-1", game, "tok", EpicSaveRules("", "excluded.sav"))
            val down = CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = false)
            assertEquals("ok", down.result)
            assertEquals(5, down.files)
            assertTrue(File(dir, "slot.chunk").isFile)
            assertTrue(File(dir, "chunks/save.dat").isFile)
            assertTrue(File(dir, "ChunksV4/x").isFile)
            assertTrue(File(dir, "manifests/game.sav").isFile)
            assertTrue(File(dir, "manifests/fake.manifest").isFile)
            assertFalse(File(dir, "excluded.sav").exists())
            val baseKeys = CloudSaves.baseline(app, Store.EPIC, game)!!.keys
            assertEquals(
                setOf("slot.chunk", "chunks/save.dat", "ChunksV4/x", "manifests/game.sav", "manifests/fake.manifest"),
                baseKeys,
            )

            File(dir, "slot.chunk").writeText("plain-slot-v2")
            File(dir, "chunks/save.dat").writeText("chunks-save-v2")
            File(dir, "ChunksV4/x").writeText("chunksv4-save-v2")
            File(dir, "manifests/game.sav").writeText("manifests-save-v2")
            File(dir, "manifests/fake.manifest").writeText("""{"save": 2}""")
            File(dir, "excluded.sav").writeText("still-blocked")
            val up = CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
            assertEquals("ok", up.result)
            assertEquals(
                setOf("slot.chunk", "chunks/save.dat", "ChunksV4/x", "manifests/game.sav", "manifests/fake.manifest"),
                uploaded.keys,
            )
            assertTrue(CloudSaves.isEpicMechanicalData("manifests/real.manifest", manifestBytes("x")))
            assertTrue(CloudSaves.isEpicMechanicalData("manifests/real-json.manifest", jsonManifestBytes()))
            assertTrue(CloudSaves.isEpicMechanicalData("ChunksV4/real.chunk", chunkBytes("x")))
            assertFalse(CloudSaves.isEpicMechanicalData("manifests/fake.manifest", """{"save": 2}""".toByteArray()))
            assertFalse(CloudSaves.isEpicMechanicalData("slot.chunk", "plain".toByteArray()))
            val unreadable = File(dir, "manifests/unreadable.manifest").apply {
                parentFile!!.mkdirs()
                writeText("x")
                setReadable(false)
            }
            Assume.assumeFalse(unreadable.canRead())
            try {
                assertTrue(runCatching { CloudSaves.isEpicMechanicalFile("manifests/unreadable.manifest", unreadable) }.exceptionOrNull() is java.io.IOException)
            } finally {
                unreadable.setReadable(true)
            }
        } finally {
            EpicSaveSync.callEngine = prevCall
            EpicSaveSync.fetchEngine = prevFetch
            EpicSaveSync.sendEngine = prevSend
        }
    }

    @Test fun epicSyncKeepsLegacyArtifactsAcrossAccountsEvenOnForcedDownload() {
        val game = "gp-${System.nanoTime()}"
        val (_, saveDir) = wiredEpicGame(game)
        val artifact = "chunks/old.chunk"
        val chunk = chunkBytes("legacy")
        val manifest = "manifests/old.manifest"
        val manifestData = manifestBytes("legacy")
        val base = epicBaselineBytes(artifact to chunk, manifest to manifestData)
        EpicPrefs.get(app).edit()
            .putString("cloud_template_$game", "{usersavedgames}/FilterGame/Saves/{EpicId}")
            .putString("cloud_baseline_$game", CloudPlan.toJson(base))
            .apply()
        val accounts = listOf("acc-1", "acc-2")
        for (account in accounts) {
            val folder = File(saveDir, account)
            File(folder, artifact).apply { parentFile!!.mkdirs(); writeBytes(chunk) }
            File(folder, manifest).apply { parentFile!!.mkdirs(); writeBytes(manifestData) }
        }
        val prevCall = EpicSaveSync.callEngine
        val prevFetch = EpicSaveSync.fetchEngine
        val prevSend = EpicSaveSync.sendEngine
        val remoteData = linkedMapOf(artifact to "remote game save with same name".toByteArray(),
            "slot.sav" to "remote save".toByteArray())
        val sent = mutableSetOf<String>()
        try {
            EpicSaveSync.callEngine = { op, req ->
                when (op) {
                    "cloud.list" -> JSONObject().put("mode", "raw").put("files", JSONArray().apply {
                        for ((name, bytes) in remoteData) {
                            put(JSONObject().put("name", name).put("modified", 1000L)
                                .put("hash", CloudSaves.md5(bytes)).put("readLink", "https://r/$name"))
                        }
                    })
                    "cloud.writeLinks" -> {
                        val names = req.getJSONArray("names")
                        val links = JSONObject()
                        for (i in 0 until names.length()) {
                            val name = names.getString(i)
                            links.put(name, "https://w/$name")
                        }
                        JSONObject().put("mode", "raw").put("links", links)
                    }
                    else -> error("unexpected op $op")
                }
            }
            EpicSaveSync.fetchEngine = { _, req -> remoteData[req.getString("url").removePrefix("https://r/")] }
            EpicSaveSync.sendEngine = { _, req, bytes ->
                val name = req.getString("url").removePrefix("https://w/")
                sent += name
                remoteData[name] = bytes
                JSONObject().put("ok", true)
            }
            for (account in accounts.reversed()) {
                EpicCredentialStore.save(app, EpicCredentialStore.TokenResult(
                    "tok", null, account, "Player", System.currentTimeMillis() + 3_600_000))
                val folder = File(saveDir, account)
                val down = CloudSaves.download(app, Store.EPIC, game, force = true)
                assertEquals("partial", down.result)
                assertEquals("changed-locally", down.reason)
                assertEquals("remote save", File(folder, "slot.sav").readText())
                File(folder, "slot.sav").writeText("local $account")
                sent.clear()
                val up = CloudSaves.upload(app, Store.EPIC, game, force = true)
                assertEquals("ok", up.result)
                assertEquals(setOf("slot.sav"), sent)
                assertEquals("local $account", String(remoteData.getValue("slot.sav")))
                remoteData["slot.sav"] = "remote save".toByteArray()
                for (other in accounts) {
                    assertTrue(File(saveDir, "$other/$artifact").readBytes().contentEquals(chunk))
                    assertTrue(File(saveDir, "$other/$manifest").readBytes().contentEquals(manifestData))
                }
            }
            assertFalse(File(app.filesDir, "stores/cloud-backups/epic-$game/epic-migrate").exists())
        } finally {
            EpicSaveSync.callEngine = prevCall
            EpicSaveSync.fetchEngine = prevFetch
            EpicSaveSync.sendEngine = prevSend
        }
    }

    @Test fun epicMechanicalNormalizationIsAsciiOnlyAndPerGameLockReturnsBusy() {
        assertEquals("manifests/a.manifest", EpicCloud.normalizeMechanicalPath("""Manifests\A.MANIFEST"""))
        assertEquals("chunksv4/\u0130.chunk", EpicCloud.normalizeMechanicalPath("""CHUNKSV4\İ.CHUNK"""))
        assertTrue(EpicCloud.mechanical("""CHUNKSV4\İ.CHUNK"""))

        val game = "gl-${System.nanoTime()}"
        wiredEpicGame(game)
        CloudSaves.markDirty(app, Store.EPIC, game)
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread {
            val lock = CloudSaves.syncLock(Store.EPIC, game)
            lock.lock()
            try {
                locked.countDown()
                release.await(15, TimeUnit.SECONDS)
            } finally {
                lock.unlock()
            }
        }
        holder.start()
        assertTrue(locked.await(5, TimeUnit.SECONDS))
        try {
            val busy = CloudSaves.uploadDirty(app, Store.EPIC, game, "exit")!!
            assertEquals("skipped", busy.result)
            assertEquals("busy", busy.reason)
            assertTrue((Store.EPIC to game) in CloudSaves.dirty(app))
            val prevEngine = EpicSaveSync.callEngine
            EpicSaveSync.callEngine = { _, _ -> JSONObject().put("mode", "raw").put("files", JSONArray()) }
            try {
                Thread { Thread.sleep(6000); release.countDown() }.start()
                val waited = CloudSaves.downloadOrDefer(app, Store.EPIC, game, Executor { it.run() }) { true }
                assertEquals("ok", waited.result)
            } finally {
                EpicSaveSync.callEngine = prevEngine
            }
        } finally {
            release.countDown()
            holder.join(5000)
        }
    }
}
