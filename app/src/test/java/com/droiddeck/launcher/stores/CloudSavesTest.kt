package com.droiddeck.launcher.stores

import com.droiddeck.launcher.stores.epic.EpicSaveRules
import com.droiddeck.launcher.stores.ubisoft.MemorySlots
import com.droiddeck.launcher.stores.ubisoft.UbisoftCloud
import com.droiddeck.launcher.stores.ubisoft.UbisoftCloudTransport
import java.io.File
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class CloudSavesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private class Memory : CloudTransport {
        val files = HashMap<String, Pair<ByteArray, Long>>()
        val puts = ArrayList<String>()
        var onGet: (CloudFile) -> Unit = {}
        var raceAfter = Int.MAX_VALUE
        val gone = HashSet<String>()
        override fun deleted(file: CloudFile) = file.md5 == GOG_DELETED_MD5
        override fun list() = files.map { (k, v) -> CloudFile(k, v.second, CloudSaves.md5(v.first)) } + gone.map { CloudFile(it, 5000L, GOG_DELETED_MD5) }
        override fun get(file: CloudFile) = files.getValue(file.name).also { onGet(file) }
        override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>): Map<String, Long> {
            val sent = LinkedHashMap<String, Long>()
            for ((k, v) in files) {
                if (sent.size >= raceAfter) throw CloudChanged(sent, files.keys.filter { it !in sent })
                puts += k; this.files[k] = v to 99_000L; sent[k] = 99_000L
            }
            return sent
        }
    }

    private fun dir() = File(app.filesDir, "saves-${System.nanoTime()}").apply { mkdirs() }
    private val id get() = "g${System.nanoTime()}"

    @Test fun savesTheCloudMarksDeletedAreNotDownloaded() {
        val dir = dir()
        val cloud = Memory().apply {
            files["save1.ess"] = "kept".toByteArray() to 1000L
            gone += listOf("save2.ess", "save3.ess", "save3.skse")
        }
        val r = CloudSaves.downWith(app, Store.GOG, id, dir, cloud, force = true)
        assertEquals("ok", r.result); assertEquals(1, r.files)
        assertEquals(listOf("save1.ess"), dir.list()!!.sorted())
    }

    @Test fun aLocalSaveTheCloudMarksDeletedIsLeftAlone() {
        val dir = dir(); File(dir, "save2.ess").writeText("mine")
        val cloud = Memory().apply { files["save1.ess"] = "kept".toByteArray() to 1000L; gone += "save2.ess" }
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, id, dir, cloud, force = false).result)
        assertEquals("mine", File(dir, "save2.ess").readText())
        assertEquals("kept", File(dir, "save1.ess").readText())
    }

    @Test fun anUnchangedSaveDeletedInTheCloudIsNotSentBackButANewerOneIs() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["save1.ess"] = "a".toByteArray() to 1000L; files["save2.ess"] = "b".toByteArray() to 1000L }
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false).result)
        cloud.files.remove("save2.ess"); cloud.gone += "save2.ess"
        val idle = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("up-to-date", idle.reason)
        assertTrue(cloud.puts.isEmpty())
        File(dir, "save2.ess").writeText("b played again")
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals(listOf("save2.ess"), cloud.puts)
        assertEquals("b played again", String(cloud.files.getValue("save2.ess").first))
        assertEquals(1, r.files)
    }

    @Test fun anUploadBeforeAnyDownloadIsRefused() {
        val dir = dir(); File(dir, "slot0.sav").writeText("fresh profile")
        val cloud = Memory().apply { files["slot0.sav"] = "real save".toByteArray() to 1000L }
        val r = CloudSaves.upWith(app, Store.GOG, id, dir, cloud, force = false)
        assertEquals("skipped", r.result); assertEquals("no-baseline", r.reason)
        assertArrayEquals("real save".toByteArray(), cloud.files.getValue("slot0.sav").first)
    }

    @Test fun afterADownloadALocalChangeGoesUpAndTheCloudCopyIsKeptFirst() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false).result)
        assertEquals("v1", File(dir, "slot0.sav").readText())
        File(dir, "slot0.sav").writeText("v2 played")
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals(1, r.files)
        assertEquals("v2 played", String(cloud.files.getValue("slot0.sav").first))
        val kept = File(app.filesDir, "stores/cloud-backups/gog-$game").listFiles { f -> f.name.startsWith("cloud-") }!!.single()
        assertEquals("v1", File(kept, "slot0.sav").readText())
    }

    @Test fun aFolderAliasNeverHidesTheRealSaveFromARestore() {
        val game = id; val dir = dir()
        File(dir, "SaveData").mkdirs(); File(dir, "SaveData/slot.sav").writeText("local")
        val link = runCatching { java.nio.file.Files.createSymbolicLink(File(dir, "Cache").toPath(), File(dir, "SaveData").toPath()) }
        org.junit.Assume.assumeTrue(link.isSuccess)
        val memory = Memory().apply { files["SaveData/slot.sav"] = "cloud".toByteArray() to 1000L }
        val cloud = object : CloudTransport by memory {
            override fun wants(name: String) = name.startsWith("SaveData/")
        }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = true)
        assertEquals("cloud", File(dir, "SaveData/slot.sav").readText())
        val kept = File(app.filesDir, "stores/cloud-backups/gog-$game").listFiles { f -> f.name.startsWith("local-") }!!.single()
        assertEquals("local", File(kept, "SaveData/slot.sav").readText())
    }

    @Test fun aSaveReachedOnlyThroughAFolderAliasStillGoesUp() {
        val game = id; val dir = dir()
        File(dir, "Actual").mkdirs(); File(dir, "Actual/slot.sav").writeText("played")
        val link = runCatching { java.nio.file.Files.createSymbolicLink(File(dir, "SaveData").toPath(), File(dir, "Actual").toPath()) }
        org.junit.Assume.assumeTrue(link.isSuccess)
        java.nio.file.Files.createSymbolicLink(File(dir, "Actual/loop").toPath(), dir.toPath())
        val memory = Memory()
        val cloud = object : CloudTransport by memory {
            override fun wants(name: String) = name.startsWith("SaveData/")
        }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("uploaded", r.reason)
        assertEquals(listOf("SaveData/slot.sav"), memory.puts)
        assertEquals("played", String(memory.files.getValue("SaveData/slot.sav").first))
    }

    @Test fun onlySelectedSavesCanCollideByCase() {
        val names = listOf("Logs/A.txt", "Logs/a.txt", "SaveGame/1")
        assertFalse(CloudSaves.caseCollision(names) { !it.startsWith("Logs/") })
        assertTrue(CloudSaves.caseCollision(names) { true })
        assertTrue(CloudSaves.caseCollision(listOf("SaveGame/1", "savegame/1")) { it.lowercase().startsWith("savegame/") })
    }

    @Test fun aSavedConflictWhoseSidesNowMatchIsCleared() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        cloud.files["slot0.sav"] = "v2".toByteArray() to 50_000L
        File(dir, "slot0.sav").writeText("v2")
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav").apply()
        assertEquals("up-to-date", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false).reason)
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav").apply()
        CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
    }

    @Test fun aDownloadTheLaunchStoppedWaitingForWritesNothing() {
        val game = id; val dir = dir()
        File(dir, "slot0.sav").writeText("local")
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        val r = CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = true, claim = { false })
        assertEquals("skipped", r.result); assertEquals("launch-moved-on", r.reason)
        assertEquals("local", File(dir, "slot0.sav").readText())
        assertFalse(File(app.filesDir, "stores/cloud-backups/gog-$game").exists())
        var claimed = 0
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = true, claim = { claimed++; true }).result)
        assertEquals(1, claimed); assertEquals("v1", File(dir, "slot0.sav").readText())
    }

    @Test fun aFileChangedOnBothSidesIsLeftForTheUser() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        File(dir, "slot0.sav").writeText("local v2")
        cloud.files["slot0.sav"] = "cloud v2".toByteArray() to 50_000L
        val up = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals(1, up.conflicts)
        assertEquals("cloud v2", String(cloud.files.getValue("slot0.sav").first))
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.GOG, game))
        CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = true)
        assertEquals("local v2", String(cloud.files.getValue("slot0.sav").first))
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
    }

    @Test fun aSlotTheGameRewritesDuringADownloadIsKeptAndNamedAsAConflict() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        cloud.files["slot0.sav"] = "cloud v2".toByteArray() to 50_000L
        cloud.onGet = { File(dir, "slot0.sav").writeText("game wrote") }
        val r = CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("partial", r.result); assertEquals("changed-locally", r.reason); assertEquals(1, r.conflicts)
        assertTrue(r.detail.contains("slot0.sav"))
        assertEquals("game wrote", File(dir, "slot0.sav").readText())
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.GOG, game))
    }

    @Test fun aCloudNameOutsideTheSaveFolderIsBlockedNotAConflict() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["../escape.sav"] = "x".toByteArray() to 1000L }
        val r = CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("partial", r.result); assertEquals("blocked-path", r.reason); assertEquals(0, r.conflicts)
        assertTrue(r.detail.contains("../escape.sav"))
        assertFalse(File(dir.parentFile, "escape.sav").exists())
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
    }

    @Test fun anUploadStoppedByANewerCloudWriteKeepsTheRestAsConflicts() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["a.sav"] = "a1".toByteArray() to 1000L; files["b.sav"] = "b1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        File(dir, "a.sav").writeText("a2"); File(dir, "b.sav").writeText("b2")
        cloud.raceAfter = 1
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("partial", r.result); assertEquals("changed-in-cloud", r.reason); assertEquals(1, r.files)
        val unsent = listOf("a.sav", "b.sav").single { it !in cloud.puts }
        assertEquals(listOf(unsent), CloudSaves.conflicts(app, Store.GOG, game))
    }

    @Test fun aForcedUploadKeepsConflictsForSlotsItDidNotSend() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L; files["slot1.sav"] = "w1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        File(dir, "slot0.sav").writeText("local v2"); File(dir, "slot1.sav").delete()
        cloud.files["slot0.sav"] = "cloud v2".toByteArray() to 50_000L
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav\nslot1.sav").apply()
        CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = true)
        assertEquals("local v2", String(cloud.files.getValue("slot0.sav").first))
        assertEquals(listOf("slot1.sav"), CloudSaves.conflicts(app, Store.GOG, game))
    }

    private fun ubisoftDir(user: String, root: File = File(app.filesDir, "ubi-${System.nanoTime()}")) = File(root, "$user/77").apply { mkdirs() }

    @Test fun aSlotBothSidesSavedAlikeIsNotAConflictWhenTheCloudNamesOnlyAVersion() {
        val game = id; val dir = ubisoftDir("u1")
        val slots = MemorySlots().apply { store("1", MemorySlots.save("a1")) }
        assertEquals("ok", CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false).result)
        File(dir, "1.save").writeBytes(MemorySlots.save("a2"))
        slots.store("1", MemorySlots.save("a2"))
        val down = CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals(0, down.conflicts)
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game, dir).isEmpty())
        val up = CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals("up-to-date", up.reason); assertEquals(0, up.conflicts)
        File(dir, "1.save").writeBytes(MemorySlots.save("a3 local"))
        slots.store("1", MemorySlots.save("a3 cloud"))
        assertEquals(1, CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false).conflicts)
    }

    @Test fun aNewUbisoftSaveWithAnEmptyIdentifierIsStampedAndUploaded() {
        val game = id; val dir = ubisoftDir("u1")
        val slots = MemorySlots().apply { store("1", MemorySlots.save("a1")) }
        CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        File(dir, "2.save").writeBytes("UBISAVE0".toByteArray() + ByteArray(32) + "fresh slot".toByteArray())
        File(dir, "3.save").writeBytes("UBISAVE0".toByteArray() + "not-an-identifier-but-not-empty!".toByteArray())
        val up = CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals("uploaded", up.reason)
        val stamped = UbisoftCloud.mark(File(dir, "2.save").readBytes())
        assertTrue(stamped != null)
        assertEquals("fresh slot", String(File(dir, "2.save").readBytes().copyOfRange(40, 50)))
        assertEquals(stamped, UbisoftCloud.mark(slots.data.getValue("2")))
        assertFalse("3" in slots.data)
        assertEquals("not-an-identifier-but-not-empty!", String(File(dir, "3.save").readBytes().copyOfRange(8, 40)))
    }

    @Test fun aSlotCommittedBeforeALaterOneFailsReachesTheBaseline() {
        val game = id; val dir = ubisoftDir("u1")
        val slots = MemorySlots().apply { store("1", MemorySlots.save("a1")); store("2", MemorySlots.save("b1")) }
        CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        File(dir, "1.save").writeBytes(MemorySlots.save("a2")); File(dir, "2.save").writeBytes(MemorySlots.save("b2"))
        slots.uploadsLeft = 1
        assertTrue(runCatching { CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false) }
            .exceptionOrNull() is java.io.IOException)
        val base = CloudSaves.baseline(app, Store.UBISOFT, CloudSaves.scope(Store.UBISOFT, game, dir))!!
        val sent = listOf("1", "2").single { slots.data.getValue(it).contentEquals(MemorySlots.save(if (it == "1") "a2" else "b2")) }
        val kept = if (sent == "1") "2" else "1"
        assertEquals(CloudSaves.md5(File(dir, "$sent.save")), base.getValue("$sent.save").localMd5)
        assertEquals(CloudSaves.md5(MemorySlots.save(if (kept == "1") "a1" else "b1")), base.getValue("$kept.save").localMd5)
        slots.uploadsLeft = Int.MAX_VALUE
        val r = CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals("ok", r.result); assertEquals(1, r.files); assertEquals(0, r.conflicts)
    }

    @Test fun ubisoftConflictsBelongToTheAccountAndProductThatHadThem() {
        val game = id; val root = File(app.filesDir, "ubi-${System.nanoTime()}")
        val a = ubisoftDir("uA", root); val b = ubisoftDir("uB", root)
        val cloudB = Memory().apply { files["slot0.save"] = "b1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.UBISOFT, game, b, cloudB, force = false)
        File(b, "slot0.save").writeText("b local")
        val cloudA = Memory().apply { files["slot0.save"] = "a1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.UBISOFT, game, a, cloudA, force = false)
        File(a, "slot0.save").writeText("a local")
        cloudA.files["slot0.save"] = "a2".toByteArray() to 50_000L
        assertEquals(1, CloudSaves.downWith(app, Store.UBISOFT, game, a, cloudA, force = false).conflicts)
        assertEquals(listOf("slot0.save"), CloudSaves.conflicts(app, Store.UBISOFT, game, a))
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game, b).isEmpty())
        CloudSaves.downWith(app, Store.UBISOFT, game, b, cloudB, force = true)
        assertEquals("b local", File(b, "slot0.save").readText())
        com.droiddeck.launcher.stores.epic.EpicPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.save").apply()
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game, ubisoftDir("uC", root)).isEmpty())
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game).isEmpty())
    }

    @Test fun aUbisoftGameAddedFromAnotherFolderIsFoundForCloudSaves() {
        val game = id
        val folder = File(app.filesDir, "Elsewhere/Anno-$game").apply { mkdirs() }
        File(folder, "Anno.exe").writeText("MZ")
        StoreGameSidecar(Store.UBISOFT, game, "Anno", "Anno.exe", extra = mapOf("productId" to "77")).write(folder)
        com.droiddeck.launcher.session.SessionPrefs.followStoreGame(app, "ubisoft:$game", folder.path) { true }
        assertEquals("not-signed-in", CloudSaves.status(app, Store.UBISOFT, game).reason)
    }

    @Test fun aDirtyMarkStaysUntilAnUploadGoesThroughOrIsSkippedForGood() {
        val gameId = "1207664643"
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "ELDERBORN-mark").apply { mkdirs() }
        File(folder, "ELDERBORN.exe").writeText("MZ")
        StoreGameSidecar(Store.GOG, gameId, "ELDERBORN", "ELDERBORN.exe").write(folder)
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_template_$gameId", "<?SAVED_GAMES?>/ELDERBORN").apply()
        CloudSaves.markDirty(app, Store.GOG, gameId)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        val first = CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end")!!
        assertEquals("no-prefix", first.reason)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        CloudSaves.uploadAllDirty(app, "recovery", running = true)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit()
            .putString("cloud_template_$gameId", "none")
            .putLong("cloud_template_at_$gameId", System.currentTimeMillis())
            .apply()
        assertEquals("no-cloud-saves", CloudSaves.uploadDirty(app, Store.GOG, gameId, "exit")!!.reason)
        assertTrue(CloudSaves.dirty(app).none { it.second == gameId })
        assertEquals(null, CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end"))
    }

    @Test fun aNegativeCloudTemplateIsRetriedAfterADay() {
        val now = 1_000_000L
        assertTrue(CloudSaves.noneTemplateIsCurrent(now, now + 60_000L))
        assertFalse(CloudSaves.noneTemplateIsCurrent(now, now + CloudSaves.TEMPLATE_NONE_TTL_MS))
        assertFalse(CloudSaves.noneTemplateIsCurrent(0L, now))
    }

    @Test fun aFirstLaunchWithoutAPrefixIsDeferredNotBlocked() {
        val deferred = ArrayList<Runnable>()
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "ELDERBORN").apply { mkdirs() }
        File(folder, "ELDERBORN.exe").writeText("MZ")
        StoreGameSidecar(Store.GOG, "1207664643", "ELDERBORN", "ELDERBORN.exe").write(folder)
        assertEquals("deferred", CloudSaves.downloadOrDefer(app, Store.GOG, "1207664643", Executor { deferred += it }).result)
        assertEquals(1, deferred.size)
    }

    /** A Memory transport whose [CloudTransport.wants] mirrors [EpicCloud]'s mechanical + rules filter. */
    private class EpicMemory(rules: EpicSaveRules, cacheDir: File) : CloudTransport {
        private val backing = Memory()
        val epic = EpicCloud("acc", "app", "tok", cacheDir, rules)
        val files get() = backing.files
        val puts get() = backing.puts
        override fun wants(name: String) = epic.wants(name)
        override fun deleted(file: CloudFile) = backing.deleted(file)
        override fun list() = backing.list()
        override fun get(file: CloudFile) = backing.get(file)
        override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>) = backing.put(files, modifiedMs)
    }

    @Test fun mechanicalEpicFilesNeverEnterDownOrUp() {
        val game = id; val dir = dir()
        val cloud = EpicMemory(EpicSaveRules("*.json", ""), File(app.cacheDir, "epic-wants-$game"))
        assertTrue(cloud.epic.wants("Config.json"))
        assertFalse(cloud.epic.wants("manifests/a.manifest"))
        assertFalse(cloud.epic.wants("ChunksV4/ab/c0.chunk"))
        assertFalse(cloud.epic.wants("CHUNKS/odd/one.CHUNK"))
        assertFalse(cloud.epic.wants("notes.txt"))
        cloud.files["Config.json"] = "keep".toByteArray() to 1000L
        cloud.files["manifests/a.manifest"] = "m".toByteArray() to 1000L
        cloud.files["ChunksV4/ab/c0.chunk"] = "c".toByteArray() to 1000L
        cloud.files["notes.txt"] = "n".toByteArray() to 1000L
        val down = CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true)
        assertEquals("ok", down.result); assertEquals(1, down.files)
        assertEquals(listOf("Config.json"), dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).path }.sorted().toList())
        File(dir, "ChunksV2").apply { mkdirs() }
        File(dir, "ChunksV2/leftover.chunk").writeText("c2")
        File(dir, "Config.json").writeText("played")
        val up = CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        assertEquals("ok", up.result); assertEquals(1, up.files)
        assertEquals(listOf("Config.json"), cloud.puts)
    }

    private fun epicSnapshot(
        cache: File, manifest: String, files: Map<String, String>, generation: String? = "files.new-0-2",
    ): JSONObject = JSONObject().put("mode", "manifest").put("manifest", manifest).apply {
        if (generation != null) {
            put("generation", generation)
            for ((name, content) in files) {
                File(cache, "$generation/$name").apply { parentFile!!.mkdirs() }.writeText(content)
            }
        }
        put("files", JSONArray().apply {
            for ((name, content) in files) {
                put(JSONObject().put("name", name).put("md5", CloudSaves.md5(content.toByteArray())).put("modified", 1000L))
            }
        })
    }

    private fun epicManifestCache(cache: File, manifest: String, files: Map<String, String>, account: String = "acc"): File {
        cache.mkdirs()
        cache.listFiles()?.forEach { it.deleteRecursively() }
        File(cache, "manifest.json").writeText(epicSnapshot(cache, manifest, files, "files.new-0-1").put("account", account).toString())
        return cache
    }

    @Test fun anEpicManifestUploadPublishesInsteadOfSendingLooseFiles() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "slot0.sav").writeText("played")
        var request: JSONObject? = null
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { req ->
            request = req
            epicSnapshot(File(req.optString("cacheDir")), "m2", mapOf("slot0.sav" to "played"))
        }
        val listsBefore = cloud.listCalls
        val r = try {
            CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals("ok", r.result); assertEquals("uploaded", r.reason); assertEquals(1, r.files)
        // committed() covers every sent name, so nothing lists again after the publish.
        assertEquals(listsBefore + 1, cloud.listCalls)
        assertEquals("m1", request!!.optString("baseManifest"))
        assertEquals(listOf("slot0.sav"), request!!.optJSONArray("overlay")!!.let { a -> (0 until a.length()).map { a.optString(it) } })
        assertEquals("m2", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
        val entry = CloudSaves.baseline(app, Store.EPIC, game)!!.getValue("slot0.sav")
        assertEquals(CloudSaves.md5(File(dir, "slot0.sav")), entry.localMd5)
        assertEquals(CloudSaves.md5("played".toByteArray()), entry.cloudMd5)
        assertTrue(CloudSaves.conflicts(app, Store.EPIC, game).isEmpty())
    }

    @Test fun aPublishRacingANewerCloudManifestUploadsNothingAndNamesTheConflict() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "slot0.sav").writeText("played")
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = {
            throw com.droiddeck.launcher.stores.epic.PublishConflict("m9", "the cloud now has a newer manifest")
        }
        val r = try {
            CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals("partial", r.result); assertEquals("changed-in-cloud", r.reason); assertEquals(0, r.files)
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.EPIC, game))
        val entry = CloudSaves.baseline(app, Store.EPIC, game)!!.getValue("slot0.sav")
        assertEquals(CloudSaves.md5("cloud".toByteArray()), entry.localMd5)
        assertEquals("m1", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
    }

    @Test fun anEditDuringPublishKeepsTheCommittedDigestAndTheDirtyMark() {
        val game = id
        val dir = wiredEpicGame(game)
        val cache = epicManifestCache(CloudSaves.epicCacheDir(app, "acc-1", game), "m1", mapOf("slot0.sav" to "cloud"), "acc-1")
        val cloud = EpicCloud("acc-1", game, "tok", cache)
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        val save = File(dir, "slot0.sav")
        save.writeText("planned")
        CloudSaves.markDirty(app, Store.EPIC, game)
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = {
            save.writeText("newer local edit")
            epicSnapshot(cache, "m2", mapOf("slot0.sav" to "packed"))
        }
        val result = try {
            CloudSaves.uploadDirty(app, Store.EPIC, game, "exit")!!
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = previous
        }
        val committed = CloudSaves.md5("packed".toByteArray())
        val baseline = CloudSaves.baseline(app, Store.EPIC, game)!!.getValue("slot0.sav")
        assertEquals("partial", result.result)
        assertEquals("changed-locally", result.reason)
        assertEquals(committed, baseline.localMd5)
        assertEquals(committed, baseline.cloudMd5)
        assertTrue(CloudSaves.dirty(app).contains(Store.EPIC to game))
    }

    @Test fun aFailedPublishLeavesTheBaselineAndConflictsUntouched() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "slot0.sav").writeText("played")
        com.droiddeck.launcher.stores.epic.EpicPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav").apply()
        val before = CloudSaves.baseline(app, Store.EPIC, game)
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { throw java.io.IOException("chunk upload failed") }
        val failed = try {
            runCatching { CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = true) }.isFailure
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertTrue(failed)
        assertEquals(before, CloudSaves.baseline(app, Store.EPIC, game))
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.EPIC, game))
        assertEquals("m1", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
    }

    /** Wires a real Epic game end to end (sidecar, prefix, credentials, template) so upload /
     *  uploadDirty resolve it; returns its save folder. */
    private fun wiredEpicGame(game: String): File {
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.EPIC), "ManifestGame-$game").apply { mkdirs() }
        File(folder, "Game.exe").apply { writeText("MZ") }
        StoreGameSidecar(Store.EPIC, game, "ManifestGame", "Game.exe").write(folder)
        // CloudSaves.prefix resolves the game through AddedGames, whose guest view needs the folder bind.
        com.droiddeck.launcher.session.SessionPrefs.setGameFolderBinds(
            app, listOf(StoreInstallRoot.internalRoot(app).absolutePath to StoreInstallRoot.INTERNAL_GUEST)
        )
        val appId = com.droiddeck.launcher.frontend.AddedGames.scan(app).first { it.folder.absolutePath == folder.absolutePath }.appId and 0xFFFFFFFFL
        val pfx = File(com.droiddeck.launcher.frontend.Library.steamLibraries(app).first().first, "steamapps/compatdata/$appId/pfx").apply { mkdirs() }
        com.droiddeck.launcher.stores.epic.EpicCredentialStore.save(
            app, com.droiddeck.launcher.stores.epic.EpicCredentialStore.TokenResult("tok", null, "acc-1", "Player", System.currentTimeMillis() + 3_600_000)
        )
        com.droiddeck.launcher.stores.epic.EpicPrefs.get(app).edit()
            .putString("cloud_template_$game", "{usersavedgames}/ManifestGame/Saves")
            .putString("cloud_include_$game", "").putString("cloud_exclude_$game", "")
            .apply()
        return com.droiddeck.launcher.stores.CloudSavePaths.epic("{usersavedgames}/ManifestGame/Saves", pfx, folder, "acc-1", game)!!
    }

    @Test fun aForcedUploadPublishesTheLocalVersionInManifestMode() {
        val game = id
        val saveDir = wiredEpicGame(game)
        File(saveDir, "slot0.sav").apply { parentFile!!.mkdirs() }.writeText("cloud")
        val cache = epicManifestCache(CloudSaves.epicCacheDir(app, "acc-1", game), "m1", mapOf("slot0.sav" to "cloud"), account = "acc-1")
        val cloud = EpicCloud("acc-1", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, saveDir, cloud, force = true).result)
        File(saveDir, "slot0.sav").writeText("played")
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        val previousSnapshot = com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine
        var publishes = 0
        com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = { req ->
            epicSnapshot(File(req.optString("cacheDir")), "m9", mapOf("slot0.sav" to "pc-newer"))
        }
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { req ->
            publishes++
            epicSnapshot(File(req.optString("cacheDir")), "m2", mapOf("slot0.sav" to "played"))
        }
        val (normal, conflictsAfterNormal, r) = try {
            val first = CloudSaves.upload(app, Store.EPIC, game, force = false)
            val left = CloudSaves.conflicts(app, Store.EPIC, game)
            val second = CloudSaves.upload(app, Store.EPIC, game, force = true)
            Triple(first, left, second)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = previous
            com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = previousSnapshot
        }
        assertEquals("ok", normal.result); assertEquals(0, normal.files); assertEquals(1, normal.conflicts)
        assertEquals(listOf("slot0.sav"), conflictsAfterNormal)
        assertEquals(1, publishes)
        assertEquals("ok", r.result); assertEquals("uploaded", r.reason); assertEquals(1, r.files)
        assertTrue(CloudSaves.conflicts(app, Store.EPIC, game).isEmpty())
        assertEquals("m2", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
        assertEquals(CloudSaves.md5(File(saveDir, "slot0.sav")), CloudSaves.baseline(app, Store.EPIC, game)!!.getValue("slot0.sav").localMd5)
    }

    @Test fun aGameWhoseFiltersWereNeverCachedIsNotSynced() {
        // Both keys are written together or not at all - a failed catalog lookup leaves them
        // out - so a missing key means unknown, and unknown rules must not sync as "no rules".
        val game = id
        val saveDir = wiredEpicGame(game)
        File(saveDir, "slot0.sav").apply { parentFile!!.mkdirs() }.writeText("played")
        com.droiddeck.launcher.stores.epic.EpicPrefs.get(app).edit().remove("cloud_include_$game").apply()
        val publish = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        val snapshot = com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine
        var calls = 0
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { calls++; JSONObject() }
        com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = { calls++; JSONObject() }
        val r = try {
            CloudSaves.upload(app, Store.EPIC, game, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = publish
            com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = snapshot
        }
        assertEquals("failed", r.result); assertEquals("IOException", r.reason); assertEquals(0, calls)
        assertTrue(r.detail, r.detail.contains("filters are not available"))
    }

    @Test fun anEngineCollisionRefusalIsTheCaseCollisionFailure() {
        // Two names differing only in case while both spellings exist are refused by the engine
        // (its collision answer), and every trigger retries until the folder is unambiguous -
        // a failure to keep, not the permanent upload-unsupported skip.
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "slot0.sav").writeText("played")
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = {
            JSONObject().put("error", "overlay save file SAVE/x.sav differs only in case from the manifest's Save/x.sav: both spellings exist in the save folder")
                .put("collision", true)
        }
        val r = try {
            CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals("failed", r.result); assertEquals("case-collision", r.reason)
        assertTrue(r.detail.isEmpty())
        assertEquals("m1", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
    }

    @Test fun aCaseRenameWithTheOldSpellingGoneStillPublishes() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("Config.json" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        // The game renamed its save: only the new spelling remains, so the publish goes through
        // even though the mirror still lists the old one.
        File(dir, "Config.json").delete()
        File(dir, "config.JSON").writeText("renamed")
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { req ->
            epicSnapshot(File(req.optString("cacheDir")), "m2", mapOf("config.JSON" to "renamed"))
        }
        val r = try {
            CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals("ok", r.result); assertEquals("uploaded", r.reason); assertEquals(1, r.files)
        assertEquals("m2", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
        assertEquals(CloudSaves.md5(File(dir, "config.JSON")), CloudSaves.baseline(app, Store.EPIC, game)!!.getValue("config.JSON").localMd5)
    }

    @Test fun aPublishThatOmitsASentFileFailsInsteadOfBaseliningAGap() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "extra.sav").writeText("new")
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        var calls = 0
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { req ->
            calls++
            epicSnapshot(File(req.optString("cacheDir")), "m2", mapOf("slot0.sav" to "cloud"))
        }
        val before = CloudSaves.baseline(app, Store.EPIC, game)
        val error = try {
            runCatching { CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false) }.exceptionOrNull()
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals(1, calls)
        assertTrue(error is java.io.IOException && error.message?.contains("extra.sav") == true)
        assertEquals(before, CloudSaves.baseline(app, Store.EPIC, game))
    }

    @Test fun aPermanentPublishRejectionIsAFinalSkipThatClearsTheDirtyMark() {
        val game = id
        val saveDir = wiredEpicGame(game)
        File(saveDir, "slot0.sav").apply { parentFile!!.mkdirs() }.writeText("cloud")
        val cache = epicManifestCache(CloudSaves.epicCacheDir(app, "acc-1", game), "m1", mapOf("slot0.sav" to "cloud"), account = "acc-1")
        val cloud = EpicCloud("acc-1", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, saveDir, cloud, force = true).result)
        File(saveDir, "slot0.sav").writeText("played")
        CloudSaves.markDirty(app, Store.EPIC, game)
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = {
            JSONObject().put("error", "unsupported save manifest version 13").put("permanent", true)
        }
        val r = try {
            CloudSaves.uploadDirty(app, Store.EPIC, game, "exit")!!
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = previous
        }
        assertEquals("skipped", r.result); assertEquals("upload-unsupported", r.reason)
        assertTrue(r.detail.contains("unsupported save manifest version"))
        assertFalse(CloudSaves.dirty(app).contains(Store.EPIC to game))
    }

    @Test fun aPublishConflictKeepsTheDirtyMarkForRetry() {
        val game = id
        val saveDir = wiredEpicGame(game)
        File(saveDir, "slot0.sav").apply { parentFile!!.mkdirs() }.writeText("cloud")
        val cache = epicManifestCache(CloudSaves.epicCacheDir(app, "acc-1", game), "m1", mapOf("slot0.sav" to "cloud"), account = "acc-1")
        val cloud = EpicCloud("acc-1", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, saveDir, cloud, force = true).result)
        File(saveDir, "slot0.sav").writeText("played")
        CloudSaves.markDirty(app, Store.EPIC, game)
        var request: JSONObject? = null
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { req ->
            request = req
            JSONObject().put("error", "the cloud now has a newer manifest").put("conflict", true).put("latest", "m9")
        }
        val r = try {
            CloudSaves.uploadDirty(app, Store.EPIC, game, "exit")!!
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = previous
        }
        assertEquals("partial", r.result); assertEquals("changed-in-cloud", r.reason); assertEquals(0, r.files)
        assertTrue(CloudSaves.dirty(app).contains(Store.EPIC to game))
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.EPIC, game))
        // The request is the two-sided contract: every field must reach the engine as agreed.
        val req = request!!
        assertEquals("tok", req.optString("accessToken"))
        assertEquals("acc-1", req.optString("accountId"))
        assertEquals(game, req.optString("appName"))
        assertEquals(CloudSaves.epicCacheDir(app, "acc-1", game).absolutePath, req.optString("cacheDir"))
        assertEquals(saveDir.absolutePath, req.optString("saveDir"))
        assertEquals("m1", req.optString("baseManifest"))
        assertEquals(listOf("slot0.sav"), req.optJSONArray("overlay")!!.let { a -> (0 until a.length()).map { a.optString(it) } })
    }

    @Test fun aCachedManifestMirrorServesDownloadsWhenTheCloudIsUnreachable() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-mirror-$game"), "m1", mapOf("Saves/slot0.sav" to "cloud save"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("*.sav", ""))
        val r = CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true)
        assertEquals("ok", r.result); assertEquals(1, r.files)
        assertEquals("cloud save", File(dir, "Saves/slot0.sav").readText())
        val base = CloudSaves.baseline(app, Store.EPIC, game)!!
        assertEquals(CloudSaves.md5(File(dir, "Saves/slot0.sav")), base.getValue("Saves/slot0.sav").localMd5)
        assertEquals(CloudSaves.md5("cloud save".toByteArray()), base.getValue("Saves/slot0.sav").cloudMd5)
        assertTrue(cloud.manifestMode)
    }

    @Test fun aMarkerFromAnotherAccountIsNeverServedAsThisAccountsMirror() {
        // The mirror folder is per game; a marker left by another sign-in (here: any marker
        // without this account's id) must not serve its saves when the cloud is unreachable.
        val game = id
        val cache = epicManifestCache(File(app.cacheDir, "epic-mirror-$game"), "m1", mapOf("slot0.sav" to "other"), account = "someone-else")
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertFalse(cloud.manifestMode)
        assertTrue(runCatching { cloud.list() }.isFailure)
    }

    @Test fun aFailedMirrorRefreshKeepsTheBaselineOffTheStaleMirror() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "slot0.sav").writeText("played")
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { _ ->
            epicSnapshot(cache, "m2", mapOf("slot0.sav" to "played"), generation = null)
        }
        val r = try {
            CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals("ok", r.result); assertEquals("uploaded", r.reason); assertEquals(1, r.files)
        assertFalse(EpicCloud("acc", game, "tok", cache).manifestMode)
        val entry = CloudSaves.baseline(app, Store.EPIC, game)!!.getValue("slot0.sav")
        assertEquals(CloudSaves.md5(File(dir, "slot0.sav")), entry.localMd5)
        assertEquals(entry.localMd5, entry.cloudMd5)
        assertTrue(CloudSaves.conflicts(app, Store.EPIC, game).isEmpty())
    }

    @Test fun aSyncWhileAnotherSyncHoldsThePerGameLockIsBusy() {
        val game = id
        val lock = CloudSaves.syncLock(Store.GOG, game)
        val locked = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val worker = Thread({
            lock.lock()
            try {
                locked.countDown()
                release.await()
            } finally {
                lock.unlock()
            }
        }, "lock-holder").apply { isDaemon = true; start() }
        try {
            assertTrue(locked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val r = CloudSaves.download(app, Store.GOG, game)
            assertEquals("skipped", r.result); assertEquals("busy", r.reason)
        } finally {
            release.countDown()
        }
        worker.join(5_000)
        assertFalse(worker.isAlive)
    }

    @Test fun aFailedSnapshotKeepsThePreviousCompleteGeneration() {
        val game = id
        val cache = epicManifestCache(CloudSaves.epicCacheDir(app, "acc", game), "m1", mapOf("slot0.sav" to "cloud"))
        val otherCache = CloudSaves.epicCacheDir(app, "other", game)
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = { req ->
            epicSnapshot(File(req.optString("cacheDir")), "m9", mapOf("slot0.sav" to "incomplete"))
            JSONObject().put("error", "interrupted before activation")
        }
        try {
            val cloud = EpicCloud("acc", game, "tok", cache)
            assertEquals("cloud", cloud.get(cloud.list().single()).first.decodeToString())
            assertTrue(runCatching { EpicCloud("other", game, "tok", otherCache).list() }.isFailure)
            assertEquals("m1", JSONObject(File(cache, "manifest.json").readText()).optString("manifest"))
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = previous
        }
    }

    @Test fun aMissingFileCannotRefreshToADifferentManifestDuringDownload() {
        val game = id
        val cache = epicManifestCache(File(app.cacheDir, "epic-mirror-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache)
        val file = cloud.list().single()
        File(cache, "files.new-0-1/slot0.sav").delete()
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = { error("get must use the listed generation") }
        try {
            assertTrue(runCatching { cloud.get(file) }.exceptionOrNull() is java.io.IOException)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = previous
        }
    }

    @Test fun aRawSnapshotRetiresTheManifestMarkerEvenIfTheLooseListingFails() {
        val game = id
        val cache = epicManifestCache(File(app.cacheDir, "epic-mirror-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache)
        val previous = com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = { JSONObject().put("mode", "raw") }
        try {
            assertTrue(runCatching { cloud.list() }.isFailure)
            assertFalse(EpicCloud("acc", game, "tok", cache).manifestMode)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.snapshotEngine = previous
        }
    }

    @Test fun aPostPublishCloudEditConflictsWithANewerLocalEdit() {
        val game = id; val dir = dir()
        val cache = epicManifestCache(File(app.cacheDir, "epic-manifest-$game"), "m1", mapOf("slot0.sav" to "cloud"))
        val cloud = EpicCloud("acc", game, "tok", cache, EpicSaveRules("", ""))
        assertEquals("ok", CloudSaves.downWith(app, Store.EPIC, game, dir, cloud, force = true).result)
        File(dir, "slot0.sav").writeText("played")
        val engine = com.droiddeck.launcher.stores.epic.EpicSaveSync.engine
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { _ ->
            epicSnapshot(cache, "m2", mapOf("slot0.sav" to "played"), generation = null)
        }
        try {
            assertEquals("ok", CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false).result)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        File(dir, "slot0.sav").writeText("played-again")
        epicManifestCache(cache, "m9", mapOf("slot0.sav" to "pc-newer"))
        var published = false
        com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = { _ -> published = true; JSONObject() }
        val r = try {
            CloudSaves.upWith(app, Store.EPIC, game, dir, cloud, force = false)
        } finally {
            com.droiddeck.launcher.stores.epic.EpicSaveSync.engine = engine
        }
        assertEquals(0, r.files)
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.EPIC, game))
        assertFalse(published)
    }
}
